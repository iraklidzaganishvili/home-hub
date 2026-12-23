//! The mouse pointer over one monitor: where it is and which shape it has, from a cursor session of
//! `ext-image-copy-capture-v1`. The app draws it over the video, so it moves with network delay only.
//!
//! No picture of it: Hyprland 0.57.2 copies an empty one, or a black square
//! (`CCursorshareSession::render` wants a cursor that is a buffer and a surface at once, and none
//! is). It does tell the hotspot, and in a cursor theme that says which shape it is.

use std::sync::{Arc, atomic::{AtomicBool, Ordering}};

use wayland_client::{
    Connection, Dispatch, QueueHandle, WEnum, delegate_noop,
    globals::{GlobalListContents, registry_queue_init},
    protocol::{
        wl_output::{self, WlOutput},
        wl_pointer::WlPointer,
        wl_registry::WlRegistry,
        wl_seat::{self, WlSeat},
    },
};
use wayland_protocols::ext::{
    image_capture_source::v1::client::{
        ext_image_capture_source_v1::ExtImageCaptureSourceV1,
        ext_output_image_capture_source_manager_v1::ExtOutputImageCaptureSourceManagerV1,
    },
    image_copy_capture::v1::client::{
        ext_image_copy_capture_cursor_session_v1::{self, ExtImageCopyCaptureCursorSessionV1},
        ext_image_copy_capture_manager_v1::ExtImageCopyCaptureManagerV1,
    },
};

use super::screen_capture::{Wake, bind_outputs, connect, wait};
use crate::video::{BASE_CURSOR_SIZE, Cursor, Shape};

/// The shape with this hotspot in Adwaita at 24 px, the theme of the user's desktop and of most apps
/// that bring their own cursor. (0, 0) = no cursor: an app hid it. Several share (11, 11) (wait,
/// crosshair, diagonal resize), and another theme has other hotspots: those show the arrow.
fn shape(hotspot: (i32, i32)) -> Option<Shape> {
    Some(match hotspot {
        (0, 0) => return None,
        (11, 12) | (12, 11) => Shape::IBeam,
        (7, 5) | (11, 2) | (9, 5) => Shape::Hand,
        (12, 12) | (19, 13) | (6, 13) => Shape::SizeWE,
        (12, 13) | (13, 6) | (13, 18) => Shape::SizeNS,
        (10, 10) | (15, 15) => Shape::SizeNWSE,
        (15, 10) | (10, 15) => Shape::SizeNESW,
        (12, 21) => Shape::Help,
        _ => Shape::Arrow,
    })
}

/// Follows the pointer over a monitor on its own thread until dropped.
pub struct Watcher {
    pub cursor: tokio::sync::watch::Receiver<Cursor>,
    stop: Arc<(AtomicBool, Wake)>,
}

impl Watcher {
    pub fn start(env: Vec<(String, String)>, output: String) -> std::io::Result<Self> {
        let (tx, cursor) = tokio::sync::watch::channel(Cursor::Hidden);
        let stop = Arc::new((AtomicBool::new(false), Wake::new()?));
        let ours = stop.clone();
        std::thread::Builder::new().name("screen-cursor".into()).spawn(move || {
            if let Err(e) = follow(&env, &output, &tx, &ours) {
                crate::laptop::log(&format!("Cursor: {e}"));
            }
        })?;
        Ok(Self { cursor, stop })
    }
}

impl Drop for Watcher {
    fn drop(&mut self) {
        self.stop.0.store(true, Ordering::Release);
        self.stop.1.wake();
    }
}

#[derive(Default)]
struct State {
    outputs: Vec<(u32, String)>,
    pointer: bool,
    over: bool,
    position: (i32, i32),
    hotspot: (i32, i32),
}

fn follow(env: &[(String, String)], output: &str, tx: &tokio::sync::watch::Sender<Cursor>, stop: &(AtomicBool, Wake)) -> Result<(), String> {
    let text = |e: &dyn std::fmt::Display| e.to_string();
    let connection = connect(env)?;
    let (globals, mut queue) = registry_queue_init::<State>(&connection).map_err(|e| text(&e))?;
    let qh = queue.handle();
    let seat: WlSeat = globals.bind(&qh, 1..=5, ()).map_err(|e| text(&e))?;
    let sources: ExtOutputImageCaptureSourceManagerV1 = globals.bind(&qh, 1..=1, ()).map_err(|e| text(&e))?;
    let manager: ExtImageCopyCaptureManagerV1 = globals.bind(&qh, 1..=1, ()).map_err(|e| text(&e))?;
    let outputs = bind_outputs(&globals, &qh);
    let mut state = State::default();
    queue.roundtrip(&mut state).map_err(|e| text(&e))?;
    let id = state.outputs.iter().find(|(_, name)| name == output).map(|(id, _)| *id);
    let output = &outputs.iter().find(|(o, _)| Some(*o) == id).ok_or("the monitor is gone")?.1;
    // A seat without a mouse has no pointer to follow (nor to show) until one is plugged in.
    while !state.pointer {
        if stop.0.load(Ordering::Acquire) {
            return Ok(());
        }
        wait(&mut queue, &mut state, &stop.1, None)?;
    }
    let pointer = seat.get_pointer(&qh, ());
    let source = sources.create_source(output, &qh, ());
    let _session = manager.create_pointer_cursor_session(&source, &pointer, &qh, ());
    while !stop.0.load(Ordering::Acquire) {
        let (x, y) = state.position;
        let cursor = match shape(state.hotspot).filter(|_| state.over) {
            Some(shape) => Cursor::At { x, y, shape, size: BASE_CURSOR_SIZE, handle: 0 },
            None => Cursor::Hidden,
        };
        tx.send_if_modified(|old| std::mem::replace(old, cursor) != cursor);
        wait(&mut queue, &mut state, &stop.1, None)?;
    }
    Ok(())
}

impl Dispatch<WlRegistry, GlobalListContents> for State {
    fn event(_: &mut Self, _: &WlRegistry, _: <WlRegistry as wayland_client::Proxy>::Event, _: &GlobalListContents, _: &Connection, _: &QueueHandle<Self>) {}
}

impl Dispatch<WlOutput, u32> for State {
    fn event(state: &mut Self, _: &WlOutput, event: wl_output::Event, id: &u32, _: &Connection, _: &QueueHandle<Self>) {
        if let wl_output::Event::Name { name } = event {
            state.outputs.push((*id, name));
        }
    }
}

impl Dispatch<WlSeat, ()> for State {
    fn event(state: &mut Self, _: &WlSeat, event: wl_seat::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        if let wl_seat::Event::Capabilities { capabilities: WEnum::Value(has) } = event {
            state.pointer = has.contains(wl_seat::Capability::Pointer);
        }
    }
}

impl Dispatch<ExtImageCopyCaptureCursorSessionV1, ()> for State {
    fn event(state: &mut Self, _: &ExtImageCopyCaptureCursorSessionV1, event: ext_image_copy_capture_cursor_session_v1::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        use ext_image_copy_capture_cursor_session_v1::Event;
        match event {
            Event::Enter => state.over = true,
            Event::Leave => state.over = false,
            Event::Position { x, y } => state.position = (x, y),
            Event::Hotspot { x, y } => state.hotspot = (x, y),
            _ => {}
        }
    }
}

delegate_noop!(State: ignore WlPointer);
delegate_noop!(State: ExtImageCaptureSourceV1);
delegate_noop!(State: ExtOutputImageCaptureSourceManagerV1);
delegate_noop!(State: ExtImageCopyCaptureManagerV1);
