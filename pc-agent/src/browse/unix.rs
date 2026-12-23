//! What browsing means on the Linux PC (`--linux-pc`): the roots, the paths that are never served,
//! and network mounts that may not answer.
//!
//! The Windows agent leans on the hidden attribute and the drive type; here dotfiles are hidden
//! (browse.rs `attrs`), and since `/` is a root the credential rules below are applied to the real
//! path of everything.

use std::{
    collections::{HashMap, VecDeque},
    ffi::{OsStr, OsString},
    fs, io,
    path::{Component, Path, PathBuf},
    sync::{Condvar, LazyLock, Mutex, OnceLock},
    time::{Duration, Instant},
};

use axum::http::StatusCode;

use super::Candidate;
use crate::files::{Error, error, file_error};

/// How long a request waits for a network mount that has not answered yet (the first access also
/// mounts it). The roots list waits less: a missing drive must not hold up the rest.
pub const MOUNT_WAIT: Duration = Duration::from_secs(4);
pub const ROOT_WAIT: Duration = Duration::from_millis(1500);
/// How long an answer (or a failure) of a mount is trusted before it is asked again.
const ANSWER_TTL: Duration = Duration::from_secs(3);
const FAILURE_TTL: Duration = Duration::from_secs(10);
const MAX_LINKS: usize = 40;

const SHARE: &str = "/mnt/share";

// ------------------------------------------------------------------ never served

// All of these are in lower case: names are folded before they are compared (`fold`).
// Keep in step with `denied()` in hub-api/src/files_helper.py (laptop and pi).
const DENY_PARTS: [&str; 18] = [
    "credential", "password", "passwd", "secret", "token", "apikey", "api_key", "api-key", "private_key",
    "private-key", "privatekey", "service_account", "service-account", "keystore",
    "recovery-code", "recovery_code", "backup-code", "backup_code",
];
const DENY_SUFFIXES: [&str; 11] =
    [".key", ".pem", ".p12", ".pfx", ".kdbx", ".kdb", ".ppk", ".jks", ".keystore", ".env", ".ovpn"];
/// `ecosystem.config.*` (pm2) has the bots' environment in it.
const DENY_PREFIXES: [&str; 5] = ["id_rsa", "id_dsa", "id_ecdsa", "id_ed25519", "ecosystem.config."];
/// The last lines are not in the helper: signing and API settings of Android projects (the hub
/// token is in one), what a browser profile keeps logins in, a Windows partition's AppData, and
/// where the backups on the share keep each project's ignored files and pm2's environment.
const DENY_NAMES: [&str; 25] = [
    "authorized_keys", "known_hosts",
    "local.properties", "auth.json", "rclone.conf", "kubeconfig", "wallet.dat",
    "login data", "login data for account", "web data", "local state", "cookies", "cookies-journal",
    "cookies.sqlite", "key3.db", "key4.db", "logins.json", "cert9.db", "signons.sqlite",
    "appdata", "programdata", "meshcentral-data",
    "repo-ignored", "pm2", "dump.pm2",
];
const BACKUP_SUFFIXES: [&str; 8] = [".bak", ".old", ".backup", ".orig", ".save", ".tmp", ".swp", "~"];
const KEY_DATA_SUFFIXES: [&str; 4] = [".json", ".yaml", ".yml", ".toml"];

/// Kernel and runtime trees, root's own files, and where services keep keys. Most are unreadable
/// for the agent's user anyway; this does not depend on it. `/tmp`: every program's working files,
/// tokens and copied profiles among them. The last three: private folders on the share, and the
/// Windows partition's account store.
const DENY_TREES: [&str; 27] = [
    "/proc", "/sys", "/dev", "/run", "/var/run", "/root", "/boot", "/efi", "/lost+found", "/etc/ssh",
    "/etc/ssl/private", "/etc/networkmanager/system-connections", "/etc/wireguard", "/etc/samba", "/etc/fstab",
    "/etc/ppp", "/var/lib/tailscale", "/var/lib/iwd", "/var/lib/networkmanager", "/var/lib/bluetooth",
    "/var/lib/systemd", "/var/lib/docker", "/tmp", "/var/tmp", "/mnt/share/private-a", "/mnt/share/private-b",
    "/mnt/win/windows/system32/config",
];
const DENY_ETC_PREFIXES: [&str; 5] = ["shadow", "gshadow", "sudoers", "credstore", "krb5.keytab"];

/// Whole-project archives in these backups (`/mnt/share/<prefix><date>/…`) hold the ignored files too.
const ARCHIVED: &str = "old-backup-";

/// One spelling for every case of a name: the share (CIFS) and Windows partitions open `Private` for
/// `private`. Through upper case, so letters with two lower-case forms (`ſ`, `ı`) end up the same too.
fn fold(name: &OsStr) -> String {
    name.to_string_lossy().chars().flat_map(char::to_uppercase).flat_map(char::to_lowercase).collect()
}

fn strip_backup(mut low: &str) -> &str {
    while let Some(rest) = BACKUP_SUFFIXES.iter().find_map(|s| low.strip_suffix(s)).filter(|rest| !rest.is_empty()) {
        low = rest;
    }
    low
}

/// A (folded) file or folder name that looks like it holds a credential. Dotfiles are refused separately.
fn secret_name(low: &str) -> bool {
    if DENY_PARTS.iter().any(|part| low.contains(part)) {
        return true;
    }
    [low, strip_backup(low)].into_iter().any(|name| {
        DENY_NAMES.contains(&name)
            || DENY_PREFIXES.iter().any(|p| name.starts_with(p))
            || DENY_SUFFIXES.iter().any(|s| name.ends_with(s))
            || name.contains(".env.")
            || KEY_DATA_SUFFIXES.iter().any(|s| name.strip_suffix(s).is_some_and(|stem| stem.contains("key")))
    })
}

/// Whether a real (link-free) path is one the agent never lists, finds or serves.
pub fn refused(path: &Path) -> bool {
    let parts: Vec<String> = path
        .components()
        .filter_map(|part| match part {
            Component::Normal(name) => Some(fold(name)),
            _ => None,
        })
        .collect();
    // What is below `tree` (`/a/b`); None = the path is not in it.
    let below = |tree: &str| {
        let depth = tree.split('/').skip(1).count();
        let inside = parts.len() >= depth && tree.split('/').skip(1).zip(&parts).all(|(want, part)| part == want);
        inside.then(|| &parts[depth..])
    };
    DENY_TREES.iter().any(|tree| below(tree).is_some())
        || below("/etc").and_then(|rest| rest.first()).is_some_and(|first| DENY_ETC_PREFIXES.iter().any(|prefix| first.starts_with(prefix)))
        || below(SHARE).and_then(|rest| rest.split_first()).is_some_and(|(top, rest)| {
            top.starts_with(ARCHIVED) && rest.iter().any(|name| name.contains(".tar"))
        })
        || parts.iter().any(|name| secret_name(name))
}

/// Folders a search passes by (their own name can still match): built or fetched, never the user's files.
pub fn search_skips(name: &str) -> bool {
    matches!(name, "node_modules" | ".git" | "target" | "__pycache__" | "cache" | "Cache" | "caches" | "Caches")
}

// ------------------------------------------------------------------ network mounts

/// Mount points whose first access goes over the network or mounts something on demand: touching
/// them can block for minutes when the other machine is down.
pub struct Mounts(Vec<PathBuf>);

impl Mounts {
    pub fn read() -> Self {
        Self::parse(&fs::read_to_string("/proc/self/mountinfo").unwrap_or_default())
    }

    /// `id parent major:minor root MOUNTPOINT options [tags...] - FSTYPE source options`.
    fn parse(text: &str) -> Self {
        let mut points: Vec<PathBuf> = Vec::new();
        for line in text.lines() {
            let Some((mount, fs)) = line.split_once(" - ") else { continue };
            let (Some(point), Some(kind)) = (mount.split(' ').nth(4), fs.split(' ').next()) else { continue };
            let remote = matches!(kind, "autofs" | "cifs" | "smb3" | "nfs" | "nfs4" | "9p" | "ceph" | "afs")
                || (kind.starts_with("fuse.") && kind != "fuse.portal");
            let point = PathBuf::from(point.replace("\\040", " ").replace("\\011", "\t").replace("\\134", "\\"));
            if remote && !points.contains(&point) {
                points.push(point);
            }
        }
        Self(points)
    }

    pub fn is_point(&self, path: &Path) -> bool {
        self.0.iter().any(|point| point == path)
    }

    fn holding(&self, path: &Path) -> Option<&Path> {
        self.0.iter().filter(|point| path.starts_with(point)).max_by_key(|point| point.as_os_str().len()).map(PathBuf::as_path)
    }

    /// True when `path` is on a network mount and `other` is not on that same one.
    pub fn apart(&self, path: &Path, other: &Path) -> bool {
        self.holding(path).is_some_and(|point| !other.starts_with(point))
    }
}

struct Probe {
    started: Instant,
    done: Option<(Instant, bool)>,
}

static PROBES: LazyLock<(Mutex<HashMap<PathBuf, Probe>>, Condvar)> = LazyLock::new(Default::default);

/// Whether the mount at `point` answers, waiting at most `wait`. The access itself runs on its own
/// thread, one per mount: a hung mount holds that one thread, and until it comes back every other
/// request is told "no" at once.
pub fn answers(point: &Path, wait: Duration) -> bool {
    let (probes, woken) = &*PROBES;
    let Ok(mut map) = probes.lock() else { return false };
    let fresh = map.get(point).is_some_and(|p| match p.done {
        None => true,
        Some((at, ok)) => at.elapsed() < if ok { ANSWER_TTL } else { FAILURE_TTL },
    });
    if !fresh {
        map.insert(point.to_owned(), Probe { started: Instant::now(), done: None });
        let path = point.to_owned();
        let spawned = std::thread::Builder::new().name("mount-probe".into()).spawn(move || {
            // Opening the folder mounts an automount (a plain stat does not); reading asks the server.
            let ok = fs::read_dir(&path).is_ok_and(|mut items| !matches!(items.next(), Some(Err(_))));
            if let Ok(mut map) = PROBES.0.lock()
                && let Some(probe) = map.get_mut(&path)
            {
                probe.done = Some((Instant::now(), ok));
            }
            PROBES.1.notify_all();
        });
        if spawned.is_err() {
            map.remove(point);
            return false;
        }
    }
    loop {
        let Some(probe) = map.get(point) else { return false };
        if let Some((_, ok)) = probe.done {
            return ok;
        }
        let Some(left) = wait.checked_sub(probe.started.elapsed()) else { return false };
        map = match woken.wait_timeout(map, left) {
            Ok((map, _)) => map,
            Err(_) => return false,
        };
    }
}

fn silent() -> Error {
    error(StatusCode::SERVICE_UNAVAILABLE, "this network folder is not answering")
}

/// `fs::canonicalize`, except that nothing on a network mount is touched before the mount answered.
pub fn real_path(path: &Path, wait: Duration) -> Result<PathBuf, Error> {
    let mounts = Mounts::read();
    let mut rest: VecDeque<OsString> = path.components().skip(1).map(|part| part.as_os_str().to_owned()).collect();
    let mut out = PathBuf::from("/");
    let mut links = 0;
    while let Some(part) = rest.pop_front() {
        if part == ".." {
            out.pop();
            continue;
        }
        out.push(&part);
        if let Some(point) = mounts.holding(&out)
            && !answers(point, wait)
        {
            return Err(silent());
        }
        let metadata = fs::symlink_metadata(&out).map_err(file_error)?;
        if metadata.is_symlink() {
            links += 1;
            if links > MAX_LINKS {
                return Err(file_error(io::ErrorKind::NotFound.into()));
            }
            let target = fs::read_link(&out).map_err(file_error)?;
            out.pop();
            for part in target.components().rev() {
                match part {
                    Component::Normal(_) | Component::ParentDir => rest.push_front(part.as_os_str().to_owned()),
                    Component::RootDir => out = PathBuf::from("/"),
                    _ => {}
                }
            }
        } else if !rest.is_empty() && !metadata.is_dir() {
            return Err(file_error(io::ErrorKind::NotFound.into()));
        }
    }
    Ok(out)
}

// ------------------------------------------------------------------ roots

/// the user's folders by `xdg-user-dir`, asked once: it is a shell script, and roots are read per request.
fn user_dirs(home: &Path) -> &'static [(&'static str, PathBuf)] {
    static DIRS: OnceLock<Vec<(&'static str, PathBuf)>> = OnceLock::new();
    DIRS.get_or_init(|| {
        [("Downloads", "DOWNLOAD"), ("Documents", "DOCUMENTS"), ("Pictures", "PICTURES"), ("Videos", "VIDEOS"), ("Music", "MUSIC"), ("Desktop", "DESKTOP")]
            .into_iter()
            .map(|(name, id)| {
                let asked = std::process::Command::new("xdg-user-dir")
                    .arg(id)
                    .stdin(std::process::Stdio::null())
                    .output()
                    .ok()
                    .filter(|out| out.status.success())
                    .map(|out| PathBuf::from(String::from_utf8_lossy(&out.stdout).trim_end()))
                    .filter(|path| path.is_absolute());
                (name, asked.unwrap_or_else(|| home.join(name)))
            })
            .collect()
    })
}

pub fn platform_roots(phone_drop: &Path) -> Vec<Candidate> {
    let mut roots = Vec::new();
    let mut add = |name: &str, path: PathBuf, kind| roots.push(Candidate { name: name.into(), path, kind });
    if let Some(home) = std::env::var_os("HOME").map(PathBuf::from) {
        add("Home", home.clone(), "folder");
        for (name, path) in user_dirs(&home) {
            add(name, path.clone(), "folder");
        }
        add("claude", home.join("claude"), "folder");
    }
    add("PhoneDrop", phone_drop.to_owned(), "folder");
    add("Whole disk", "/".into(), "drive");
    if Mounts::read().is_point(Path::new(SHARE)) {
        add("Share", SHARE.into(), "drive");
    }
    roots
}

pub fn disk_space(path: &Path) -> (Option<u64>, Option<u64>) {
    use std::os::unix::ffi::OsStrExt;
    let Ok(path) = std::ffi::CString::new(path.as_os_str().as_bytes()) else { return (None, None) };
    // SAFETY: a NUL-terminated path and a zeroed out-struct that lives for the call.
    let stat = unsafe {
        let mut stat: libc::statvfs = std::mem::zeroed();
        if libc::statvfs(path.as_ptr(), &mut stat) != 0 {
            return (None, None);
        }
        stat
    };
    let unit = stat.f_frsize as u64;
    (Some(stat.f_bavail as u64 * unit), Some(stat.f_blocks as u64 * unit))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn credential_paths_are_refused_wherever_they_are() {
        for path in [
            "/etc/shadow", "/etc/shadow-", "/etc/gshadow", "/etc/sudoers.d/user", "/etc/ssh/sshd_config", "/etc/fstab",
            "/proc/self/environ", "/sys/kernel", "/dev/nvme0n1", "/run/user/1000/bus", "/root/x",
            "/etc/NetworkManager/system-connections/wifi.nmconnection",
            "/home/u/keys/id_ed25519", "/home/u/keys/id_rsa.bak", "/home/u/app/release.keystore", "/home/u/app/upload.jks",
            "/home/u/app/keystore.properties", "/home/u/app/android/local.properties", "/home/u/app/prod.env",
            "/home/u/app/x.env.local", "/home/u/api_token.txt", "/home/u/Secrets/plain.txt", "/home/u/server.pem~",
            "/home/u/service-key.json", "/tmp/profile/Default/Login Data", "/tmp/profile/Default/Network/Cookies",
            "/tmp/ff/logins.json", "/mnt/share/private-a/home-hub", "/mnt/share/private-b/random.txt", "/home/u/github-recovery-codes.txt",
            "/mnt/win/Users/u/AppData/Local/x",
            // The share ignores case, whatever the rule is about.
            "/mnt/share/Private-A/home-hub", "/mnt/share/PRIVATE-A", "/mnt/share/Private-B/random.txt", "/mnt/\u{17F}hare/private-a/x",
            "/MNT/Share/pRIVATE-B/x", "/mnt/win/WINDOWS/system32/Config/SAM", "/mnt/share/x/ID_RSA", "/mnt/share/x/Prod.ENV",
            "/mnt/share/x/LOGINS.JSON", "/mnt/share/x/API_\u{212A}EY.txt", "/etc/Shadow",
            // Real secrets under ordinary names.
            "/mnt/share/old-backup-2026-01-01/repo-ignored", "/mnt/share/x/Repo-Ignored/a/plain.txt",
            "/mnt/share/old-backup-2026-01-01/system/pm2/plain.txt", "/home/u/bots/ecosystem.config.js",
            "/home/u/bots/Ecosystem.Config.cjs.bak", "/home/u/bots/dump.pm2", "/home/u/bots/dump.pm2.bak", "/home/u/bots/my-bot-tokens-2.json",
            "/mnt/share/old-backup-2026-01-01/home/app.tar", "/mnt/share/Old-Backup-2026-01-01/home/APP.TAR",
            "/mnt/share/old-backup-2026-01-01/app.tar.gz",
            "/tmp", "/tmp/claude-1000/x.txt", "/var/tmp/x",
        ] {
            assert!(refused(Path::new(path)), "{path}");
        }
        for path in [
            "/", "/home/u", "/home/u/claude/resume/keyboard.md", "/home/u/Documents/monkey.png", "/etc/pacman.conf",
            "/home/u/environment.yml", "/mnt/share/context/index.md", "/procedures/x", "/home/u/devices/run",
            "/mnt/share", "/mnt/share/Keyboards/x.md", "/mnt/share/x/app.tar", "/mnt/share/old-backup-2026-01-01",
            "/mnt/share/old-backup-2026-01-01/home/Documents/a.pdf", "/home/u/tmp/x", "/home/u/ეკოსისტემა.txt", "/home/u/ecosystem.md",
        ] {
            assert!(!refused(Path::new(path)), "{path}");
        }
        // Folded names are compared with these: a capital in one would make it match nothing.
        let rules = [&DENY_PARTS[..], &DENY_SUFFIXES, &DENY_PREFIXES, &DENY_NAMES, &DENY_TREES, &DENY_ETC_PREFIXES, &BACKUP_SUFFIXES, &KEY_DATA_SUFFIXES, &[SHARE, ARCHIVED]];
        for rule in rules.concat() {
            assert_eq!(rule, fold(OsStr::new(rule)));
        }
    }
}
