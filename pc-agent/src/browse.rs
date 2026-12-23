//! Read-only browsing of the PC's user folders and fixed drives (Windows; Linux: `browse/unix.rs`).
//!
//! Every request path is checked textually, canonicalized (resolving junctions and
//! symlinks) and must then lie inside one of the current roots and outside the agent's
//! own runtime directory. Nothing here writes, renames or deletes user files.

use std::{
    collections::{HashMap, VecDeque},
    fs::{self, File, Metadata},
    io::{BufReader, Seek, SeekFrom},
    path::{Component, Path, PathBuf},
    sync::{Arc, Mutex},
    time::{Duration, Instant, UNIX_EPOCH},
};

use axum::{
    Json,
    body::Body,
    extract::{Query, State},
    http::{HeaderMap, HeaderValue, StatusCode, header},
    response::{IntoResponse, Response},
};
use image::{
    DynamicImage, ImageDecoder, ImageReader, Limits, metadata::Orientation,
    codecs::jpeg::JpegEncoder,
};
use serde::{Deserialize, Serialize};
use tokio::{io::AsyncReadExt, sync::Semaphore};
use tokio_util::io::ReaderStream;

use crate::files::{Error, error, file_error};

#[cfg(not(windows))]
mod unix;
#[cfg(not(windows))]
use unix::platform_roots;
#[cfg(not(windows))]
pub use unix::disk_space;

const MAX_PATH_LEN: usize = 4096;
const MAX_LIST: usize = 5000;
const SEARCH_DEFAULT_LIMIT: usize = 100;
const SEARCH_MAX_LIMIT: usize = 500;
const SEARCH_DEFAULT_DEPTH: usize = 6;
const SEARCH_MAX_DEPTH: usize = 12;
const SEARCH_MAX_VISITED: usize = 200_000;
const SEARCH_DEADLINE: Duration = Duration::from_secs(4);
const THUMB_DEFAULT: u32 = 256;
const THUMB_MAX_SOURCE: u64 = 64 * 1024 * 1024;
/// The largest decoded picture. A small file can unfold to gigabytes, and running out of memory ends
/// the agent with every chat in it.
const THUMB_MAX_DECODED: u64 = 256 * 1024 * 1024;
const THUMB_CACHE_BYTES: usize = 24 * 1024 * 1024;
const THUMB_EXTENSIONS: [&str; 5] = ["jpg", "jpeg", "png", "webp", "bmp"];
/// Longer than a search or a large thumbnail takes.
const REQUEST_LIMIT: Duration = Duration::from_secs(15);
const UPLOAD_PREFIX: &str = ".hub-upload-";

#[derive(Clone)]
pub struct Browser(Arc<Inner>);

struct Inner {
    phone_drop: PathBuf,
    deny: Vec<PathBuf>,
    /// (parent, lowercase name prefix): any child of `parent` whose name starts with the
    /// prefix is refused, e.g. every `%LOCALAPPDATA%\home-hub*` directory.
    deny_prefixes: Vec<(PathBuf, String)>,
    fixed_roots: Option<Vec<Candidate>>,
    thumbs: Mutex<ThumbCache>,
    thumb_slot: Arc<Semaphore>,
}

#[derive(Clone)]
struct Candidate {
    name: String,
    path: PathBuf,
    kind: &'static str,
}

#[derive(Debug)]
struct Root {
    name: String,
    path: PathBuf,
    kind: &'static str,
}

#[derive(Serialize, Debug)]
pub struct RootInfo {
    name: String,
    path: String,
    kind: &'static str,
    #[serde(skip_serializing_if = "Option::is_none")]
    free: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    total: Option<u64>,
}

#[derive(Serialize, Debug)]
pub struct Entry {
    name: String,
    path: String,
    size: u64,
    mtime: u64,
    is_dir: bool,
    kind: &'static str,
    thumb: bool,
}

#[derive(Serialize, Debug)]
pub struct Crumb {
    name: String,
    path: String,
}

#[derive(Serialize, Debug)]
pub struct Listing {
    path: String,
    crumbs: Vec<Crumb>,
    entries: Vec<Entry>,
    truncated: bool,
}

#[derive(Serialize, Debug)]
pub struct SearchResult {
    entries: Vec<Entry>,
    truncated: bool,
}

#[derive(Deserialize)]
pub struct PathQuery {
    path: String,
}

#[derive(Deserialize)]
pub struct ThumbQuery {
    path: String,
    s: Option<u32>,
}

#[derive(Deserialize)]
pub struct SearchQuery {
    path: String,
    q: String,
    limit: Option<usize>,
    depth: Option<usize>,
}

struct Attrs {
    dir: bool,
    hidden: bool,
    reparse: bool,
    offline: bool,
}

#[cfg(windows)]
fn attrs(_path: &Path, metadata: &Metadata) -> Attrs {
    use std::os::windows::fs::MetadataExt;
    let value = metadata.file_attributes();
    Attrs {
        dir: value & 0x10 != 0,
        hidden: value & 0x6 != 0, // hidden or system
        // Only name surrogates (junctions, symlinks) count: cloud placeholders such as
        // OneDrive folders are reparse points too but cannot loop.
        reparse: value & 0x400 != 0 && metadata.file_type().is_symlink(),
        // Offline, recall-on-open and recall-on-data-access (cloud placeholders).
        offline: value & (0x1000 | 0x4_0000 | 0x40_0000) != 0,
    }
}

#[cfg(not(windows))]
fn attrs(path: &Path, metadata: &Metadata) -> Attrs {
    Attrs {
        // A symlink's target is not touched here (it may be on a dead network mount): see `entry`.
        dir: metadata.is_dir(),
        // Dotfiles are what the hidden attribute is on Windows.
        hidden: path.file_name().is_some_and(|name| name.to_string_lossy().starts_with('.')),
        reparse: metadata.is_symlink(),
        offline: false,
    }
}

fn bad_path() -> Error {
    error(StatusCode::BAD_REQUEST, "invalid path")
}

/// Textual checks before touching the filesystem: an absolute local path without
/// parent components, alternate data streams, device or UNC prefixes.
fn check_raw(raw: &str) -> Result<&Path, Error> {
    if raw.is_empty() || raw.len() > MAX_PATH_LEN || raw.chars().any(|c| c < ' ') {
        return Err(bad_path());
    }
    #[cfg(windows)]
    {
        let bytes = raw.as_bytes();
        let drive = bytes.len() >= 3
            && bytes[0].is_ascii_alphabetic()
            && bytes[1] == b':'
            && matches!(bytes[2], b'\\' | b'/');
        if !drive || raw[2..].contains(':') {
            return Err(bad_path());
        }
        // Win32 strips trailing dots and spaces from segments, so "..." or ".. " could
        // turn into a parent reference after normalization.
        if raw[3..]
            .split(['\\', '/'])
            .any(|segment| segment.ends_with(['.', ' ']) && segment.trim_end_matches(['.', ' ']).is_empty())
        {
            return Err(bad_path());
        }
    }
    if raw.split(['/', '\\']).any(|segment| segment == ".." || (cfg!(windows) && reserved_device(segment))) {
        return Err(bad_path());
    }
    let path = Path::new(raw);
    if !path.is_absolute() || path.components().any(|c| matches!(c, Component::ParentDir)) {
        return Err(bad_path());
    }
    Ok(path)
}

/// Win32 reserved device names (`NUL`, `CON`, `COM1`, `lpt9.txt`, ...) open a device,
/// not a file, whatever folder they appear in.
fn reserved_device(segment: &str) -> bool {
    let stem = segment.split('.').next().unwrap_or("").trim_end_matches(' ').to_ascii_uppercase();
    match stem.as_str() {
        "CON" | "PRN" | "AUX" | "NUL" | "CONIN$" | "CONOUT$" | "CLOCK$" => true,
        _ => {
            let (head, tail) = stem.split_at(stem.len().min(3));
            matches!(head, "COM" | "LPT")
                && (matches!(tail.as_bytes(), [b'0'..=b'9']) || matches!(tail, "\u{b9}" | "\u{b2}" | "\u{b3}"))
        }
    }
}

/// A path for clients: canonical Windows paths lose their `\\?\` prefix.
fn display(path: &Path) -> String {
    let text = path.to_string_lossy();
    if let Some(rest) = text.strip_prefix(r"\\?\")
        && !rest.starts_with(r"UNC\")
    {
        return rest.to_owned();
    }
    text.into_owned()
}

fn mtime_ms(metadata: &Metadata) -> u64 {
    metadata
        .modified()
        .ok()
        .and_then(|time| time.duration_since(UNIX_EPOCH).ok())
        .map_or(0, |elapsed| elapsed.as_millis() as u64)
}

fn extension(name: &str) -> String {
    name.rsplit_once('.')
        .filter(|(stem, _)| !stem.is_empty())
        .map(|(_, ext)| ext.to_ascii_lowercase())
        .unwrap_or_default()
}

fn kind(name: &str, dir: bool) -> &'static str {
    if dir {
        return "dir";
    }
    match extension(name).as_str() {
        "jpg" | "jpeg" | "png" | "gif" | "webp" | "bmp" | "heic" | "heif" | "tif" | "tiff"
        | "svg" | "ico" | "avif" | "raw" | "cr2" | "nef" | "dng" => "image",
        "mp4" | "mkv" | "mov" | "avi" | "webm" | "wmv" | "m4v" | "flv" | "3gp" | "ts" => "video",
        "mp3" | "flac" | "wav" | "ogg" | "opus" | "m4a" | "aac" | "wma" => "audio",
        "zip" | "rar" | "7z" | "tar" | "gz" | "xz" | "bz2" | "zst" | "iso" => "archive",
        "pdf" | "doc" | "docx" | "odt" | "rtf" | "txt" | "md" | "xls" | "xlsx" | "ods" | "csv"
        | "ppt" | "pptx" | "odp" | "epub" | "json" | "xml" | "log" => "doc",
        "exe" | "msi" | "apk" | "bat" | "cmd" | "ps1" => "app",
        _ => "file",
    }
}

fn mime(name: &str) -> &'static str {
    match extension(name).as_str() {
        "jpg" | "jpeg" => "image/jpeg",
        "png" => "image/png",
        "gif" => "image/gif",
        "webp" => "image/webp",
        "bmp" => "image/bmp",
        "heic" => "image/heic",
        "svg" => "image/svg+xml",
        "mp4" | "m4v" => "video/mp4",
        "mkv" => "video/x-matroska",
        "mov" => "video/quicktime",
        "webm" => "video/webm",
        "avi" => "video/x-msvideo",
        "mp3" => "audio/mpeg",
        "flac" => "audio/flac",
        "wav" => "audio/wav",
        "ogg" | "opus" => "audio/ogg",
        "m4a" => "audio/mp4",
        "pdf" => "application/pdf",
        "zip" => "application/zip",
        "txt" | "log" | "md" | "csv" => "text/plain; charset=utf-8",
        "json" => "application/json",
        "apk" => "application/vnd.android.package-archive",
        _ => "application/octet-stream",
    }
}

fn thumbable(name: &str) -> bool {
    THUMB_EXTENSIONS.contains(&extension(name).as_str())
}

/// RFC 5987 `attr-char` encoding for `filename*`.
fn content_disposition(name: &str) -> String {
    let fallback: String = name
        .chars()
        .map(|c| {
            if c.is_ascii_graphic() && c != '"' && c != '\\' || c == ' ' {
                c
            } else {
                '_'
            }
        })
        .collect();
    let mut encoded = String::new();
    for byte in name.bytes() {
        if byte.is_ascii_alphanumeric() || b"!#$&+-.^_`|~".contains(&byte) {
            encoded.push(byte as char);
        } else {
            encoded.push_str(&format!("%{byte:02X}"));
        }
    }
    format!("attachment; filename=\"{fallback}\"; filename*=UTF-8''{encoded}")
}

#[derive(Debug, PartialEq)]
enum RangeRequest {
    Full,
    Partial(u64, u64),
    Unsatisfiable,
}

/// Single `bytes=` ranges only; malformed or multi-range headers get the whole file.
fn parse_range(value: Option<&str>, size: u64) -> RangeRequest {
    let Some(spec) = value.and_then(|value| value.trim().strip_prefix("bytes=")) else {
        return RangeRequest::Full;
    };
    if spec.contains(',') {
        return RangeRequest::Full;
    }
    let Some((start, end)) = spec.trim().split_once('-') else {
        return RangeRequest::Full;
    };
    let (start, end) = (start.trim(), end.trim());
    if start.is_empty() {
        let Ok(suffix) = end.parse::<u64>() else {
            return RangeRequest::Full;
        };
        if suffix == 0 || size == 0 {
            return RangeRequest::Unsatisfiable;
        }
        return RangeRequest::Partial(size.saturating_sub(suffix), size - 1);
    }
    let Ok(start) = start.parse::<u64>() else {
        return RangeRequest::Full;
    };
    let end = if end.is_empty() {
        None
    } else {
        match end.parse::<u64>() {
            Ok(end) if end >= start => Some(end),
            _ => return RangeRequest::Full,
        }
    };
    if start >= size {
        return RangeRequest::Unsatisfiable;
    }
    RangeRequest::Partial(start, end.map_or(size - 1, |end| end.min(size - 1)))
}

#[derive(Clone, PartialEq, Eq, Hash)]
struct ThumbKey {
    path: PathBuf,
    size: u64,
    mtime: u64,
    edge: u32,
}

#[derive(Default)]
struct ThumbCache {
    entries: HashMap<ThumbKey, Arc<Vec<u8>>>,
    order: VecDeque<ThumbKey>,
    bytes: usize,
}

impl ThumbCache {
    fn get(&self, key: &ThumbKey) -> Option<Arc<Vec<u8>>> {
        self.entries.get(key).cloned()
    }

    fn insert(&mut self, key: ThumbKey, value: Arc<Vec<u8>>) {
        if value.len() > THUMB_CACHE_BYTES || self.entries.contains_key(&key) {
            return;
        }
        self.bytes += value.len();
        self.order.push_back(key.clone());
        self.entries.insert(key, value);
        while self.bytes > THUMB_CACHE_BYTES {
            let Some(oldest) = self.order.pop_front() else {
                break;
            };
            if let Some(evicted) = self.entries.remove(&oldest) {
                self.bytes -= evicted.len();
            }
        }
    }
}

fn render_thumbnail(file: File, edge: u32) -> Result<Vec<u8>, Error> {
    let undecodable = || error(StatusCode::UNSUPPORTED_MEDIA_TYPE, "image could not be decoded");
    let mut reader = ImageReader::new(BufReader::new(file)).with_guessed_format().map_err(file_error)?;
    let mut limits = Limits::default();
    limits.max_image_width = Some(16_384);
    limits.max_image_height = Some(16_384);
    limits.max_alloc = Some(THUMB_MAX_DECODED);
    reader.limits(limits);
    let mut decoder = reader.into_decoder().map_err(|_| undecodable())?;
    // `max_alloc` covers what the decoder itself needs, not the picture it fills.
    if decoder.total_bytes() > THUMB_MAX_DECODED {
        return Err(image_too_large());
    }
    let orientation = decoder.orientation().unwrap_or(Orientation::NoTransforms);
    let mut image = DynamicImage::from_decoder(decoder)
        .map_err(|_| undecodable())?
        .thumbnail(edge, edge);
    image.apply_orientation(orientation);
    let rgb = if image.color().has_alpha() {
        let rgba = image.to_rgba8();
        let mut rgb = image::RgbImage::new(rgba.width(), rgba.height());
        for (target, source) in rgb.pixels_mut().zip(rgba.pixels()) {
            let alpha = u16::from(source[3]);
            for channel in 0..3 {
                let value = u16::from(source[channel]) * alpha + 255 * (255 - alpha);
                target[channel] = (value / 255) as u8;
            }
        }
        rgb
    } else {
        image.to_rgb8()
    };
    let mut out = Vec::new();
    rgb.write_with_encoder(JpegEncoder::new_with_quality(&mut out, 75))
        .map_err(|_| error(StatusCode::INTERNAL_SERVER_ERROR, "thumbnail failed"))?;
    Ok(out)
}

fn image_too_large() -> Error {
    error(StatusCode::PAYLOAD_TOO_LARGE, "image too large for a thumbnail")
}

#[cfg(windows)]
fn known_folder(id: &windows::core::GUID) -> Option<PathBuf> {
    use std::{ffi::OsString, os::windows::ffi::OsStringExt};
    use windows::Win32::{
        Foundation::HANDLE,
        System::Com::CoTaskMemFree,
        UI::Shell::{KF_FLAG_DEFAULT, SHGetKnownFolderPath},
    };
    // SAFETY: the returned buffer is NUL-terminated and freed exactly once.
    unsafe {
        let raw = SHGetKnownFolderPath(id, KF_FLAG_DEFAULT, HANDLE::default()).ok()?;
        let path = PathBuf::from(OsString::from_wide(raw.as_wide()));
        CoTaskMemFree(Some(raw.0 as *const _));
        Some(path)
    }
}

#[cfg(windows)]
fn platform_roots(phone_drop: &Path) -> Vec<Candidate> {
    use windows::Win32::{Storage::FileSystem::{GetDriveTypeW, GetLogicalDrives}, UI::Shell::*};
    let home = std::env::var_os("USERPROFILE").map(PathBuf::from);
    let folders = [
        ("Desktop", FOLDERID_Desktop),
        ("Documents", FOLDERID_Documents),
        ("Downloads", FOLDERID_Downloads),
        ("Pictures", FOLDERID_Pictures),
        ("Videos", FOLDERID_Videos),
        ("Music", FOLDERID_Music),
    ];
    let mut roots: Vec<Candidate> = folders
        .iter()
        .filter_map(|(name, id)| {
            let path = known_folder(id).or_else(|| home.as_ref().map(|home| home.join(name)))?;
            Some(Candidate { name: (*name).into(), path, kind: "folder" })
        })
        .collect();
    roots.push(Candidate { name: "PhoneDrop".into(), path: phone_drop.to_owned(), kind: "folder" });
    // SAFETY: plain Win32 queries with NUL-terminated buffers.
    let mask = unsafe { GetLogicalDrives() };
    for index in 0..26u8 {
        if mask & (1 << index) == 0 {
            continue;
        }
        let letter = (b'A' + index) as char;
        let root = format!("{letter}:\\");
        let wide: Vec<u16> = root.encode_utf16().chain([0]).collect();
        if unsafe { GetDriveTypeW(windows::core::PCWSTR(wide.as_ptr())) } == 3 {
            // DRIVE_FIXED: removable, network and optical drives are left out.
            roots.push(Candidate { name: format!("Local disk ({letter}:)"), path: root.into(), kind: "drive" });
        }
    }
    roots
}

#[cfg(windows)]
fn disk_space(path: &Path) -> (Option<u64>, Option<u64>) {
    use windows::Win32::Storage::FileSystem::GetDiskFreeSpaceExW;
    let wide: Vec<u16> = display(path).encode_utf16().chain([0]).collect();
    let (mut free, mut total) = (0u64, 0u64);
    // SAFETY: valid out pointers and a NUL-terminated path.
    let ok = unsafe {
        GetDiskFreeSpaceExW(windows::core::PCWSTR(wide.as_ptr()), Some(&mut free), Some(&mut total), None)
    }
    .is_ok();
    if ok { (Some(free), Some(total)) } else { (None, None) }
}

/// `path` without links, junctions and `..`.
#[cfg(windows)]
fn real_path(path: &Path) -> Result<PathBuf, Error> {
    fs::canonicalize(path).map_err(file_error)
}

#[cfg(not(windows))]
fn real_path(path: &Path) -> Result<PathBuf, Error> {
    unix::real_path(path, unix::MOUNT_WAIT)
}

/// A folder item's own metadata (links not followed), None when it can't be had.
#[cfg(windows)]
fn item_metadata(item: &fs::DirEntry) -> Option<Metadata> {
    item.metadata().ok()
}

/// As on Windows; a network mount that does not answer is left out.
#[cfg(not(windows))]
fn item_metadata(item: &fs::DirEntry, mounts: &unix::Mounts) -> Option<Metadata> {
    let path = item.path();
    if mounts.is_point(&path) && !unix::answers(&path, unix::ROOT_WAIT) {
        return None;
    }
    item.metadata().ok()
}

impl Browser {
    pub fn new(phone_drop: PathBuf, runtime: PathBuf) -> Self {
        #[allow(unused_mut)]
        let deny = vec![runtime];
        #[allow(unused_mut)]
        let mut deny_prefixes = Vec::new();
        #[cfg(windows)]
        {
            use windows::Win32::UI::Shell::{FOLDERID_LocalAppData, FOLDERID_ProgramData};
            // The live agent, dev copies and the lock helper's pipe key all live here.
            for id in [FOLDERID_LocalAppData, FOLDERID_ProgramData] {
                if let Some(folder) = known_folder(&id) {
                    deny_prefixes.push((folder, "home-hub".to_owned()));
                }
            }
        }
        Self::build(phone_drop, deny, deny_prefixes, None)
    }

    fn build(
        phone_drop: PathBuf,
        deny: Vec<PathBuf>,
        deny_prefixes: Vec<(PathBuf, String)>,
        fixed_roots: Option<Vec<Candidate>>,
    ) -> Self {
        let canonical = |path: PathBuf| fs::canonicalize(&path).unwrap_or(path);
        let deny = deny.into_iter().map(canonical).collect();
        let phone_drop = canonical(phone_drop);
        let deny_prefixes = deny_prefixes
            .into_iter()
            .map(|(parent, prefix)| (canonical(parent), prefix.to_lowercase()))
            .collect();
        Self(Arc::new(Inner {
            phone_drop,
            deny,
            deny_prefixes,
            fixed_roots,
            thumbs: Mutex::new(ThumbCache::default()),
            thumb_slot: Arc::new(Semaphore::new(1)),
        }))
    }

    /// The roots that exist now. `within`: only those that can hold that real path matter, so a
    /// network drive it is not on is not asked.
    fn roots(&self, within: Option<&Path>) -> Vec<Root> {
        #[cfg(windows)]
        let _ = within;
        #[cfg(not(windows))]
        let mounts = unix::Mounts::read();
        let candidates = match &self.0.fixed_roots {
            Some(roots) => roots.clone(),
            None => platform_roots(&self.0.phone_drop),
        };
        let mut roots: Vec<Root> = Vec::new();
        for Candidate { name, path, kind } in candidates {
            #[cfg(not(windows))]
            if within.is_some_and(|within| mounts.apart(&path, within)) {
                continue;
            }
            #[cfg(windows)]
            let real = real_path(&path);
            #[cfg(not(windows))]
            let real = unix::real_path(&path, unix::ROOT_WAIT);
            let Ok(path) = real else { continue };
            if !fs::metadata(&path).is_ok_and(|m| m.is_dir())
                || self.denied(&path)
                || roots.iter().any(|root| root.path == path)
            {
                continue;
            }
            roots.push(Root { name, path, kind });
        }
        roots
    }

    fn denied(&self, path: &Path) -> bool {
        #[cfg(not(windows))]
        if unix::refused(path) {
            return true;
        }
        // The Linux agent keeps PhoneDrop in its own folder: that one folder of it is shared.
        let shared = |deny: &Path| self.0.phone_drop.starts_with(deny) && path.starts_with(&self.0.phone_drop);
        self.0.deny.iter().any(|deny| path.starts_with(deny) && !shared(deny))
            || self.0.deny_prefixes.iter().any(|(parent, prefix)| {
                path.strip_prefix(parent).ok().and_then(|rest| rest.components().next()).is_some_and(|first| {
                    first.as_os_str().to_string_lossy().to_lowercase().starts_with(prefix.as_str())
                })
            })
    }

    /// Canonical path inside a root, plus the roots it was checked against.
    fn resolve(&self, raw: &str) -> Result<(PathBuf, Vec<Root>), Error> {
        let path = check_raw(raw)?;
        let canonical = real_path(path)?;
        let roots = self.roots(Some(&canonical));
        self.check(&canonical, &roots)?;
        Ok((canonical, roots))
    }

    /// Open the real path of a file that [`Self::resolve`] allowed, for reading. On Linux the rules are
    /// applied again to what was opened: a folder on the way may have been swapped for a link since.
    #[cfg_attr(windows, allow(unused_variables))]
    fn open(&self, path: &Path, roots: &[Root]) -> Result<(File, Metadata), Error> {
        #[cfg(windows)]
        let file = File::open(path).map_err(file_error)?;
        #[cfg(not(windows))]
        let file = {
            use std::os::{fd::AsRawFd, unix::fs::OpenOptionsExt};
            // NONBLOCK: opening a pipe never waits (it is then refused as "not a file").
            let file = fs::OpenOptions::new().read(true).custom_flags(libc::O_NONBLOCK | libc::O_NOCTTY).open(path).map_err(file_error)?;
            let opened = fs::read_link(format!("/proc/self/fd/{}", file.as_raw_fd())).map_err(file_error)?;
            self.check(&opened, roots)?;
            file
        };
        let metadata = file.metadata().map_err(file_error)?;
        if !metadata.is_file() {
            return Err(error(StatusCode::BAD_REQUEST, "not a file"));
        }
        Ok((file, metadata))
    }

    /// Whether a real path may be served: inside a root, not denied, nothing hidden on the way.
    fn check(&self, canonical: &Path, roots: &[Root]) -> Result<(), Error> {
        let forbidden = || error(StatusCode::FORBIDDEN, "outside the shared folders");
        let Some(root) = innermost(canonical, roots) else { return Err(forbidden()) };
        if self.denied(canonical) {
            return Err(forbidden());
        }
        // Hidden/system folders and files are refused on direct requests too, matching
        // what listings show (AppData, .ssh, desktop.ini, upload temp files ...).
        let mut current = root.path.clone();
        for part in canonical.strip_prefix(&root.path).map_err(|_| forbidden())?.components() {
            current.push(part);
            let metadata = fs::symlink_metadata(&current).map_err(file_error)?;
            let name = part.as_os_str().to_string_lossy();
            if attrs(&current, &metadata).hidden || name.starts_with(UPLOAD_PREFIX) {
                return Err(forbidden());
            }
        }
        Ok(())
    }

    #[cfg_attr(windows, allow(unused_variables))]
    fn entry(&self, dir: &Path, name: String, metadata: &Metadata, roots: &[Root]) -> Option<Entry> {
        let path = dir.join(&name);
        #[cfg_attr(windows, allow(unused_mut))]
        let mut attrs = attrs(&path, metadata);
        if attrs.hidden || name.starts_with(UPLOAD_PREFIX) || self.denied(&path) {
            return None;
        }
        // Linux: a link is shown as what it points to, and only if opening it would be allowed.
        #[cfg(not(windows))]
        let target;
        #[cfg(not(windows))]
        let metadata = if attrs.reparse {
            let real = real_path(&path).ok()?;
            self.check(&real, roots).ok()?;
            target = fs::metadata(&real).ok()?;
            attrs.dir = target.is_dir();
            &target
        } else {
            metadata
        };
        Some(Entry {
            kind: kind(&name, attrs.dir),
            thumb: !attrs.dir && !attrs.offline && thumbable(&name) && metadata.len() <= THUMB_MAX_SOURCE,
            size: if attrs.dir { 0 } else { metadata.len() },
            mtime: mtime_ms(metadata),
            is_dir: attrs.dir,
            path: display(&path),
            name,
        })
    }

    fn root_infos(&self) -> Vec<RootInfo> {
        self.roots(None)
            .into_iter()
            .map(|root| {
                let (free, total) = if root.kind == "drive" { disk_space(&root.path) } else { (None, None) };
                RootInfo { name: root.name, path: display(&root.path), kind: root.kind, free, total }
            })
            .collect()
    }

    fn list(&self, raw: &str) -> Result<Listing, Error> {
        let (dir, roots) = self.resolve(raw)?;
        if !fs::metadata(&dir).map_err(file_error)?.is_dir() {
            return Err(error(StatusCode::BAD_REQUEST, "not a folder"));
        }
        let mut entries = Vec::new();
        let mut truncated = false;
        #[cfg(not(windows))]
        let mounts = unix::Mounts::read();
        for item in fs::read_dir(&dir).map_err(file_error)? {
            let Ok(item) = item else { continue };
            let Ok(name) = item.file_name().into_string() else { continue };
            #[cfg(windows)]
            let metadata = item_metadata(&item);
            #[cfg(not(windows))]
            let metadata = item_metadata(&item, &mounts);
            let Some(entry) = metadata.and_then(|metadata| self.entry(&dir, name, &metadata, &roots)) else { continue };
            if entries.len() >= MAX_LIST {
                truncated = true;
                break;
            }
            entries.push(entry);
        }
        entries.sort_by_cached_key(|entry| (!entry.is_dir, entry.name.to_lowercase()));
        Ok(Listing { path: display(&dir), crumbs: crumbs(&dir, &roots), entries, truncated })
    }

    fn search(&self, raw: &str, query: &str, limit: Option<usize>, depth: Option<usize>) -> Result<SearchResult, Error> {
        let query = query.trim();
        if query.is_empty() || query.chars().count() > 128 {
            return Err(error(StatusCode::BAD_REQUEST, "invalid search"));
        }
        let needle = query.to_lowercase();
        let limit = limit.unwrap_or(SEARCH_DEFAULT_LIMIT).clamp(1, SEARCH_MAX_LIMIT);
        let max_depth = depth.unwrap_or(SEARCH_DEFAULT_DEPTH).min(SEARCH_MAX_DEPTH);
        let (start, roots) = self.resolve(raw)?;
        if !fs::metadata(&start).map_err(file_error)?.is_dir() {
            return Err(error(StatusCode::BAD_REQUEST, "not a folder"));
        }
        let deadline = Instant::now() + SEARCH_DEADLINE;
        #[cfg(not(windows))]
        let mounts = unix::Mounts::read();
        let mut queue = VecDeque::from([(start, 0usize)]);
        let (mut entries, mut visited, mut truncated) = (Vec::new(), 0usize, false);
        'walk: while let Some((dir, level)) = queue.pop_front() {
            // Access-denied and vanished folders are skipped rather than failing the search.
            let Ok(items) = fs::read_dir(&dir) else { continue };
            for item in items {
                visited += 1;
                if visited > SEARCH_MAX_VISITED || Instant::now() > deadline {
                    truncated = true;
                    break 'walk;
                }
                let Ok(item) = item else { continue };
                let Ok(name) = item.file_name().into_string() else { continue };
                let matches = name.to_lowercase().contains(&needle);
                if !matches && !item.file_type().is_ok_and(|kind| kind.is_dir()) {
                    continue;
                }
                #[cfg(windows)]
                let (metadata, passed_by) = (item_metadata(&item), false);
                #[cfg(not(windows))]
                let passed_by = unix::search_skips(&name) || mounts.is_point(&item.path());
                #[cfg(not(windows))]
                let metadata = if matches || !passed_by { item_metadata(&item, &mounts) } else { None };
                let Some(metadata) = metadata else { continue };
                let path = dir.join(&name);
                let attrs = attrs(&path, &metadata);
                // Junctions and symlinks are never followed (no loops); cloud placeholder
                // folders (OneDrive) are, and only enumerating them never hydrates files.
                let descend = attrs.dir && !attrs.reparse && !attrs.hidden && !passed_by && level < max_depth;
                if matches && let Some(entry) = self.entry(&dir, name, &metadata, &roots) {
                    entries.push(entry);
                    if entries.len() >= limit {
                        truncated = true;
                        break 'walk;
                    }
                }
                if descend && !self.denied(&path) {
                    queue.push_back((path, level + 1));
                }
            }
        }
        Ok(SearchResult { entries, truncated })
    }
}

fn innermost<'a>(path: &Path, roots: &'a [Root]) -> Option<&'a Root> {
    roots
        .iter()
        .filter(|root| path.starts_with(&root.path))
        .max_by_key(|root| root.path.components().count())
}

/// Breadcrumbs from the innermost root containing `path` down to `path`.
fn crumbs(path: &Path, roots: &[Root]) -> Vec<Crumb> {
    let Some(root) = innermost(path, roots) else { return Vec::new() };
    let mut crumbs = vec![Crumb { name: root.name.clone(), path: display(&root.path) }];
    let mut current = root.path.clone();
    if let Ok(rest) = path.strip_prefix(&root.path) {
        for part in rest.components() {
            current.push(part);
            crumbs.push(Crumb { name: part.as_os_str().to_string_lossy().into_owned(), path: display(&current) });
        }
    }
    crumbs
}

async fn blocking<T: Send + 'static>(
    work: impl FnOnce() -> Result<T, Error> + Send + 'static,
) -> Result<T, Error> {
    let work = tokio::task::spawn_blocking(work);
    // A network mount can die between its answer and the read: the thread stays behind, the reply doesn't.
    #[cfg(not(windows))]
    let work = async {
        match tokio::time::timeout(REQUEST_LIMIT, work).await {
            Ok(done) => done,
            Err(_) => Ok(Err(error(StatusCode::GATEWAY_TIMEOUT, "this folder is not answering"))),
        }
    };
    work.await
        .map_err(|_| error(StatusCode::INTERNAL_SERVER_ERROR, "file operation failed"))?
}

/// The five read-only routes, for an agent whose router state is not a [`Browser`] (the Linux PC).
#[cfg(not(windows))]
pub fn router<S: Clone + Send + Sync + 'static>(browser: Browser) -> axum::Router<S> {
    use axum::routing::get;
    axum::Router::new()
        .route("/api/browse/roots", get(roots))
        .route("/api/browse/list", get(list))
        .route("/api/browse/search", get(search))
        .route("/api/browse/file", get(download))
        .route("/api/browse/thumb", get(thumbnail))
        .with_state(browser)
}

pub async fn roots(State(browser): State<Browser>) -> Result<Json<Vec<RootInfo>>, Error> {
    blocking(move || Ok(browser.root_infos())).await.map(Json)
}

pub async fn list(
    State(browser): State<Browser>,
    Query(PathQuery { path }): Query<PathQuery>,
) -> Result<Json<Listing>, Error> {
    blocking(move || browser.list(&path)).await.map(Json)
}

pub async fn search(
    State(browser): State<Browser>,
    Query(query): Query<SearchQuery>,
) -> Result<Json<SearchResult>, Error> {
    blocking(move || browser.search(&query.path, &query.q, query.limit, query.depth))
        .await
        .map(Json)
}

pub async fn download(
    State(browser): State<Browser>,
    Query(PathQuery { path }): Query<PathQuery>,
    headers: HeaderMap,
) -> Result<Response, Error> {
    let range = headers.get(header::RANGE).and_then(|value| value.to_str().ok()).map(str::to_owned);
    let (file, size, name, range) = blocking(move || {
        let (path, roots) = browser.resolve(&path)?;
        // Before opening: a folder can't be opened as a file on Windows.
        if !fs::metadata(&path).map_err(file_error)?.is_file() {
            return Err(error(StatusCode::BAD_REQUEST, "not a file"));
        }
        let (mut file, metadata) = browser.open(&path, &roots)?;
        let size = metadata.len();
        let range = parse_range(range.as_deref(), size);
        if let RangeRequest::Partial(start, _) = range {
            file.seek(SeekFrom::Start(start)).map_err(file_error)?;
        }
        let name = path.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
        Ok((file, size, name, range))
    })
    .await?;
    let common = [
        (header::ACCEPT_RANGES, HeaderValue::from_static("bytes")),
        (header::CONTENT_TYPE, HeaderValue::from_static(mime(&name))),
        (
            header::CONTENT_DISPOSITION,
            HeaderValue::from_str(&content_disposition(&name)).unwrap_or(HeaderValue::from_static("attachment")),
        ),
    ];
    let file = tokio::fs::File::from_std(file);
    let (status, length, content_range) = match range {
        RangeRequest::Full => (StatusCode::OK, size, None),
        RangeRequest::Partial(start, end) => {
            (StatusCode::PARTIAL_CONTENT, end - start + 1, Some(format!("bytes {start}-{end}/{size}")))
        }
        RangeRequest::Unsatisfiable => {
            let mut response = (StatusCode::RANGE_NOT_SATISFIABLE, common).into_response();
            if let Ok(value) = HeaderValue::from_str(&format!("bytes */{size}")) {
                response.headers_mut().insert(header::CONTENT_RANGE, value);
            }
            return Ok(response);
        }
    };
    let mut response = (status, common, Body::from_stream(ReaderStream::new(file.take(length)))).into_response();
    let headers = response.headers_mut();
    headers.insert(header::CONTENT_LENGTH, HeaderValue::from(length));
    if let Some(value) = content_range.and_then(|value| HeaderValue::from_str(&value).ok()) {
        headers.insert(header::CONTENT_RANGE, value);
    }
    Ok(response)
}

pub async fn thumbnail(
    State(browser): State<Browser>,
    Query(ThumbQuery { path, s }): Query<ThumbQuery>,
) -> Result<Response, Error> {
    let edge = s.unwrap_or(THUMB_DEFAULT).clamp(64, 512);
    let lookup = browser.clone();
    let (key, file) = blocking(move || {
        let (path, roots) = lookup.resolve(&path)?;
        let metadata = fs::metadata(&path).map_err(file_error)?;
        let name = path.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
        if !metadata.is_file() || !thumbable(&name) || attrs(&path, &metadata).offline {
            return Err(error(StatusCode::UNSUPPORTED_MEDIA_TYPE, "no thumbnail for this file"));
        }
        let (file, metadata) = lookup.open(&path, &roots)?;
        if metadata.len() > THUMB_MAX_SOURCE {
            return Err(image_too_large());
        }
        Ok((ThumbKey { size: metadata.len(), mtime: mtime_ms(&metadata), edge, path }, file))
    })
    .await?;
    let cached = || browser.0.thumbs.lock().ok().and_then(|cache| cache.get(&key));
    let bytes = match cached() {
        Some(bytes) => bytes,
        None => {
            // One decode at a time bounds CPU and memory while a grid scrolls. The decode itself holds
            // the permit: it runs on when its request is given up.
            let turn = browser.0.thumb_slot.clone().acquire_owned();
            let Ok(Ok(permit)) = tokio::time::timeout(REQUEST_LIMIT, turn).await else {
                return Err(error(StatusCode::SERVICE_UNAVAILABLE, "busy"));
            };
            match cached() {
                Some(bytes) => bytes,
                None => {
                    let browser = browser.clone();
                    blocking(move || {
                        let _permit = permit;
                        let bytes = Arc::new(render_thumbnail(file, edge)?);
                        if let Ok(mut cache) = browser.0.thumbs.lock() {
                            cache.insert(key, bytes.clone());
                        }
                        Ok(bytes)
                    })
                    .await?
                }
            }
        }
    };
    Ok((
        [
            (header::CONTENT_TYPE, "image/jpeg"),
            (header::CACHE_CONTROL, "private, max-age=86400"),
        ],
        bytes.as_ref().clone(),
    )
        .into_response())
}

#[cfg(test)]
mod tests {
    use super::*;

    /// In the build folder, not in `/tmp`: that is never served on Linux.
    fn tempdir() -> tempfile::TempDir {
        tempfile::tempdir_in(std::env::current_exe().unwrap().parent().unwrap()).unwrap()
    }

    fn browser(root: &Path, deny: Vec<PathBuf>) -> Browser {
        let roots = vec![Candidate { name: "Root".into(), path: root.to_owned(), kind: "folder" }];
        Browser::build(root.join("PhoneDrop"), deny, Vec::new(), Some(roots))
    }

    #[test]
    fn rejects_relative_traversal_and_special_paths() {
        for raw in ["", "relative/x", "a\0b", "/a/../b", r"/a\..\b", "..", "/a/\nb"] {
            assert!(check_raw(raw).is_err(), "{raw:?}");
        }
        #[cfg(windows)]
        for raw in [
            r"\\server\share\x",
            r"\\?\C:\Windows",
            r"\\.\PhysicalDrive0",
            r"C:\x\file.txt:secret",
            r"C:relative",
            r"C:\a\...\b",
            r"C:\a\.. \b",
            "/etc/passwd",
        ] {
            assert!(check_raw(raw).is_err(), "{raw:?}");
        }
        #[cfg(windows)]
        assert!(check_raw(r"C:\Users\x\Desktop\a b.txt").is_ok());
        #[cfg(not(windows))]
        assert!(check_raw("/home/x/Desktop/a b.txt").is_ok());
    }

    #[test]
    fn resolves_only_inside_roots_and_outside_deny_list() {
        let base = tempdir();
        let shared = base.path().join("shared");
        let secret = base.path().join("secret");
        let runtime = shared.join("runtime");
        fs::create_dir_all(shared.join("sub")).unwrap();
        fs::create_dir_all(&secret).unwrap();
        fs::create_dir_all(&runtime).unwrap();
        fs::write(secret.join("key.txt"), b"x").unwrap();
        fs::write(runtime.join(".token"), b"x").unwrap();
        let browser = browser(&shared, vec![runtime.clone()]);
        assert!(browser.resolve(&display(&shared.join("sub"))).is_ok());
        let outside = browser.resolve(&display(&secret.join("key.txt"))).unwrap_err();
        assert_eq!(outside.0, StatusCode::FORBIDDEN);
        let denied = browser.resolve(&display(&runtime.join(".token"))).unwrap_err();
        assert_eq!(denied.0, StatusCode::FORBIDDEN);
        let missing = browser.resolve(&display(&shared.join("nope"))).unwrap_err();
        assert_eq!(missing.0, StatusCode::NOT_FOUND);
        let listing = browser.list(&display(&shared)).unwrap();
        assert!(listing.entries.iter().all(|entry| entry.name != "runtime"));
    }

    #[cfg(windows)]
    #[test]
    fn rejects_reserved_device_names() {
        let prefix = r"C:\x";
        for name in ["NUL", "con", "Aux.txt", "COM1", "lpt9.log", "nul ", "CONOUT$", "COM\u{b9}"] {
            let raw = format!("{prefix}/{name}");
            assert!(check_raw(&raw).is_err(), "{raw:?}");
        }
        for name in ["null", "console.txt", "COM10", "LPT", "auxiliary", "com1x"] {
            let raw = format!("{prefix}/{name}");
            assert!(check_raw(&raw).is_ok(), "{raw:?}");
        }
    }

    #[test]
    fn refuses_hidden_paths_on_direct_requests() {
        let base = tempdir();
        let shared = base.path().join("shared");
        let hidden = shared.join(hidden_dir(&shared));
        fs::create_dir_all(&hidden).unwrap();
        fs::write(hidden.join("id_ed25519"), b"x").unwrap();
        fs::write(shared.join(".hub-upload-9"), b"x").unwrap();
        fs::write(shared.join("plain.txt"), b"x").unwrap();
        let browser = browser(&shared, Vec::new());
        for path in [hidden.clone(), hidden.join("id_ed25519"), shared.join(".hub-upload-9")] {
            let err = browser.resolve(&display(&path)).unwrap_err();
            assert_eq!(err.0, StatusCode::FORBIDDEN, "{path:?}");
        }
        assert!(browser.list(&display(&hidden)).is_err());
        assert!(browser.resolve(&display(&shared.join("plain.txt"))).is_ok());
        // The root itself may carry hidden/system attributes (drive roots do).
        fs::write(hidden.join("plain.txt"), b"x").unwrap();
        let inside = super::tests::browser(&hidden, Vec::new());
        assert!(inside.resolve(&display(&hidden.join("plain.txt"))).is_ok());
    }

    /// A folder the platform treats as hidden: a dotfile, plus the attribute on Windows.
    fn hidden_dir(shared: &Path) -> &'static str {
        #[cfg(windows)]
        {
            fs::create_dir_all(shared.join(".ssh")).unwrap();
            let status = std::process::Command::new("attrib")
                .arg("+h")
                .arg(shared.join(".ssh"))
                .status()
                .unwrap();
            assert!(status.success());
        }
        #[cfg(not(windows))]
        let _ = shared;
        ".ssh"
    }

    #[test]
    fn deny_prefixes_cover_every_matching_sibling() {
        let base = tempdir();
        let shared = base.path().join("shared");
        let local = shared.join("Local");
        for name in ["home-hub", "home-hub-dev", "HOME-HUB-helper", "other"] {
            fs::create_dir_all(local.join(name)).unwrap();
            fs::write(local.join(name).join("pipe.txt"), b"x").unwrap();
        }
        let roots = vec![Candidate { name: "Root".into(), path: shared.clone(), kind: "folder" }];
        let browser = Browser::build(shared.join("PhoneDrop"), Vec::new(), vec![(local.clone(), "home-hub".into())], Some(roots));
        for name in ["home-hub", "home-hub-dev", "HOME-HUB-helper"] {
            let err = browser.resolve(&display(&local.join(name).join("pipe.txt"))).unwrap_err();
            assert_eq!(err.0, StatusCode::FORBIDDEN, "{name}");
        }
        assert!(browser.resolve(&display(&local.join("other").join("pipe.txt"))).is_ok());
        let names: Vec<_> = browser.list(&display(&local)).unwrap().entries.into_iter().map(|e| e.name).collect();
        assert_eq!(names, ["other"]);
        let found = browser.search(&display(&shared), "pipe", None, None).unwrap();
        assert_eq!(found.entries.len(), 1);
    }

    #[cfg(unix)]
    #[test]
    fn symlink_escape_is_rejected_and_loops_do_not_hang_search() {
        let base = tempdir();
        let shared = base.path().join("shared");
        let secret = base.path().join("secret");
        fs::create_dir_all(shared.join("a/b")).unwrap();
        fs::create_dir_all(&secret).unwrap();
        fs::write(secret.join("key.txt"), b"x").unwrap();
        fs::write(shared.join("a/b/needle.txt"), b"x").unwrap();
        std::os::unix::fs::symlink(&secret, shared.join("escape")).unwrap();
        std::os::unix::fs::symlink(&shared, shared.join("a/loop")).unwrap();
        fs::create_dir_all(shared.join(".ssh")).unwrap();
        fs::write(shared.join(".ssh/config"), b"x").unwrap();
        std::os::unix::fs::symlink(shared.join(".ssh"), shared.join("sshlink")).unwrap();
        std::os::unix::fs::symlink("../.ssh/config", shared.join("a/conf.txt")).unwrap();
        let browser = browser(&shared, Vec::new());
        let escaped = browser.resolve(&display(&shared.join("escape/key.txt"))).unwrap_err();
        assert_eq!(escaped.0, StatusCode::FORBIDDEN);
        // A link into a hidden folder inside the root is refused and not shown either.
        for link in ["sshlink", "sshlink/config", "a/conf.txt"] {
            assert_eq!(browser.resolve(&display(&shared.join(link))).unwrap_err().0, StatusCode::FORBIDDEN, "{link}");
        }
        let names: Vec<_> = browser.list(&display(&shared)).unwrap().entries.into_iter().map(|e| e.name).collect();
        assert_eq!(names, ["a"]);
        let found = browser.search(&display(&shared), "NEEDLE", None, None).unwrap();
        assert_eq!(found.entries.len(), 1);
        assert!(!found.truncated);
        assert!(found.entries[0].path.ends_with("needle.txt"));
        let keyless = browser.search(&display(&shared), "key", None, None).unwrap();
        assert!(keyless.entries.is_empty());
    }

    #[cfg(unix)]
    #[test]
    fn a_folder_swapped_after_the_check_is_not_served() {
        let base = tempdir();
        let (shared, secret) = (base.path().join("shared"), base.path().join("secret"));
        fs::create_dir_all(shared.join("a")).unwrap();
        fs::create_dir_all(shared.join(".ssh")).unwrap();
        fs::create_dir_all(&secret).unwrap();
        for dir in [shared.join("a"), shared.join(".ssh"), secret.clone()] {
            fs::write(dir.join("x.txt"), b"x").unwrap();
        }
        let browser = browser(&shared, Vec::new());
        let (path, roots) = browser.resolve(&display(&shared.join("a/x.txt"))).unwrap();
        assert_eq!(browser.open(&path, &roots).unwrap().1.len(), 1);
        fs::rename(shared.join("a"), shared.join("was-a")).unwrap();
        for target in [&secret, &shared.join(".ssh")] {
            std::os::unix::fs::symlink(target, shared.join("a")).unwrap();
            assert_eq!(browser.open(&path, &roots).unwrap_err().0, StatusCode::FORBIDDEN, "{target:?}");
            fs::remove_file(shared.join("a")).unwrap();
        }
        // A pipe in its place neither hangs nor is served.
        fs::create_dir(shared.join("a")).unwrap();
        assert!(std::process::Command::new("mkfifo").arg(&path).status().unwrap().success());
        assert_eq!(browser.open(&path, &roots).unwrap_err().0, StatusCode::BAD_REQUEST);
    }

    #[cfg(windows)]
    #[test]
    fn junction_escape_is_rejected_and_junction_loops_do_not_hang_search() {
        let junction = |link: &Path, target: &Path| {
            let status = std::process::Command::new("cmd")
                .args(["/C", "mklink", "/J"])
                .arg(link)
                .arg(target)
                .stdout(std::process::Stdio::null())
                .status()
                .unwrap();
            assert!(status.success());
        };
        let base = tempdir();
        let shared = base.path().join("shared");
        let secret = base.path().join("secret");
        fs::create_dir_all(shared.join("a")).unwrap();
        fs::create_dir_all(&secret).unwrap();
        fs::write(secret.join("key.txt"), b"x").unwrap();
        fs::write(shared.join("a").join("needle.txt"), b"x").unwrap();
        junction(&shared.join("escape"), &secret);
        junction(&shared.join("a").join("loop"), &shared);
        let browser = browser(&shared, Vec::new());
        let escaped = browser
            .resolve(&display(&shared.join("escape").join("key.txt")))
            .unwrap_err();
        assert_eq!(escaped.0, StatusCode::FORBIDDEN);
        let found = browser.search(&display(&shared), "needle", None, None).unwrap();
        assert_eq!(found.entries.len(), 1);
        assert!(!found.truncated);
        let listing = browser.list(&display(&shared)).unwrap();
        assert!(listing.entries.iter().any(|entry| entry.name == "escape" && entry.is_dir));
    }

    #[test]
    fn lists_folders_first_with_kinds_and_crumbs() {
        let base = tempdir();
        let shared = base.path().join("shared");
        fs::create_dir_all(shared.join("Zeta")).unwrap();
        fs::write(shared.join("alpha.JPG"), b"x").unwrap();
        fs::write(shared.join("beta.mp4"), b"xyz").unwrap();
        fs::write(shared.join(".hub-upload-123"), b"x").unwrap();
        let browser = browser(&shared, Vec::new());
        let listing = browser.list(&display(&shared.join("Zeta"))).unwrap();
        assert_eq!(listing.crumbs.len(), 2);
        assert_eq!(listing.crumbs[0].name, "Root");
        assert_eq!(listing.crumbs[1].name, "Zeta");
        let listing = browser.list(&display(&shared)).unwrap();
        let names: Vec<_> = listing.entries.iter().map(|entry| entry.name.as_str()).collect();
        assert_eq!(names, ["Zeta", "alpha.JPG", "beta.mp4"]);
        assert_eq!(listing.entries[0].kind, "dir");
        assert_eq!(listing.entries[1].kind, "image");
        assert!(listing.entries[1].thumb);
        assert_eq!(listing.entries[2].kind, "video");
        assert_eq!(listing.entries[2].size, 3);
        let not_dir = browser.list(&display(&shared.join("beta.mp4"))).unwrap_err();
        assert_eq!(not_dir.0, StatusCode::BAD_REQUEST);
    }

    #[test]
    fn search_respects_limits_and_depth() {
        let base = tempdir();
        let shared = base.path().join("shared");
        let deep = shared.join("1/2/3");
        fs::create_dir_all(&deep).unwrap();
        for index in 0..5 {
            fs::write(shared.join(format!("match{index}.txt")), b"x").unwrap();
        }
        fs::write(deep.join("match-deep.txt"), b"x").unwrap();
        let browser = browser(&shared, Vec::new());
        let limited = browser.search(&display(&shared), "match", Some(2), None).unwrap();
        assert_eq!(limited.entries.len(), 2);
        assert!(limited.truncated);
        let shallow = browser.search(&display(&shared), "deep", None, Some(1)).unwrap();
        assert!(shallow.entries.is_empty());
        let full = browser.search(&display(&shared), "deep", None, None).unwrap();
        assert_eq!(full.entries.len(), 1);
        assert!(browser.search(&display(&shared), "  ", None, None).is_err());
    }

    #[test]
    fn parses_single_byte_ranges() {
        assert_eq!(parse_range(None, 100), RangeRequest::Full);
        assert_eq!(parse_range(Some("bytes=0-9"), 100), RangeRequest::Partial(0, 9));
        assert_eq!(parse_range(Some("bytes=90-"), 100), RangeRequest::Partial(90, 99));
        assert_eq!(parse_range(Some("bytes=90-500"), 100), RangeRequest::Partial(90, 99));
        assert_eq!(parse_range(Some("bytes=-10"), 100), RangeRequest::Partial(90, 99));
        assert_eq!(parse_range(Some("bytes=-500"), 100), RangeRequest::Partial(0, 99));
        assert_eq!(parse_range(Some("bytes=100-"), 100), RangeRequest::Unsatisfiable);
        assert_eq!(parse_range(Some("bytes=-0"), 100), RangeRequest::Unsatisfiable);
        assert_eq!(parse_range(Some("bytes=0-"), 0), RangeRequest::Unsatisfiable);
        assert_eq!(parse_range(Some("bytes=5-1"), 100), RangeRequest::Full);
        assert_eq!(parse_range(Some("bytes=0-1,5-6"), 100), RangeRequest::Full);
        assert_eq!(parse_range(Some("items=0-1"), 100), RangeRequest::Full);
        assert_eq!(parse_range(Some("bytes=x-1"), 100), RangeRequest::Full);
    }

    #[test]
    fn encodes_download_names() {
        assert_eq!(
            content_disposition("café \"x\".jpg"),
            "attachment; filename=\"caf_ _x_.jpg\"; filename*=UTF-8''caf%C3%A9%20%22x%22.jpg"
        );
        assert!(HeaderValue::from_str(&content_disposition("ფაილი\n.txt")).is_ok());
    }

    #[test]
    fn renders_small_jpeg_thumbnails_and_caches_them() {
        let base = tempdir();
        let source = base.path().join("big.png");
        let image = image::RgbaImage::from_fn(1200, 600, |x, _| image::Rgba([(x % 256) as u8, 40, 200, 128]));
        image.save(&source).unwrap();
        let render = |path: &Path| render_thumbnail(File::open(path).unwrap(), 256);
        let bytes = render(&source).unwrap();
        assert_eq!(&bytes[..2], &[0xFF, 0xD8]);
        let decoded = image::load_from_memory(&bytes).unwrap();
        assert_eq!((decoded.width(), decoded.height()), (256, 128));
        fs::write(base.path().join("fake.png"), b"not an image").unwrap();
        let err = render(&base.path().join("fake.png")).unwrap_err();
        assert_eq!(err.0, StatusCode::UNSUPPORTED_MEDIA_TYPE);
        // 54 bytes that unfold to 16384 x 16384 x 3.
        let mut bomb = b"BM\x36\0\0\0\0\0\0\0\x36\0\0\0\x28\0\0\0\0\x40\0\0\0\x40\0\0\x01\0\x18\0".to_vec();
        bomb.resize(54, 0);
        fs::write(base.path().join("bomb.bmp"), bomb).unwrap();
        assert_eq!(render(&base.path().join("bomb.bmp")).unwrap_err().0, StatusCode::PAYLOAD_TOO_LARGE);

        let mut cache = ThumbCache::default();
        let key = |n: u64| ThumbKey { path: PathBuf::from("x"), size: n, mtime: 0, edge: 256 };
        for n in 0..4 {
            cache.insert(key(n), Arc::new(vec![0; THUMB_CACHE_BYTES / 3]));
        }
        assert!(cache.get(&key(0)).is_none());
        assert!(cache.get(&key(3)).is_some());
        assert!(cache.bytes <= THUMB_CACHE_BYTES);
    }
}
