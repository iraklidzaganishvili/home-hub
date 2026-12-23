//! The FFmpeg child of a stream: raw pictures in on stdin, H.264 access units or JPEGs out.
//!
//! In: Matroska, because it carries our own timestamps. A picture that must become an IDR gets an
//! odd one (`-force_key_frames`), so a keyframe costs one frame, not an encoder restart.
//! Out: FLV, because it says how long each picture is. A bare H.264 stream shows where a picture
//! ends only when the next one starts, and on a still desktop that is a second later.

use std::{
    fs::File,
    path::{Path, PathBuf},
    process::Stdio,
};

use super::screen_capture::send_picture;

#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Codec {
    H264 { mbps: u32 },
    /// `quality` 10..90, as in the app's request.
    Jpeg { quality: u32 },
}

/// FFmpeg on `PATH`, else in `/usr/bin`; None = not installed.
pub fn ffmpeg() -> Option<PathBuf> {
    let path = std::env::var_os("PATH").unwrap_or_default();
    std::env::split_paths(&path).chain([PathBuf::from("/usr/bin")]).map(|d| d.join("ffmpeg")).find(|p| p.is_file())
}

/// `size` = the picture sent to the phone, None = as captured.
pub fn args(codec: Codec, fps: u32, size: Option<(u32, u32)>) -> Vec<String> {
    let mut args: Vec<String> = [
        "-hide_banner", "-loglevel", "error", "-nostdin",
        // The first picture says it all: no probing. Not `nobuffer`, it loses that picture.
        "-probesize", "32", "-analyzeduration", "0", "-f", "matroska", "-i", "pipe:0", "-an",
        "-fps_mode", "passthrough", "-enc_time_base", "1:1000",
    ]
    .map(String::from)
    .into();
    let mut add = |list: &[&str]| args.extend(list.iter().map(|s| s.to_string()));
    if let Some((width, height)) = size {
        add(&["-filter_threads", "2", "-vf", &format!("scale={width}:{height}:flags=fast_bilinear")]);
    }
    match codec {
        Codec::H264 { mbps } => {
            let (rate, vbv) = (format!("{mbps}M"), (mbps * 1_000_000 / fps).to_string());
            // Windows' settings (video.rs `encoder_args`) but for two. An IDR every 10 s instead of
            // every second: here the phone gets one when it asks, and each costs a coarser picture.
            // VBR with a QP floor instead of CBR: moving pictures come out the same size, but one
            // that is already sharp (~48 dB) costs a few hundred bytes, not the whole bitrate.
            add(&["-c:v", "h264_nvenc", "-preset", "p1", "-tune", "ull", "-profile:v", "high"]);
            add(&["-zerolatency", "1", "-delay", "0", "-bf", "0", "-g", &(fps * 10).to_string()]);
            add(&["-forced-idr", "1", "-force_key_frames", "expr:mod(round(t*1000),2)"]);
            add(&["-rc", "vbr", "-qmin", "21", "-b:v", &rate, "-maxrate", &rate, "-bufsize", &vbv, "-aud", "1"]);
            add(&["-flush_packets", "1", "-flvflags", "no_duration_filesize", "-f", "flv", "pipe:1"]);
        }
        Codec::Jpeg { quality } => {
            let scale = ((100 - quality.min(90)) / 5).clamp(2, 20).to_string();
            add(&["-c:v", "mjpeg", "-pix_fmt", "yuvj420p", "-threads", "1", "-q:v", &scale]);
            add(&["-flush_packets", "1", "-f", "mpjpeg", "pipe:1"]);
        }
    }
    args
}

pub fn spawn(ffmpeg: &Path, args: &[String]) -> std::io::Result<tokio::process::Child> {
    let mut command = tokio::process::Command::new(ffmpeg);
    command.args(args).stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::piped()).kill_on_drop(true);
    command.spawn()
}

/// Our end of the encoder's stdin, with a pipe big enough that a picture takes few wake-ups.
pub fn stdin_file(stdin: tokio::process::ChildStdin) -> std::io::Result<File> {
    use std::os::fd::AsRawFd;
    let fd = stdin.into_owned_fd()?;
    unsafe {
        let flags = libc::fcntl(fd.as_raw_fd(), libc::F_GETFL);
        libc::fcntl(fd.as_raw_fd(), libc::F_SETFL, flags & !libc::O_NONBLOCK);
        libc::fcntl(fd.as_raw_fd(), libc::F_SETPIPE_SZ, 1 << 20);
    }
    Ok(File::from(fd))
}

/// Raw pictures as a live Matroska stream, one cluster each.
pub struct Muxer {
    out: File,
    header: Option<Vec<u8>>,
    frame: u64,
    fps: u64,
}

fn element(id: &[u8], content: &[u8]) -> Vec<u8> {
    [id, &size(content.len()), content].concat()
}

/// An 8-byte EBML length.
fn size(len: usize) -> [u8; 8] {
    (len as u64 | 1 << 56).to_be_bytes()
}

fn number(id: &[u8], value: u64) -> Vec<u8> {
    element(id, &value.to_be_bytes())
}

impl Muxer {
    pub fn new(out: File, width: u32, height: u32, fourcc: &[u8; 4], fps: u32) -> Self {
        let ebml = [
            number(&[0x42, 0x86], 1),
            number(&[0x42, 0xF7], 1),
            number(&[0x42, 0xF2], 4),
            number(&[0x42, 0xF3], 8),
            element(&[0x42, 0x82], b"matroska"),
            number(&[0x42, 0x87], 4),
            number(&[0x42, 0x85], 2),
        ]
        .concat();
        let video = [
            number(&[0xB0], width.into()),
            number(&[0xBA], height.into()),
            element(&[0x2E, 0xB5, 0x24], fourcc),
        ]
        .concat();
        let track = [
            number(&[0xD7], 1),
            number(&[0x73, 0xC5], 1),
            number(&[0x83], 1),
            // The nominal frame rate, which the encoder's rate control divides the bitrate by.
            number(&[0x23, 0xE3, 0x83], 1_000_000_000 / u64::from(fps)),
            element(&[0x86], b"V_UNCOMPRESSED"),
            element(&[0xE0], &video),
        ]
        .concat();
        let header = [
            element(&[0x1A, 0x45, 0xDF, 0xA3], &ebml),
            // The segment: of unknown length.
            vec![0x18, 0x53, 0x80, 0x67, 0x01, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF],
            // Timestamps in milliseconds.
            element(&[0x15, 0x49, 0xA9, 0x66], &number(&[0x2A, 0xD7, 0xB1], 1_000_000)),
            element(&[0x16, 0x54, 0xAE, 0x6B], &element(&[0xAE], &track)),
        ]
        .concat();
        Self { out, header: Some(header), frame: 0, fps: fps.into() }
    }

    /// Blocks until the encoder has all but the last megabyte (the pipe). `pixels` must stay as
    /// they are until the next picture is written.
    pub fn write(&mut self, pixels: &[u8], keyframe: bool) -> std::io::Result<()> {
        // Nominal times, not real ones: gaps would only confuse the rate control. Even = ordinary.
        // The first is always an IDR and must be at 0: FFmpeg counts the others from it.
        let time = (self.frame * 1000 / self.fps) & !1 | u64::from(keyframe && self.frame > 0);
        self.frame += 1;
        let block = [0x81, 0, 0, 0x80];
        let mut head = self.header.take().unwrap_or_default();
        let inner = [number(&[0xE7], time), [&[0xA3][..], &size(block.len() + pixels.len()), &block].concat()].concat();
        head.extend([0x1F, 0x43, 0xB6, 0x75]);
        head.extend(size(inner.len() + pixels.len()));
        head.extend(inner);
        send_picture(&mut self.out, &head, pixels)
    }
}

/// Splits FFmpeg's stdout into pictures.
pub struct Demuxer {
    pub data: Vec<u8>,
    codec: Codec,
    /// SPS and PPS as Annex B, from FLV's sequence header.
    headers: Vec<u8>,
    started: bool,
}

impl Demuxer {
    pub fn new(codec: Codec) -> Self {
        Self { data: Vec::new(), codec, headers: Vec::new(), started: false }
    }

    /// The next whole picture: an Annex B access unit (AUD first, SPS/PPS in each IDR, as Windows
    /// sends them) or a JPEG. Err = not what FFmpeg writes.
    pub fn next_unit(&mut self) -> Result<Option<Vec<u8>>, &'static str> {
        match self.codec {
            Codec::H264 { .. } => self.next_flv(),
            Codec::Jpeg { .. } => self.next_jpeg(),
        }
    }

    fn next_flv(&mut self) -> Result<Option<Vec<u8>>, &'static str> {
        if !self.started {
            if self.data.len() < 13 {
                return Ok(None);
            }
            if !self.data.starts_with(b"FLV") {
                return Err("not FLV");
            }
            // The 9-byte header and the first "previous tag size".
            self.data.drain(..13);
            self.started = true;
        }
        loop {
            if self.data.len() < 11 {
                return Ok(None);
            }
            let length = u32::from_be_bytes([0, self.data[1], self.data[2], self.data[3]]) as usize;
            let whole = 11 + length + 4;
            if self.data.len() < whole {
                return Ok(None);
            }
            let tag: Vec<u8> = self.data.drain(..whole).collect();
            let body = &tag[11..11 + length];
            // Video, AVC: frame type and codec, packet type, 3 bytes of composition time.
            if tag[0] != 9 || body.len() < 5 || body[0] & 15 != 7 {
                continue;
            }
            match body[1] {
                0 => self.headers = parameter_sets(&body[5..]).ok_or("bad H.264 headers")?,
                1 => return self.access_unit(&body[5..]).map(Some).ok_or("bad H.264 picture"),
                _ => {}
            }
        }
    }

    fn access_unit(&self, mut data: &[u8]) -> Option<Vec<u8>> {
        let size = data.len();
        let mut nals = Vec::new();
        while !data.is_empty() {
            let length = u32::from_be_bytes(data.get(..4)?.try_into().ok()?) as usize;
            nals.push((data.get(4)? & 31, data.get(4..4 + length)?));
            data = &data[4 + length..];
        }
        let has = |kind: u8| nals.iter().any(|(k, _)| *k == kind);
        // Right behind the delimiter: the SEI of an IDR already refers to them.
        let mut headers = has(5) && !has(7);
        let mut unit = Vec::with_capacity(size + self.headers.len());
        for (kind, nal) in nals {
            if kind != 9 && std::mem::take(&mut headers) {
                unit.extend(&self.headers);
            }
            unit.extend([0, 0, 0, 1]);
            unit.extend(nal);
        }
        Some(unit)
    }

    fn next_jpeg(&mut self) -> Result<Option<Vec<u8>>, &'static str> {
        let Some(end) = self.data.windows(4).position(|w| w == b"\r\n\r\n") else {
            return if self.data.len() > 4096 { Err("not multipart JPEG") } else { Ok(None) };
        };
        let head = String::from_utf8_lossy(&self.data[..end]).to_ascii_lowercase();
        let length = head.lines().find_map(|l| l.strip_prefix("content-length:")?.trim().parse::<usize>().ok());
        let (start, length) = (end + 4, length.ok_or("JPEG without a length")?);
        if self.data.len() < start + length {
            return Ok(None);
        }
        let jpeg = self.data[start..start + length].to_vec();
        self.data.drain(..start + length);
        Ok(Some(jpeg))
    }
}

/// SPS and PPS of an AVCDecoderConfigurationRecord as Annex B.
fn parameter_sets(record: &[u8]) -> Option<Vec<u8>> {
    let mut out = Vec::new();
    let mut at = 5;
    for mask in [31, 255] {
        let count = record.get(at)? & mask;
        at += 1;
        for _ in 0..count {
            let length = u16::from_be_bytes([*record.get(at)?, *record.get(at + 1)?]) as usize;
            out.extend([0, 0, 0, 1]);
            out.extend(record.get(at + 2..at + 2 + length)?);
            at += 2 + length;
        }
    }
    Some(out)
}
