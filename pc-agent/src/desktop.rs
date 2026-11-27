use std::{
    io, thread,
    time::{Duration, Instant},
};

use axum::body::Bytes;
use image::{ExtendedColorType, codecs::jpeg::JpegEncoder};
use serde::Serialize;
use tokio::sync::{mpsc, watch};
use windows::{
    Win32::{
        Foundation::{HMODULE, POINT, RECT},
        Graphics::{
            Direct3D::D3D_DRIVER_TYPE_UNKNOWN,
            Direct3D11::*,
            Dxgi::{Common::*, *},
            Gdi::{
                GetMonitorInfoW, HMONITOR, MONITOR_DEFAULTTONEAREST, MONITOR_DEFAULTTOPRIMARY,
                MONITORINFO, MonitorFromPoint,
            },
        },
        UI::{
            HiDpi::{DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2, SetProcessDpiAwarenessContext},
            Input::KeyboardAndMouse::*,
            WindowsAndMessaging::{
                CURSOR_SHOWING, CURSORINFO, GetClipCursor, GetCursorInfo, GetCursorPos,
                GetSystemMetrics,
                SM_CXSCREEN, SM_CXVIRTUALSCREEN, SM_CYSCREEN, SM_CYVIRTUALSCREEN,
                SM_XVIRTUALSCREEN, SM_YVIRTUALSCREEN,
            },
        },
    },
    core::Interface,
};

use crate::{
    pointer::{Desk, PointerTrack, desk_coords, reachable, relative_pixel},
    protocol::{Button, Modifier, RemoteInput},
    server::log,
};

#[derive(Clone, Copy, Debug, Eq, PartialEq, Serialize)]
pub struct Size {
    pub w: u32,
    pub h: u32,
}

pub fn init() {
    unsafe {
        let _ = SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    }
}

pub fn primary_size() -> Size {
    unsafe {
        Size {
            w: GetSystemMetrics(SM_CXSCREEN).max(0) as u32,
            h: GetSystemMetrics(SM_CYSCREEN).max(0) as u32,
        }
    }
}

type CaptureError = Box<dyn std::error::Error>;

struct Capture {
    duplication: IDXGIOutputDuplication,
    device: ID3D11Device,
    context: ID3D11DeviceContext,
    staging: Option<ID3D11Texture2D>,
    rotation: DXGI_MODE_ROTATION,
    source: Size,
    output: Size,
    pixel_offsets: Vec<usize>,
    desktop_rgb: Vec<u8>,
    pointer: Pointer,
}

#[derive(Default)]
struct Pointer {
    position: DXGI_OUTDUPL_POINTER_POSITION,
    shape: DXGI_OUTDUPL_POINTER_SHAPE_INFO,
    data: Vec<u8>,
}

impl Pointer {
    fn update(
        &mut self,
        duplication: &IDXGIOutputDuplication,
        frame: &DXGI_OUTDUPL_FRAME_INFO,
    ) -> windows::core::Result<bool> {
        let moved = frame.LastMouseUpdateTime != 0 && self.position != frame.PointerPosition;
        if frame.LastMouseUpdateTime != 0 {
            self.position = frame.PointerPosition;
        }
        if frame.PointerShapeBufferSize == 0 {
            return Ok(moved);
        }
        self.data.resize(frame.PointerShapeBufferSize as usize, 0);
        let mut required = 0;
        unsafe {
            duplication.GetFramePointerShape(
                frame.PointerShapeBufferSize,
                self.data.as_mut_ptr().cast(),
                &mut required,
                &mut self.shape,
            )?;
        }
        self.data.truncate(required as usize);
        Ok(true)
    }

    fn draw(&self, rgb: &mut [u8], source: Size, output: Size) {
        if !self.position.Visible.as_bool() || self.data.is_empty() {
            return;
        }
        let kind = DXGI_OUTDUPL_POINTER_SHAPE_TYPE(self.shape.Type as i32);
        let height = if kind == DXGI_OUTDUPL_POINTER_SHAPE_TYPE_MONOCHROME {
            self.shape.Height / 2
        } else {
            self.shape.Height
        };
        let origin = self.position.Position;
        let bounds = |position: i32, extent: u32, source: u32, output: u32| {
            let scale = |coordinate: i64| {
                (coordinate.max(0) as u64 * u64::from(output))
                    .div_ceil(u64::from(source))
                    .min(u64::from(output)) as u32
            };
            let position = i64::from(position);
            scale(position)..scale(position + i64::from(extent))
        };
        let columns = bounds(origin.x, self.shape.Width, source.w, output.w);
        let rows = bounds(origin.y, height, source.h, output.h);
        for y in rows {
            let py = (i64::from(y) * i64::from(source.h) / i64::from(output.h)
                - i64::from(origin.y)) as usize;
            for x in columns.clone() {
                let px = (i64::from(x) * i64::from(source.w) / i64::from(output.w)
                    - i64::from(origin.x)) as usize;
                let offset = ((y * output.w + x) * 3) as usize;
                self.blend(kind, px, py, height as usize, &mut rgb[offset..offset + 3]);
            }
        }
    }

    fn blend(
        &self,
        kind: DXGI_OUTDUPL_POINTER_SHAPE_TYPE,
        x: usize,
        y: usize,
        height: usize,
        dst: &mut [u8],
    ) {
        let pitch = self.shape.Pitch as usize;
        if kind == DXGI_OUTDUPL_POINTER_SHAPE_TYPE_MONOCHROME {
            let offset = y * pitch + x / 8;
            let bit = 0x80 >> (x % 8);
            if let (Some(and), Some(xor)) = (
                self.data.get(offset),
                self.data.get(offset + height * pitch),
            ) {
                for channel in dst {
                    *channel = (*channel & if and & bit != 0 { 255 } else { 0 })
                        ^ if xor & bit != 0 { 255 } else { 0 };
                }
            }
            return;
        }
        let offset = y * pitch + x * 4;
        let Some(bgra) = self.data.get(offset..offset + 4) else {
            return;
        };
        for (channel, value) in dst.iter_mut().zip(bgra[..3].iter().rev().copied()) {
            *channel = match kind {
                DXGI_OUTDUPL_POINTER_SHAPE_TYPE_MASKED_COLOR if bgra[3] == 0 => value,
                DXGI_OUTDUPL_POINTER_SHAPE_TYPE_MASKED_COLOR => *channel ^ value,
                DXGI_OUTDUPL_POINTER_SHAPE_TYPE_COLOR => {
                    let alpha = u16::from(bgra[3]);
                    ((u16::from(value) * alpha + u16::from(*channel) * (255 - alpha) + 127) / 255)
                        as u8
                }
                _ => *channel,
            };
        }
    }
}

fn primary_output()
-> windows::core::Result<(IDXGIAdapter1, IDXGIOutput1, DXGI_OUTPUT_DESC, u32, u32)> {
    unsafe {
        let primary: HMONITOR = MonitorFromPoint(POINT::default(), MONITOR_DEFAULTTOPRIMARY);
        let factory: IDXGIFactory1 = CreateDXGIFactory1()?;
        for adapter_index in 0.. {
            let adapter = factory.EnumAdapters1(adapter_index)?;
            for output_index in 0.. {
                let output = match adapter.EnumOutputs(output_index) {
                    Ok(output) => output,
                    Err(err) if err.code() == DXGI_ERROR_NOT_FOUND => break,
                    Err(err) => return Err(err),
                };
                let desc = output.GetDesc()?;
                if desc.AttachedToDesktop.as_bool() && desc.Monitor == primary {
                    return Ok((adapter, output.cast()?, desc, adapter_index, output_index));
                }
            }
        }
        unreachable!()
    }
}

pub fn primary_output_indices() -> windows::core::Result<(u32, u32)> {
    let (_, _, _, adapter_index, output_index) = primary_output()?;
    Ok((adapter_index, output_index))
}

impl Capture {
    fn open(max_width: u32) -> Result<Self, CaptureError> {
        unsafe {
            let (adapter, monitor, desc, _, _) = primary_output()?;
            let rect = desc.DesktopCoordinates;
            let source = Size {
                w: (rect.right - rect.left).try_into()?,
                h: (rect.bottom - rect.top).try_into()?,
            };
            if source.w == 0 || source.h == 0 {
                return Err("primary monitor is unavailable".into());
            }
            let w = max_width.min(source.w);
            let output = Size {
                w,
                h: ((u64::from(w) * u64::from(source.h) / u64::from(source.w)) as u32).max(1),
            };
            let (mut device, mut context) = (None, None);
            D3D11CreateDevice(
                &adapter,
                D3D_DRIVER_TYPE_UNKNOWN,
                HMODULE::default(),
                D3D11_CREATE_DEVICE_BGRA_SUPPORT,
                None,
                D3D11_SDK_VERSION,
                Some(&mut device),
                None,
                Some(&mut context),
            )?;
            let device = device.ok_or("D3D11 returned no device")?;
            let context = context.ok_or("D3D11 returned no context")?;
            let duplication = monitor.DuplicateOutput(&device)?;
            Ok(Self {
                duplication,
                device,
                context,
                staging: None,
                rotation: desc.Rotation,
                source,
                output,
                pixel_offsets: Vec::new(),
                desktop_rgb: Vec::new(),
                pointer: Pointer::default(),
            })
        }
    }

    fn update(&mut self, rgb: &mut Vec<u8>) -> Result<bool, CaptureError> {
        unsafe {
            let mut frame_info = DXGI_OUTDUPL_FRAME_INFO::default();
            let mut resource = None;
            match self
                .duplication
                .AcquireNextFrame(0, &mut frame_info, &mut resource)
            {
                Ok(()) => (),
                Err(err) if err.code() == DXGI_ERROR_WAIT_TIMEOUT => return Ok(false),
                Err(err) => return Err(err.into()),
            }
            let result: Result<bool, CaptureError> = (|| {
                let redraw = self.desktop_rgb.is_empty() || frame_info.LastPresentTime != 0;
                let pointer_changed = self.pointer.update(&self.duplication, &frame_info)?;
                if redraw {
                    self.copy_pixels(resource)?;
                }
                Ok(redraw || pointer_changed)
            })();
            let released = self.duplication.ReleaseFrame();
            let updated = result?;
            released?;
            if updated {
                rgb.clone_from(&self.desktop_rgb);
                self.pointer.draw(rgb, self.source, self.output);
            }
            Ok(updated)
        }
    }

    fn copy_pixels(&mut self, resource: Option<IDXGIResource>) -> Result<(), CaptureError> {
        let texture: ID3D11Texture2D = resource.ok_or("DXGI returned no frame")?.cast()?;
        unsafe {
            let mut desc = D3D11_TEXTURE2D_DESC::default();
            texture.GetDesc(&mut desc);
            let (expected_width, expected_height) = match self.rotation {
                DXGI_MODE_ROTATION_ROTATE90 | DXGI_MODE_ROTATION_ROTATE270 => {
                    (self.source.h, self.source.w)
                }
                _ => (self.source.w, self.source.h),
            };
            if (desc.Width, desc.Height) != (expected_width, expected_height) {
                return Err("desktop dimensions changed".into());
            }
            if self.staging.is_none() {
                desc.Usage = D3D11_USAGE_STAGING;
                desc.BindFlags = 0;
                desc.CPUAccessFlags = D3D11_CPU_ACCESS_READ.0 as u32;
                desc.MiscFlags = 0;
                self.device
                    .CreateTexture2D(&desc, None, Some(&mut self.staging))?;
            }
            let staging = self
                .staging
                .as_ref()
                .ok_or("D3D11 returned no staging texture")?;
            self.context.CopyResource(staging, &texture);
            let mut mapped = D3D11_MAPPED_SUBRESOURCE::default();
            self.context
                .Map(staging, 0, D3D11_MAP_READ, 0, Some(&mut mapped))?;
            let pitch = mapped.RowPitch as usize;
            if self.pixel_offsets.is_empty() {
                self.pixel_offsets = pixel_offsets(self.source, self.output, self.rotation, pitch);
            }
            let pixels =
                std::slice::from_raw_parts(mapped.pData.cast::<u8>(), pitch * desc.Height as usize);
            self.desktop_rgb.resize(self.pixel_offsets.len() * 3, 0);
            for (pixel, &offset) in self
                .desktop_rgb
                .chunks_exact_mut(3)
                .zip(&self.pixel_offsets)
            {
                pixel.copy_from_slice(&[pixels[offset + 2], pixels[offset + 1], pixels[offset]]);
            }
            self.context.Unmap(staging, 0);
        }
        Ok(())
    }
}

fn pixel_offsets(
    source: Size,
    output: Size,
    rotation: DXGI_MODE_ROTATION,
    pitch: usize,
) -> Vec<usize> {
    let mut offsets = Vec::with_capacity((output.w * output.h) as usize);
    for row in 0..output.h {
        let y = row * source.h / output.h;
        for column in 0..output.w {
            let x = column * source.w / output.w;
            let (tx, ty) = match rotation {
                DXGI_MODE_ROTATION_ROTATE90 => (y, source.w - 1 - x),
                DXGI_MODE_ROTATION_ROTATE180 => (source.w - 1 - x, source.h - 1 - y),
                DXGI_MODE_ROTATION_ROTATE270 => (source.h - 1 - y, x),
                _ => (x, y),
            };
            offsets.push(ty as usize * pitch + tx as usize * 4);
        }
    }
    offsets
}

pub fn capture_frames(
    width: u32,
    fps: u32,
    quality: u8,
    frames: mpsc::Sender<(Size, Bytes)>,
    outage: watch::Sender<Option<Instant>>,
) {
    let interval = Duration::from_secs_f64(1.0 / f64::from(fps));
    let (mut rgb, mut previous) = (Vec::new(), Vec::new());
    while !frames.is_closed() {
        let result = Capture::open(width).and_then(|mut capture| {
            let opened = Instant::now();
            let mut first = true;
            while !frames.is_closed() {
                if crate::display::is_off() {
                    return Err("display is powered off".into());
                }
                let start = Instant::now();
                if frames.capacity() > 0 && capture.update(&mut rgb)? {
                    if first || rgb != previous {
                        let mut jpeg = Vec::new();
                        JpegEncoder::new_with_quality(&mut jpeg, quality).encode(
                            &rgb,
                            capture.output.w,
                            capture.output.h,
                            ExtendedColorType::Rgb8,
                        )?;
                        if frames.try_send((capture.source, jpeg.into())).is_ok() {
                            std::mem::swap(&mut rgb, &mut previous);
                            first = false;
                            outage.send_if_modified(|outage| outage.take().is_some());
                        }
                    }
                }
                if first && opened.elapsed() >= Duration::from_secs(4) {
                    return Err("DXGI produced no initial JPEG frame".into());
                }
                let elapsed = start.elapsed();
                // Give the CPU a break even when a busy frame takes longer than one interval.
                thread::sleep(interval.saturating_sub(elapsed).max(elapsed / 3));
            }
            Ok(())
        });
        match result {
            Ok(()) => break,
            Err(err) => {
                if outage.send_if_modified(|outage| {
                    if outage.is_some() {
                        return false;
                    }
                    *outage = Some(Instant::now());
                    true
                }) {
                    log(&format!("Desktop capture unavailable: {err}"));
                }
                thread::sleep(Duration::from_millis(350));
            }
        }
    }
}

pub fn wake_cursor() {
    let _ = send(&[mouse(
        MOUSEEVENTF_MOVE | MOUSEEVENTF_MOVE_NOCOALESCE,
        0,
        0,
        0,
    )]);
}

#[derive(Default)]
pub struct InputSession {
    held: [bool; 3],
    track: PointerTrack,
}

impl InputSession {
    pub fn apply(&mut self, input: RemoteInput) -> io::Result<()> {
        match input {
            RemoteInput::Ping { .. } => Ok(()),
            RemoteInput::Abs { x, y } => {
                let size = primary_size();
                if size.w == 0
                    || size.h == 0
                    || !(0.0..=1.0).contains(&x)
                    || !(0.0..=1.0).contains(&y)
                {
                    return Err(io::ErrorKind::InvalidInput.into());
                }
                self.track.forget();
                let coord = |ratio: f64, extent: u32| {
                    let pixel = (ratio * f64::from(extent - 1)).round() as u64;
                    (pixel * 65536).div_ceil(u64::from(extent)) as i32
                };
                send(&[mouse(
                    MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_MOVE_NOCOALESCE,
                    coord(x, size.w),
                    coord(y, size.h),
                    0,
                )])
            }
            RemoteInput::Rel { dx, dy } => {
                // The phone already applies its own acceleration curve. Relative SendInput would get
                // Windows' "Enhance pointer precision" on top, which makes the trackpad feel erratic,
                // so place the visible cursor exactly. Hidden cursors (games, raw-input apps) and the
                // secure desktop keep real relative motion. PointerTrack continues from moves that
                // are still queued, so back-to-back moves never read a stale cursor and get lost.
                let now = Instant::now();
                let desk = virtual_desktop();
                // The target is clamped the way Windows will (nearest monitor, then ClipCursor)
                // before it is sent and recorded, so a move into a dead area between monitors of
                // different sizes can't leave the tracked position somewhere the cursor isn't.
                let placed = visible_cursor().and_then(|cursor| {
                    relative_pixel(self.track.base(cursor, now), dx, dy, desk).map(|target| {
                        (cursor, reachable(target, monitor_rect_near, clip_rect()))
                    })
                });
                let Some((cursor, target)) = placed else {
                    self.track.forget();
                    let flags = MOUSEEVENTF_MOVE | MOUSEEVENTF_MOVE_NOCOALESCE;
                    return send(&[mouse(flags, dx, dy, 0)]);
                };
                let (x, y) = desk_coords(target, desk);
                send(&[mouse(
                    MOUSEEVENTF_MOVE
                        | MOUSEEVENTF_MOVE_NOCOALESCE
                        | MOUSEEVENTF_ABSOLUTE
                        | MOUSEEVENTF_VIRTUALDESK,
                    x,
                    y,
                    0,
                )])?;
                self.track.placed(cursor, target, now);
                Ok(())
            }
            RemoteInput::Down { b } | RemoteInput::Up { b } => {
                let (down, up) = button_flags(b);
                let pressed = matches!(input, RemoteInput::Down { .. });
                send(&[mouse(if pressed { down } else { up }, 0, 0, 0)])?;
                self.held[b as usize] = pressed;
                Ok(())
            }
            RemoteInput::Click { b } | RemoteInput::Dbl { b } => {
                let (down, up) = button_flags(b);
                let pair = [mouse(down, 0, 0, 0), mouse(up, 0, 0, 0)];
                if matches!(input, RemoteInput::Dbl { .. }) {
                    send(&[pair[0], pair[1], pair[0], pair[1]])
                } else {
                    send(&pair)
                }
            }
            RemoteInput::Scroll { dy, dx, wy, wx } => {
                let (vertical, horizontal) = wheel_units(dy, dx, wy, wx);
                let events: Vec<_> = [(MOUSEEVENTF_WHEEL, vertical), (MOUSEEVENTF_HWHEEL, horizontal)]
                    .into_iter()
                    .filter(|(_, delta)| *delta != 0)
                    .map(|(flags, delta)| mouse(flags, 0, 0, delta as u32))
                    .collect();
                send(&events)
            }
            RemoteInput::Key { k, mods } => send_key(&k, mods),
            RemoteInput::Text { s } => {
                let events: Vec<_> = s
                    .encode_utf16()
                    .flat_map(|unit| {
                        [
                            keyboard(VIRTUAL_KEY(0), unit, KEYEVENTF_UNICODE),
                            keyboard(VIRTUAL_KEY(0), unit, KEYEVENTF_UNICODE | KEYEVENTF_KEYUP),
                        ]
                    })
                    .collect();
                send(&events)
            }
        }
    }
}

impl Drop for InputSession {
    fn drop(&mut self) {
        for button in [Button::Left, Button::Right, Button::Middle] {
            if self.held[button as usize] {
                let (_, up) = button_flags(button);
                let _ = send(&[mouse(up, 0, 0, 0)]);
            }
        }
    }
}

/// Wheel deltas in Windows units (120 = one notch). New clients send fine units (`wy`/`wx`) for smooth
/// scrolling and whole notches (`dy`/`dx`) for older agents; when fine units are present they win.
fn wheel_units(dy: i32, dx: i32, wy: Option<i32>, wx: Option<i32>) -> (i32, i32) {
    const LIMIT: i32 = 120 * 100;
    if wy.is_some() || wx.is_some() {
        (
            wy.unwrap_or(0).clamp(-LIMIT, LIMIT),
            wx.unwrap_or(0).clamp(-LIMIT, LIMIT),
        )
    } else {
        (
            dy.saturating_mul(120).clamp(-LIMIT, LIMIT),
            dx.saturating_mul(120).clamp(-LIMIT, LIMIT),
        )
    }
}

fn virtual_desktop() -> Desk {
    unsafe {
        Desk {
            x: GetSystemMetrics(SM_XVIRTUALSCREEN),
            y: GetSystemMetrics(SM_YVIRTUALSCREEN),
            w: GetSystemMetrics(SM_CXVIRTUALSCREEN),
            h: GetSystemMetrics(SM_CYVIRTUALSCREEN),
        }
    }
}

fn rect_desk(r: RECT) -> Desk {
    Desk {
        x: r.left,
        y: r.top,
        w: r.right.saturating_sub(r.left),
        h: r.bottom.saturating_sub(r.top),
    }
}

/// rcMonitor of the monitor Windows would put a cursor at `p` on (MONITOR_DEFAULTTONEAREST).
fn monitor_rect_near(p: (i32, i32)) -> Option<Desk> {
    unsafe {
        let monitor = MonitorFromPoint(POINT { x: p.0, y: p.1 }, MONITOR_DEFAULTTONEAREST);
        if monitor.is_invalid() {
            return None;
        }
        let mut info = MONITORINFO {
            cbSize: size_of::<MONITORINFO>() as u32,
            ..Default::default()
        };
        GetMonitorInfoW(monitor, &mut info)
            .as_bool()
            .then(|| rect_desk(info.rcMonitor))
    }
}

/// The ClipCursor rectangle (the whole virtual desktop when nothing clips the cursor).
fn clip_rect() -> Option<Desk> {
    let mut r = RECT::default();
    unsafe { GetClipCursor(&mut r) }.ok()?;
    Some(rect_desk(r)).filter(|d| d.w > 0 && d.h > 0)
}

fn visible_cursor() -> Option<(i32, i32)> {
    unsafe {
        let mut info = CURSORINFO {
            cbSize: size_of::<CURSORINFO>() as u32,
            ..Default::default()
        };
        GetCursorInfo(&mut info).ok()?;
        if info.flags.0 & CURSOR_SHOWING.0 == 0 {
            return None;
        }
        let mut point = POINT::default();
        GetCursorPos(&mut point).ok()?;
        Some((point.x, point.y))
    }
}

fn send(events: &[INPUT]) -> io::Result<()> {
    if events.is_empty()
        || unsafe { SendInput(events, size_of::<INPUT>() as i32) } == events.len() as u32
    {
        return Ok(());
    }
    Err(io::Error::other("SendInput did not accept every event"))
}

fn button_flags(button: Button) -> (MOUSE_EVENT_FLAGS, MOUSE_EVENT_FLAGS) {
    match button {
        Button::Left => (MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP),
        Button::Right => (MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP),
        Button::Middle => (MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP),
    }
}

fn mouse(flags: MOUSE_EVENT_FLAGS, dx: i32, dy: i32, mouse_data: u32) -> INPUT {
    INPUT {
        r#type: INPUT_MOUSE,
        Anonymous: INPUT_0 {
            mi: MOUSEINPUT {
                dx,
                dy,
                mouseData: mouse_data,
                dwFlags: flags,
                ..Default::default()
            },
        },
    }
}

fn keyboard(key: VIRTUAL_KEY, scan: u16, flags: KEYBD_EVENT_FLAGS) -> INPUT {
    INPUT {
        r#type: INPUT_KEYBOARD,
        Anonymous: INPUT_0 {
            ki: KEYBDINPUT {
                wVk: key,
                wScan: scan,
                dwFlags: flags,
                ..Default::default()
            },
        },
    }
}

fn virtual_key(name: &str) -> Option<VIRTUAL_KEY> {
    Some(match name {
        "Enter" => VK_RETURN,
        "Esc" => VK_ESCAPE,
        "Tab" => VK_TAB,
        "Back" => VK_BACK,
        "Del" => VK_DELETE,
        "Up" => VK_UP,
        "Down" => VK_DOWN,
        "Left" => VK_LEFT,
        "Right" => VK_RIGHT,
        "Home" => VK_HOME,
        "End" => VK_END,
        "PgUp" => VK_PRIOR,
        "PgDn" => VK_NEXT,
        "Win" => VK_LWIN,
        "Space" => VK_SPACE,
        "Ins" => VK_INSERT,
        "PrtSc" => VK_SNAPSHOT,
        "Menu" => VK_APPS,
        _ => match name.as_bytes() {
            [key @ (b'a'..=b'z' | b'0'..=b'9')] => VIRTUAL_KEY(u16::from(key.to_ascii_uppercase())),
            _ => VIRTUAL_KEY(
                VK_F1.0
                    + name
                        .strip_prefix('F')?
                        .parse::<u16>()
                        .ok()?
                        .checked_sub(1)
                        .filter(|offset| *offset < 24)?,
            ),
        },
    })
}

fn key_flags(key: VIRTUAL_KEY) -> KEYBD_EVENT_FLAGS {
    if matches!(
        key,
        VK_DELETE
            | VK_UP
            | VK_DOWN
            | VK_LEFT
            | VK_RIGHT
            | VK_HOME
            | VK_END
            | VK_PRIOR
            | VK_NEXT
            | VK_LWIN
            | VK_INSERT
            | VK_SNAPSHOT
            | VK_APPS
    ) {
        KEYEVENTF_EXTENDEDKEY
    } else {
        KEYBD_EVENT_FLAGS(0)
    }
}

fn send_key(name: &str, mods: Vec<Modifier>) -> io::Result<()> {
    let key = virtual_key(name).ok_or(io::ErrorKind::InvalidInput)?;
    let mut pressed = Vec::with_capacity(4);
    for modifier in mods {
        let modifier = match modifier {
            Modifier::Ctrl => VK_CONTROL,
            Modifier::Alt => VK_MENU,
            Modifier::Shift => VK_SHIFT,
            Modifier::Win => VK_LWIN,
        };
        if modifier != key
            && !pressed.contains(&modifier)
            && unsafe { GetAsyncKeyState(i32::from(modifier.0)) } >= 0
        {
            pressed.push(modifier);
        }
    }
    let release = |key| keyboard(key, 0, key_flags(key) | KEYEVENTF_KEYUP);
    let mut events: Vec<_> = pressed
        .iter()
        .map(|&modifier| keyboard(modifier, 0, key_flags(modifier)))
        .collect();
    events.push(keyboard(key, 0, key_flags(key)));
    events.push(release(key));
    events.extend(pressed.into_iter().rev().map(release));
    send(&events)
}

#[cfg(test)]
mod tests {
    use super::*;
    use windows::Win32::Foundation::BOOL;

    #[test]
    fn wheel_prefers_fine_units_and_caps_them() {
        assert_eq!(wheel_units(1, -2, None, None), (120, -240));
        assert_eq!(wheel_units(1, 0, Some(37), None), (37, 0));
        assert_eq!(wheel_units(0, 0, None, Some(-9)), (0, -9));
        assert_eq!(wheel_units(i32::MAX, 0, None, None), (12_000, 0));
        assert_eq!(wheel_units(0, 0, Some(i32::MIN), None), (-12_000, 0));
    }

    #[test]
    #[ignore = "injects a zero-pixel move into the real desktop; run by hand on pc"]
    fn zero_relative_move_keeps_the_cursor_in_place() {
        let before = visible_cursor();
        let result = InputSession::default().apply(RemoteInput::Rel { dx: 0, dy: 0 });
        println!("cursor before={before:?} send={result:?} desk={:?}", virtual_desktop());
        assert_eq!(visible_cursor(), before);
    }

    #[test]
    fn names_cover_special_keys() {
        assert_eq!(virtual_key("Space"), Some(VK_SPACE));
        assert_eq!(virtual_key("F24"), Some(VK_F24));
        assert_eq!(virtual_key("F25"), None);
        assert_eq!(virtual_key("q"), Some(VIRTUAL_KEY(u16::from(b'Q'))));
        assert_eq!(virtual_key("Q"), None);
    }

    #[test]
    fn composites_separate_pointer_with_desktop_scaling_and_clipping() {
        let source = Size { w: 4, h: 2 };
        let output = Size { w: 2, h: 1 };
        let mut pointer = Pointer {
            position: DXGI_OUTDUPL_POINTER_POSITION {
                Position: POINT { x: -1, y: 0 },
                Visible: BOOL(1),
            },
            shape: DXGI_OUTDUPL_POINTER_SHAPE_INFO {
                Type: DXGI_OUTDUPL_POINTER_SHAPE_TYPE_COLOR.0 as u32,
                Width: 2,
                Height: 1,
                Pitch: 8,
                ..Default::default()
            },
            data: vec![0, 0, 0, 255, 30, 20, 10, 255],
        };
        let mut pixels = [100; 6];
        pointer.draw(&mut pixels, source, output);
        assert_eq!(pixels, [10, 20, 30, 100, 100, 100]);

        pointer.position.Position.x = 2;
        pointer.shape.Type = DXGI_OUTDUPL_POINTER_SHAPE_TYPE_MONOCHROME.0 as u32;
        pointer.shape.Height = 2;
        pointer.shape.Pitch = 1;
        pointer.data = vec![0x80, 0x80];
        pointer.draw(&mut pixels, source, output);
        assert_eq!(pixels, [10, 20, 30, 155, 155, 155]);
    }
}
