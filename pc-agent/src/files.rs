use std::{
    io,
    path::{Path, PathBuf},
    sync::Arc,
    time::UNIX_EPOCH,
};

use axum::{
    Json,
    body::Body,
    extract::{Path as UrlPath, Query, State},
    http::{HeaderMap, StatusCode, header},
    response::{IntoResponse, Response},
};
use futures_util::StreamExt;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use tempfile::{Builder, NamedTempFile};
use tokio::{
    fs,
    io::{AsyncReadExt, AsyncWriteExt},
};
use tokio_util::io::ReaderStream;

const MAX_FILE_SIZE: u64 = 2 * 1024 * 1024 * 1024;
const UPLOAD_PREFIX: &str = ".hub-upload-";
pub type Error = (StatusCode, Json<Value>);

/// The folder `/api/files` serves, and the most bytes all its files may hold together (`None`:
/// no total cap, as on pc, whose PhoneDrop is the user's own folder). Past the cap an upload is
/// refused with 409; nothing is ever deleted from PhoneDrop.
#[derive(Clone)]
pub struct Root(pub Arc<PathBuf>, pub Option<u64>);

#[derive(Serialize)]
pub struct FileInfo {
    name: String,
    size: u64,
    mtime: u64,
}

#[derive(Deserialize)]
pub struct Upload {
    name: String,
}

pub fn error(code: StatusCode, message: &str) -> Error {
    (code, Json(json!({"error": message})))
}

fn valid_name(name: &str) -> bool {
    let encoded_len = name.encode_utf16().count();
    if encoded_len == 0
        || encoded_len > 255
        || name.ends_with(['.', ' '])
        || name.chars().any(|c| c < ' ' || r#"\/:*?"<>|"#.contains(c))
    {
        return false;
    }
    let lower = name.to_ascii_lowercase();
    if lower.starts_with(UPLOAD_PREFIX) {
        return false;
    }
    // Windows recognizes device names even when they have a file extension.
    let stem = lower
        .split('.')
        .next()
        .unwrap_or_default()
        .trim_end_matches(' ');
    !matches!(stem, "con" | "prn" | "aux" | "nul" | "conin$" | "conout$")
        && !["com", "lpt"].iter().any(|prefix| {
            stem.strip_prefix(prefix).is_some_and(|digit| {
                matches!(
                    digit,
                    "0" | "1" | "2" | "3" | "4" | "5" | "6" | "7" | "8" | "9" | "¹" | "²" | "³"
                )
            })
        })
}

pub(crate) fn is_reparse(metadata: &std::fs::Metadata) -> bool {
    #[cfg(windows)]
    {
        use std::os::windows::fs::MetadataExt;
        metadata.file_attributes() & 0x400 != 0
    }
    #[cfg(not(windows))]
    {
        metadata.is_symlink()
    }
}

async fn check_root(root: &Path) -> Result<(), Error> {
    let metadata = fs::symlink_metadata(root).await.map_err(file_error)?;
    if !metadata.is_dir() || is_reparse(&metadata) {
        return Err(error(
            StatusCode::CONFLICT,
            "PhoneDrop must be a regular directory",
        ));
    }
    Ok(())
}

pub(crate) fn file_error(err: io::Error) -> Error {
    // ERROR_SHARING_VIOLATION / ERROR_LOCK_VIOLATION: another program holds the file.
    #[cfg(windows)]
    if matches!(err.raw_os_error(), Some(32 | 33)) {
        return error(StatusCode::CONFLICT, "file is in use by another program");
    }
    match err.kind() {
        io::ErrorKind::NotFound => error(StatusCode::NOT_FOUND, "not found"),
        io::ErrorKind::PermissionDenied => error(StatusCode::FORBIDDEN, "file access denied"),
        _ => error(StatusCode::INTERNAL_SERVER_ERROR, "file operation failed"),
    }
}

pub async fn list(State(Root(root, _)): State<Root>) -> Result<Json<Vec<FileInfo>>, Error> {
    check_root(&root).await?;
    let mut dir = fs::read_dir(&*root).await.map_err(file_error)?;
    let mut files = Vec::new();
    while let Some(entry) = dir.next_entry().await.map_err(file_error)? {
        let Ok(name) = entry.file_name().into_string() else {
            continue;
        };
        if !valid_name(&name) {
            continue;
        }
        let Ok(metadata) = fs::symlink_metadata(entry.path()).await else {
            continue;
        };
        if !metadata.is_file() || is_reparse(&metadata) {
            continue;
        }
        let mtime = metadata
            .modified()
            .ok()
            .and_then(|time| time.duration_since(UNIX_EPOCH).ok())
            .map_or(0, |elapsed| elapsed.as_millis() as u64);
        files.push(FileInfo {
            name,
            size: metadata.len(),
            mtime,
        });
    }
    files.sort_unstable_by(|a, b| b.mtime.cmp(&a.mtime).then_with(|| a.name.cmp(&b.name)));
    Ok(Json(files))
}

pub async fn download(
    State(Root(root, _)): State<Root>,
    UrlPath(name): UrlPath<String>,
) -> Result<Response, Error> {
    if !valid_name(&name) {
        return Err(error(StatusCode::BAD_REQUEST, "invalid file name"));
    }
    check_root(&root).await?;
    let path = root.join(name);
    let mut options = fs::OpenOptions::new();
    options.read(true);
    #[cfg(windows)]
    options.custom_flags(0x0020_0000); // FILE_FLAG_OPEN_REPARSE_POINT
    let metadata = fs::symlink_metadata(&path).await.map_err(file_error)?;
    if !metadata.is_file() || is_reparse(&metadata) {
        return Err(error(StatusCode::NOT_FOUND, "not found"));
    }
    let file = options.open(path).await.map_err(file_error)?;
    let metadata = file.metadata().await.map_err(file_error)?;
    if !metadata.is_file() || is_reparse(&metadata) {
        return Err(error(StatusCode::NOT_FOUND, "not found"));
    }
    let size = metadata.len();
    if size > MAX_FILE_SIZE {
        return Err(error(StatusCode::PAYLOAD_TOO_LARGE, "file exceeds 2 GiB"));
    }
    let body = Body::from_stream(ReaderStream::new(file.take(size)));
    Ok((
        [
            (header::CONTENT_TYPE, "application/octet-stream".into()),
            (header::CONTENT_LENGTH, size.to_string()),
        ],
        body,
    )
        .into_response())
}

fn deduped_name(name: &str, number: u32) -> String {
    if number == 1 {
        return name.to_owned();
    }
    let suffix = format!(" ({number})");
    let (mut stem, mut extension) = name
        .rfind('.')
        .filter(|&index| index > 0)
        .map_or((name, ""), |index| name.split_at(index));
    if extension.encode_utf16().count() + suffix.len() >= 255 {
        stem = name;
        extension = "";
    }
    let allowance = 255 - extension.encode_utf16().count() - suffix.len();
    let mut remaining = allowance;
    let truncated: String = stem
        .chars()
        .take_while(|character| {
            if character.len_utf16() > remaining {
                return false;
            }
            remaining -= character.len_utf16();
            true
        })
        .collect();
    format!("{truncated}{suffix}{extension}")
}

fn persist(mut temp: NamedTempFile, root: &Path, name: &str) -> io::Result<String> {
    for number in 1.. {
        let candidate = deduped_name(name, number);
        let path = root.join(&candidate);
        match temp.persist_noclobber(&path) {
            Ok(_) => return Ok(candidate),
            Err(failure) => {
                if failure.error.kind() != io::ErrorKind::AlreadyExists
                    && std::fs::symlink_metadata(&path).is_err()
                {
                    return Err(failure.error);
                }
                temp = failure.file;
            }
        }
    }
    unreachable!()
}

/// Bytes held by the regular files in `root` (uploads under way included), `skip` left out.
async fn held_bytes(root: &Path, skip: Option<&Path>) -> u64 {
    let Ok(mut dir) = fs::read_dir(root).await else { return 0 };
    let mut total = 0u64;
    while let Ok(Some(entry)) = dir.next_entry().await {
        if skip.is_some_and(|skip| entry.path() == skip) {
            continue;
        }
        if let Ok(metadata) = fs::symlink_metadata(entry.path()).await
            && metadata.is_file()
            && !is_reparse(&metadata)
        {
            total = total.saturating_add(metadata.len());
        }
    }
    total
}

fn full(max: u64) -> Error {
    let gib = max / (1024 * 1024 * 1024);
    error(
        StatusCode::CONFLICT,
        &format!("PhoneDrop is full ({gib} GiB): remove old files there first"),
    )
}

pub async fn upload(
    State(Root(root, total_max)): State<Root>,
    Query(Upload { name }): Query<Upload>,
    headers: HeaderMap,
    body: Body,
) -> Result<Json<Value>, Error> {
    if !valid_name(&name) {
        return Err(error(StatusCode::BAD_REQUEST, "invalid file name"));
    }
    if headers
        .get(header::CONTENT_LENGTH)
        .and_then(|value| value.to_str().ok())
        .and_then(|length| length.parse::<u64>().ok())
        .is_some_and(|length| length > MAX_FILE_SIZE)
    {
        return Err(error(StatusCode::PAYLOAD_TOO_LARGE, "file exceeds 2 GiB"));
    }
    check_root(&root).await?;
    let length = headers
        .get(header::CONTENT_LENGTH)
        .and_then(|value| value.to_str().ok())
        .and_then(|length| length.parse::<u64>().ok())
        .unwrap_or(0);
    let held = match total_max {
        Some(max) => {
            let held = held_bytes(&root, None).await;
            if held.saturating_add(length) > max {
                return Err(full(max));
            }
            held
        }
        None => 0,
    };
    let temp = Builder::new()
        .prefix(UPLOAD_PREFIX)
        .tempfile_in(&*root)
        .map_err(file_error)?;
    let mut file = fs::File::from_std(temp.reopen().map_err(file_error)?);
    let mut size = 0;
    let mut chunks = body.into_data_stream();
    while let Some(chunk) = chunks.next().await {
        let chunk = chunk.map_err(|_| error(StatusCode::BAD_REQUEST, "incomplete upload"))?;
        size += chunk.len() as u64;
        if size > MAX_FILE_SIZE {
            return Err(error(StatusCode::PAYLOAD_TOO_LARGE, "file exceeds 2 GiB"));
        }
        if let Some(max) = total_max.filter(|&max| held.saturating_add(size) > max) {
            return Err(full(max));
        }
        file.write_all(&chunk).await.map_err(file_error)?;
    }
    file.flush().await.map_err(file_error)?;
    drop(file);
    // Uploads running side by side each passed the first check: look again, without our own temp.
    if let Some(max) = total_max
        && held_bytes(&root, Some(temp.path())).await.saturating_add(size) > max
    {
        return Err(full(max));
    }
    let name = tokio::task::spawn_blocking(move || persist(temp, &root, &name))
        .await
        .map_err(|_| error(StatusCode::INTERNAL_SERVER_ERROR, "file operation failed"))?
        .map_err(file_error)?;
    Ok(Json(json!({ "name": name })))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_traversal_and_windows_special_paths() {
        for name in [
            "",
            ".",
            "..",
            "../x",
            r"..\x",
            r"C:\x",
            "part/file",
            "x:stream",
            "NUL.txt",
            "COM¹.log",
            "LPT9",
            "ok.",
            "x ",
            ".hub-upload-abc",
        ] {
            assert!(!valid_name(name), "{name}");
        }
        for name in ["photo 2.jpg", ".profile", "café.png", "ფაილი.txt"] {
            assert!(valid_name(name), "{name}");
        }
    }

    #[test]
    fn deduplicates_without_overwriting() {
        let root = tempfile::tempdir().unwrap();
        let original = root.path().join("photo.jpg");
        std::fs::write(&original, b"original").unwrap();
        let temp = NamedTempFile::new_in(root.path()).unwrap();
        std::fs::write(temp.path(), b"second").unwrap();
        assert_eq!(
            persist(temp, root.path(), "photo.jpg").unwrap(),
            "photo (2).jpg"
        );
        assert_eq!(std::fs::read(&original).unwrap(), b"original");
        assert_eq!(
            std::fs::read(root.path().join("photo (2).jpg")).unwrap(),
            b"second"
        );
        assert_eq!(deduped_name(".profile", 2), ".profile (2)");
        let long = format!("{}.bin", "🙂".repeat(125));
        assert!(valid_name(&deduped_name(&long, 2)));
    }

    async fn post(root: &Root, name: &str, bytes: &'static [u8]) -> Result<String, Error> {
        let mut headers = HeaderMap::new();
        headers.insert(header::CONTENT_LENGTH, bytes.len().into());
        upload(State(root.clone()), Query(Upload { name: name.into() }), headers, Body::from(bytes))
            .await
            .map(|Json(v)| v["name"].as_str().unwrap().to_owned())
    }

    /// The laptop's PhoneDrop has a total cap: an upload that would take every file there (sent
    /// copies, hand-placed files and uploads under way included) past it is refused with a 409
    /// whose detail the app shows; nothing already there is touched and no temp file is left.
    #[tokio::test]
    async fn upload_refused_past_the_total_cap() {
        let dir = tempfile::tempdir().unwrap();
        std::fs::write(dir.path().join("old-1a2b3c4d.jpg"), [0u8; 40]).unwrap();
        std::fs::write(dir.path().join(".hub-upload-x"), [0u8; 20]).unwrap();
        let root = Root(Arc::new(dir.path().to_owned()), Some(100));
        assert_eq!(post(&root, "a.txt", &[1u8; 30]).await.unwrap(), "a.txt");
        let (code, Json(body)) = post(&root, "b.txt", &[1u8; 20]).await.unwrap_err();
        assert_eq!(code, StatusCode::CONFLICT);
        assert!(body["error"].as_str().unwrap().contains("PhoneDrop is full"), "{body}");
        assert!(!body["error"].as_str().unwrap().contains("in use"), "{body}");
        assert!(dir.path().join("old-1a2b3c4d.jpg").exists());
        assert!(!dir.path().join("b.txt").exists());
        let names: Vec<_> = std::fs::read_dir(dir.path()).unwrap().map(|e| e.unwrap().file_name()).collect();
        assert_eq!(names.len(), 3, "{names:?}");
        // Exactly at the cap still fits; with no cap (pc) nothing is refused.
        assert_eq!(post(&root, "c.txt", &[1u8; 10]).await.unwrap(), "c.txt");
        let open = Root(Arc::new(dir.path().to_owned()), None);
        assert_eq!(post(&open, "d.txt", &[1u8; 50]).await.unwrap(), "d.txt");
    }

    /// No Content-Length (chunked): the cap is still enforced while the body streams in.
    #[tokio::test]
    async fn upload_without_length_refused_past_the_total_cap() {
        let dir = tempfile::tempdir().unwrap();
        std::fs::write(dir.path().join("x.bin"), [0u8; 90]).unwrap();
        let root = Root(Arc::new(dir.path().to_owned()), Some(100));
        let (code, _) = upload(State(root), Query(Upload { name: "y.bin".into() }), HeaderMap::new(), Body::from(&[1u8; 20][..]))
            .await
            .unwrap_err();
        assert_eq!(code, StatusCode::CONFLICT);
        assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 1);
    }
}
