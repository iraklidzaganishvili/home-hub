//! Session guide for Claude box sessions (`--append-system-prompt-file <session dir>/guide.md`)
//! and the vendored video helper `cbox_video.py`, written next to pc-agent's data.
//!
//! Nothing here may depend on the helper's contents: it is replaced at integration.
//! Every failure degrades (no guide flag, or the "not set up" VIDEO line); a launch never fails here.

use std::io::{self, Write};
use std::path::{Path, PathBuf};
use std::sync::OnceLock;

pub const TEMPLATE: &str = include_str!("guide.md");

/// The tiny default note (`--append-system-prompt`, append only): just the phone app's display
/// tricks, no names, persona or greeting (feedback 2026-11-22: "only add few lines"). No double quotes,
/// so the Windows command line needs no escaping inside it.
#[cfg(windows)]
pub const NOTE: &str = "\
To send the user a file (image, PDF, anything), put a line by itself: [[send:C:\\absolute\\path]] (an existing file, absolute path, at most 10 per reply); the phone app downloads it and shows images inline.
The phone renders these fences as visuals: mermaid; html (self-contained HTML/CSS/JS, no network); chart = one JSON object with type bar|line|area|point|pie, x {label, kind: category|number|date}, y {label, unit}, series [{name, data: [[x, y], ...]}].
On the opening fence line put only the language and an optional height=N.";
/// [`NOTE`] off Windows (the laptop agent): the same text with a Unix example path.
#[cfg(not(windows))]
pub const NOTE: &str = "\
To send the user a file (image, PDF, anything), put a line by itself: [[send:/absolute/path]] (an existing file, absolute path, at most 10 per reply); the phone app downloads it and shows images inline.
The phone renders these fences as visuals: mermaid; html (self-contained HTML/CSS/JS, no network); chart = one JSON object with type bar|line|area|point|pie, x {label, kind: category|number|date}, y {label, unit}, series [{name, data: [[x, y], ...]}].
On the opening fence line put only the language and an optional height=N.";
pub const HELPER: &str = include_str!("cbox_video.py");
pub const HELPER_NAME: &str = "cbox_video.py";
pub const GUIDE_NAME: &str = "guide.md";
pub const NO_VIDEO: &str = "VIDEO: Video watching is not set up on this machine; say so if asked to watch a video.\n";
const VIDEO_CMD: &str = "{{VIDEO_CMD}}";
const VIDEO_HEAD: &str = "\nVIDEO: ";

/// `"<python>" "<helper>"`, as Claude types it into its shell.
pub fn video_cmd(python: &Path, helper: &Path) -> String {
    format!("\"{}\" \"{}\"", python.display(), helper.display())
}

/// The guide text. `None` = video is not set up: the whole VIDEO section becomes [`NO_VIDEO`].
pub fn render(video_cmd: Option<&str>) -> String {
    match video_cmd {
        Some(cmd) => TEMPLATE.replace(VIDEO_CMD, cmd),
        None => {
            let cut = TEMPLATE.find(VIDEO_HEAD).map_or(TEMPLATE.len(), |i| i + 1);
            format!("{}{NO_VIDEO}", &TEMPLATE[..cut])
        }
    }
}

/// A Microsoft Store "App Execution Alias" folder (`...\Microsoft\WindowsApps`): its python.exe is
/// a stub that opens the Store. Purely lexical; both separators, any case.
pub fn is_store_alias(dir: &Path) -> bool {
    let s = dir.to_string_lossy().to_lowercase();
    let parts: Vec<&str> = s.split(['\\', '/']).filter(|p| !p.is_empty()).collect();
    parts.windows(2).any(|w| w == ["microsoft", "windowsapps"])
}

/// The first `names` entry found in `dirs` (PATH order). Relative entries and Store alias
/// folders are skipped.
pub fn find_python(dirs: impl IntoIterator<Item = PathBuf>, names: &[&str], is_file: impl Fn(&Path) -> bool) -> Option<PathBuf> {
    dirs.into_iter()
        .filter(|d| is_absolute_any(d) && !is_store_alias(d))
        .flat_map(|d| names.iter().map(move |n| d.join(n)))
        .find(|p| is_file(p))
}

/// `Path::is_absolute`, plus `X:\...` drive paths (so the filter is the same on every platform).
fn is_absolute_any(dir: &Path) -> bool {
    let s = dir.to_string_lossy();
    let b = s.as_bytes();
    dir.is_absolute() || (b.len() >= 3 && b[0].is_ascii_alphabetic() && b[1] == b':' && (b[2] == b'\\' || b[2] == b'/'))
}

pub fn python_names() -> &'static [&'static str] {
    if cfg!(windows) { &["python.exe", "python3.exe"] } else { &["python3", "python"] }
}

/// The override if it is a file, else the first python on PATH (looked up once per process).
pub fn python(over: Option<&Path>) -> Option<PathBuf> {
    if let Some(p) = over {
        return p.is_file().then(|| p.to_path_buf());
    }
    static FOUND: OnceLock<Option<PathBuf>> = OnceLock::new();
    FOUND
        .get_or_init(|| {
            let path = std::env::var_os("PATH")?;
            find_python(std::env::split_paths(&path), python_names(), Path::is_file)
        })
        .clone()
}

/// Atomically write `content` to `path` unless it already holds exactly that. Ok(true) = written.
pub fn write_if_changed(path: &Path, content: &[u8]) -> io::Result<bool> {
    if std::fs::read(path).is_ok_and(|old| old == content) {
        return Ok(false);
    }
    let dir = path.parent().ok_or(io::ErrorKind::InvalidInput)?;
    std::fs::create_dir_all(dir)?;
    let mut tmp = tempfile::NamedTempFile::new_in(dir)?;
    tmp.write_all(content)?;
    tmp.persist(path).map_err(|e| e.error)?;
    Ok(true)
}

/// Write the embedded helper into `data_dir` (only when it differs) and return its path.
pub fn install_helper(data_dir: &Path) -> io::Result<PathBuf> {
    let path = data_dir.join(HELPER_NAME);
    write_if_changed(&path, HELPER.as_bytes())?;
    Ok(path)
}

/// Render the guide into `session_dir/guide.md`. Returns its path and an optional note to log
/// (video degraded because the helper could not be written).
pub fn prepare(session_dir: &Path, data_dir: &Path, python: Option<&Path>) -> io::Result<(PathBuf, Option<String>)> {
    let (cmd, note) = match python {
        None => (None, None),
        Some(py) => match install_helper(data_dir) {
            Ok(helper) => (Some(video_cmd(py, &helper)), None),
            Err(e) => (None, Some(format!("video helper not written ({e}); guide says video is not set up"))),
        },
    };
    let path = session_dir.join(GUIDE_NAME);
    write_if_changed(&path, render(cmd.as_deref()).as_bytes())?;
    Ok((path, note))
}

#[cfg(test)]
mod tests {
    use super::*;

    const CMD: &str = r#""C:\Python313\python.exe" "C:\Users\x\AppData\Local\home-hub\cbox_video.py""#;

    #[test]
    fn render_with_python_fills_every_placeholder() {
        let g = render(Some(CMD));
        assert!(!g.contains("{{"), "placeholder left");
        assert_eq!(g.matches(CMD).count(), 4);
        assert!(g.contains(&format!("run:  {CMD} fetch \"<url or path>\"")));
        assert!(g.contains("[[send:C:\\absolute\\path.jpg]]"));
        assert!(!g.contains(NO_VIDEO.trim()));
    }

    #[test]
    fn render_without_python_replaces_the_video_section() {
        let g = render(None);
        assert!(!g.contains("{{"));
        assert!(g.ends_with(NO_VIDEO));
        assert!(!g.contains("cbox_video") && !g.contains("link_template"));
        assert!(g.contains("\nIMAGES: ") && g.contains("\nVISUALS: "));
    }

    #[test]
    fn guide_text_and_size() {
        assert!(TEMPLATE.starts_with("PHONE MIRROR: This session is mirrored to the user's Android phone (Home Hub)."));
        assert!(!TEMPLATE.contains("SHOWING SITES"), "pc-agent publishes no sites");
        assert!(!TEMPLATE.contains("[[site:"), "pc-agent has no [[site:]] directive");
        // SENDING FILES says what DropFiles / the refusal list really do.
        let sending = &TEMPLATE[TEMPLATE.find("SENDING FILES:").unwrap()..TEMPLATE.find("\nVISUALS:").unwrap()];
        for needle in ["2 GiB", "[[send:C:\\absolute\\path]]", "~\\", "not a folder", "10 files", ".env", ".ssh", "not sending"] {
            assert!(sending.contains(needle), "SENDING FILES lacks {needle:?}: {sending}");
        }
        assert!(!TEMPLATE.contains("the") && !TEMPLATE.contains("iPhone"));
        assert_eq!(TEMPLATE.matches(VIDEO_HEAD).count(), 1);
        for g in [render(Some(CMD)), render(None)] {
            assert!(g.len() < 8 * 1024, "guide grew to {} bytes", g.len());
            assert!(g.contains("```chart") && g.contains("hubviz://lib/chart.js"));
        }
    }

    #[test]
    fn store_alias_folders_are_skipped() {
        assert!(is_store_alias(Path::new(r"C:\Users\User\AppData\Local\Microsoft\WindowsApps")));
        assert!(is_store_alias(Path::new(r"c:\users\x\appdata\local\MICROSOFT\WINDOWSAPPS\")));
        assert!(is_store_alias(Path::new("C:/Users/x/AppData/Local/Microsoft/WindowsApps")));
        assert!(!is_store_alias(Path::new(r"C:\Python313")));
        assert!(!is_store_alias(Path::new(r"C:\Program Files\WindowsApps")));
        let dirs = [
            r"C:\Users\x\AppData\Local\Microsoft\WindowsApps",
            "relative\\bin",
            r"C:\Python313\",
            r"D:\Other",
        ]
        .map(PathBuf::from);
        let exists = |p: &Path| {
            let s = p.to_string_lossy();
            s.ends_with("python.exe") || s.ends_with("python3.exe")
        };
        let found = find_python(dirs.clone(), &["python.exe", "python3.exe"], exists).unwrap();
        assert!(found.to_string_lossy().starts_with(r"C:\Python313"), "{found:?}");
        assert!(found.to_string_lossy().ends_with("python.exe"));
        // Only a Store stub (and a relative dir) on PATH: no python.
        assert_eq!(find_python(dirs[..2].to_vec(), &["python.exe"], exists), None);
        // Name order inside one folder.
        let only3 = |p: &Path| p.to_string_lossy().ends_with("python3.exe");
        assert!(find_python(dirs.clone(), &["python.exe", "python3.exe"], only3).unwrap().to_string_lossy().ends_with("python3.exe"));
    }

    #[test]
    fn python_override_must_exist() {
        let dir = tempfile::tempdir().unwrap();
        let py = dir.path().join("python.exe");
        assert_eq!(python(Some(&py)), None);
        std::fs::write(&py, b"").unwrap();
        assert_eq!(python(Some(&py)), Some(py));
    }

    #[test]
    fn helper_write_is_idempotent() {
        let dir = tempfile::tempdir().unwrap();
        let data = dir.path().join("home-hub");
        let path = data.join(HELPER_NAME);
        assert!(write_if_changed(&path, HELPER.as_bytes()).unwrap());
        assert!(!write_if_changed(&path, HELPER.as_bytes()).unwrap());
        assert_eq!(install_helper(&data).unwrap(), path);
        std::fs::write(&path, b"old helper").unwrap();
        assert_eq!(install_helper(&data).unwrap(), path);
        assert_eq!(std::fs::read_to_string(&path).unwrap(), HELPER);
        let left: Vec<_> = std::fs::read_dir(&data).unwrap().map(|e| e.unwrap().file_name()).collect();
        assert_eq!(left, vec![std::ffi::OsString::from(HELPER_NAME)], "temp files left behind");
    }

    #[test]
    fn prepare_writes_the_session_guide() {
        let dir = tempfile::tempdir().unwrap();
        let (data, session) = (dir.path().join("data"), dir.path().join("cbox").join("sess"));
        let py = dir.path().join("python.exe");
        let (guide, note) = prepare(&session, &data, Some(&py)).unwrap();
        assert_eq!((guide.clone(), note), (session.join(GUIDE_NAME), None));
        let text = std::fs::read_to_string(&guide).unwrap();
        assert!(text.contains(&video_cmd(&py, &data.join(HELPER_NAME))));
        assert!(data.join(HELPER_NAME).is_file());
        let (guide, _) = prepare(&session, &data, None).unwrap();
        assert!(std::fs::read_to_string(&guide).unwrap().ends_with(NO_VIDEO));
        // The helper can't be written (its folder is a file): video degrades, the guide still comes.
        let blocked = dir.path().join("blocked");
        std::fs::write(&blocked, b"").unwrap();
        let (guide, note) = prepare(&session, &blocked, Some(&py)).unwrap();
        assert!(note.is_some());
        assert!(std::fs::read_to_string(&guide).unwrap().ends_with(NO_VIDEO));
    }
}
