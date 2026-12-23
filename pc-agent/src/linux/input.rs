//! `GET /api/control/input`: the phone's mouse and keyboard on the Hyprland desktop. Same messages
//! and replies as the Windows agent (server.rs `input`, desktop.rs `InputSession`).
//!
//! Each socket has one thread with its own Wayland connection, a virtual pointer and a virtual
//! keyboard. The keyboard is a US one with real key codes, so Hyprland binds and shortcuts work in
//! every app; everything US lacks sits on AltGr of the same keys (Georgian always, other characters
//! loaded when a text needs them). The codes stay those of printable keys because Chromium looks a
//! key's text up by its position. Emoji go in as input method text where the app takes it. the user's own keyboard is a different device and keeps its layout.

use std::{
    fs::File,
    io::Write,
    os::{
        fd::{AsFd, FromRawFd},
        unix::net::UnixStream,
    },
    sync::{Arc, LazyLock},
    thread::JoinHandle,
    time::{Duration, Instant},
};

use axum::{
    Router,
    extract::{
        WebSocketUpgrade,
        ws::{Message, WebSocket},
    },
    http::StatusCode,
    response::Response,
    routing::get,
};
use futures_util::SinkExt;
use serde_json::json;
use tokio::{
    sync::{Semaphore, mpsc, watch},
    time::timeout,
};
use wayland_client::{
    Connection, Dispatch, EventQueue, QueueHandle,
    backend::WaylandError,
    delegate_noop,
    globals::{GlobalListContents, registry_queue_init},
    protocol::{wl_pointer, wl_registry, wl_seat::WlSeat},
};
use wayland_protocols_misc::zwp_input_method_v2::client::{
    zwp_input_method_manager_v2::ZwpInputMethodManagerV2,
    zwp_input_method_v2::{self, ZwpInputMethodV2},
};
use wayland_protocols_misc::zwp_virtual_keyboard_v1::client::{
    zwp_virtual_keyboard_manager_v1::ZwpVirtualKeyboardManagerV1, zwp_virtual_keyboard_v1::ZwpVirtualKeyboardV1,
};
use wayland_protocols_wlr::virtual_pointer::v1::client::{
    zwlr_virtual_pointer_manager_v1::ZwlrVirtualPointerManagerV1, zwlr_virtual_pointer_v1::ZwlrVirtualPointerV1,
};

use super::target::{self, Area, Target, View};
use crate::{
    files,
    laptop::log,
    protocol::{Button, Modifier, RemoteInput},
};

// ------------------------------------------------------------------ keys

const SHIFT: u32 = 1;
const CTRL: u32 = 1 << 2;
const ALT: u32 = 1 << 3;
const WIN: u32 = 1 << 6;
/// AltGr (Mod5): the levels with the characters a US keyboard lacks.
const ALTGR: u32 = 1 << 7;
/// Modifier bit and its key, in the order they go down.
const MODS: [(u32, u32); 5] = [(CTRL, 29), (ALT, 56), (SHIFT, 42), (WIN, 125), (ALTGR, 100)];

/// The printable keys of a US keyboard: xkb name, key code of the first, characters, with Shift.
const ROWS: [(&str, u32, &str, &str); 6] = [
    ("TLDE", 41, "`", "~"),
    ("AE", 2, "1234567890-=", "!@#$%^&*()_+"),
    ("AD", 16, "qwertyuiop[]", "QWERTYUIOP{}"),
    ("AC", 30, "asdfghjkl;'", "ASDFGHJKL:\""),
    ("BKSL", 43, "\\", "|"),
    ("AB", 44, "zxcvbnm,./", "ZXCVBNM<>?"),
];

struct Printable {
    name: String,
    code: u32,
    plain: char,
    shifted: char,
}

static PRINTABLE: LazyLock<Vec<Printable>> = LazyLock::new(|| {
    ROWS.iter()
        .flat_map(|&(name, first, plain, shifted)| {
            let single = plain.len() == 1;
            plain.chars().zip(shifted.chars()).enumerate().map(move |(i, (plain, shifted))| Printable {
                name: if single { name.to_owned() } else { format!("{name}{:02}", i + 1) },
                code: first + i as u32,
                plain,
                shifted,
            })
        })
        .collect()
});

/// Key code of a key name the app sends (the Windows agent's `virtual_key`). "Win" is a modifier: see [`Desk::key`].
fn key_code(name: &str) -> Option<u32> {
    Some(match name {
        "Enter" => 28,
        "Esc" => 1,
        "Tab" => 15,
        "Back" => 14,
        "Del" => 111,
        "Up" => 103,
        "Down" => 108,
        "Left" => 105,
        "Right" => 106,
        "Home" => 102,
        "End" => 107,
        "PgUp" => 104,
        "PgDn" => 109,
        "Space" => 57,
        "Ins" => 110,
        "PrtSc" => 99,
        "Menu" => 127,
        _ => match name.as_bytes() {
            [key @ (b'a'..=b'z' | b'0'..=b'9')] => PRINTABLE.iter().find(|p| p.plain == char::from(*key))?.code,
            _ => match name.strip_prefix('F')?.parse::<u32>().ok()? {
                n @ 1..=10 => 58 + n,
                n @ 11..=12 => 76 + n,
                n @ 13..=24 => 170 + n,
                _ => return None,
            },
        },
    })
}

// ------------------------------------------------------------------ text

/// Always on the keyboard, so Latin and Georgian never reload the keymap.
const FIXED: &str = "აბგდევზთიკლმნოპჟრსტუფქღყშჩცძწჭხჯჰ„“”‘’«»–—…°№₾€£©\u{a0}";

/// The characters on the AltGr levels: two per printable key.
struct Extras {
    slots: Vec<Option<char>>,
    used: Vec<u64>,
    clock: u64,
}

impl Extras {
    fn new() -> Self {
        let mut slots: Vec<_> = FIXED.chars().map(Some).collect();
        slots.resize(PRINTABLE.len() * 2, None);
        Self { used: vec![0; slots.len()], slots, clock: 0 }
    }

    /// Characters that can be loaded at once besides [`FIXED`].
    fn room(&self) -> usize {
        self.slots.len() - FIXED.chars().count()
    }

    /// Key code and modifiers that type `c`, if it is on the keyboard now.
    fn stroke(&self, c: char) -> Option<(u32, u32)> {
        match c {
            ' ' => return Some((57, 0)),
            '\n' => return Some((28, 0)),
            '\t' => return Some((15, 0)),
            _ => {}
        }
        if let Some(key) = PRINTABLE.iter().find(|p| p.plain == c || p.shifted == c) {
            return Some((key.code, if key.plain == c { 0 } else { SHIFT }));
        }
        let slot = self.slots.iter().position(|s| *s == Some(c))?;
        let keys = PRINTABLE.len();
        Some((PRINTABLE[slot % keys].code, if slot < keys { ALTGR } else { ALTGR | SHIFT }))
    }

    /// The longest start of `text` whose characters fit on the keyboard together.
    fn take<'a>(&self, text: &'a str) -> (&'a str, &'a str) {
        let mut fresh: Vec<char> = Vec::new();
        for (at, c) in text.char_indices() {
            if FIXED.contains(c) || c.is_ascii() || fresh.contains(&c) {
                continue;
            }
            if fresh.len() == self.room() {
                return text.split_at(at);
            }
            fresh.push(c);
        }
        (text, "")
    }

    /// Put every character of `text` (from [`Extras::take`]) on the keyboard, replacing the ones unused
    /// for longest. True = the keymap changed.
    fn load(&mut self, text: &str) -> bool {
        self.clock += 1;
        let fixed = FIXED.chars().count();
        let mut missing = Vec::new();
        for c in text.chars().filter(|c| !c.is_control()) {
            match self.slots.iter().position(|s| *s == Some(c)) {
                Some(slot) => self.used[slot] = self.clock,
                None if self.stroke(c).is_none() && !missing.contains(&c) => missing.push(c),
                None => {}
            }
        }
        for &c in &missing {
            let Some(slot) = (fixed..self.slots.len()).min_by_key(|&s| self.used[s]) else { break };
            self.slots[slot] = Some(c);
            self.used[slot] = self.clock;
        }
        !missing.is_empty()
    }

    /// The keymap text. The compositor resolves the includes and hands apps the complete map.
    fn keymap(&self) -> String {
        let sym = |c: Option<char>| c.map_or("NoSymbol".to_owned(), |c| format!("U{:04X}", u32::from(c)));
        let mut keys = String::new();
        for (i, key) in PRINTABLE.iter().enumerate() {
            keys.push_str(&format!(
                "replace key <{}> {{ type[1] = \"FOUR_LEVEL\", symbols[1] = [ {}, {}, {}, {} ] }};\n",
                key.name,
                sym(Some(key.plain)),
                sym(Some(key.shifted)),
                sym(self.slots[i]),
                sym(self.slots[i + PRINTABLE.len()])
            ));
        }
        // The evdev rules put media functions on F13 to F24; the app means the plain keys.
        for n in 13..=24 {
            keys.push_str(&format!("replace key <FK{n}> {{ [ F{n} ] }};\n"));
        }
        format!(
            "xkb_keymap {{\nxkb_keycodes {{ include \"evdev+aliases(qwerty)\" }};\nxkb_types {{ include \"complete\" }};\n\
             xkb_compat {{ include \"complete\" }};\nxkb_symbols {{ include \"pc+us+inet(evdev)+level3(ralt_switch)\"\n{keys}}};\n}};\n"
        )
    }
}

// ------------------------------------------------------------------ geometry

/// The pixel of `target` at a 0..1 position, in layout coordinates.
fn absolute(x: f64, y: f64, target: &Target) -> Option<(i32, i32)> {
    if !(0.0..=1.0).contains(&x) || !(0.0..=1.0).contains(&y) {
        return None;
    }
    let pixel = |ratio: f64, extent: u32| (ratio * f64::from(extent - 1)).round() as i32;
    Some((target.x + pixel(x, target.width), target.y + pixel(y, target.height)))
}

/// `motion_absolute` arguments (x, y, extents) for the middle of a layout pixel: half units, so rounding
/// in the compositor can't land on its neighbour.
fn on_layout((x, y): (i32, i32), layout: Area) -> (u32, u32, u32, u32) {
    let half = |at: i32, origin: i32| (at - origin).max(0) as u32 * 2 + 1;
    (half(x, layout.x), half(y, layout.y), layout.width * 2, layout.height * 2)
}

fn inside((x, y): (f64, f64), t: &Target) -> bool {
    let within = |at: f64, origin: i32, extent: u32| at >= f64::from(origin) && at < f64::from(origin) + f64::from(extent);
    within(x, t.x, t.width) && within(y, t.y, t.height)
}

/// Where a move from `at` ends when the cursor may not leave `t`.
fn confined(at: (f64, f64), dx: i32, dy: i32, t: &Target) -> (f64, f64) {
    let stay = |at: f64, by: i32, origin: i32, extent: u32| {
        (at + f64::from(by)).clamp(f64::from(origin), f64::from(origin) + f64::from(extent - 1))
    };
    (stay(at.0, dx, t.x, t.width), stay(at.1, dy, t.y, t.height))
}

/// Vertical and horizontal wheel movement in 1/120 notches, positive = down and right (Windows' up is
/// positive). `fine` = from the smooth fields, which win when present.
fn wheel(dy: i32, dx: i32, wy: Option<i32>, wx: Option<i32>) -> (i32, i32, bool) {
    const LIMIT: i32 = 120 * 100;
    let cap = |units: i32| units.clamp(-LIMIT, LIMIT);
    if wy.is_some() || wx.is_some() {
        (-cap(wy.unwrap_or(0)), cap(wx.unwrap_or(0)), true)
    } else {
        (-cap(dy.saturating_mul(120)), cap(dx.saturating_mul(120)), false)
    }
}

// ------------------------------------------------------------------ the desktop

/// What the compositor told us: only the input method has anything to say.
#[derive(Default)]
struct Heard {
    /// A text field of the focused app takes [`Emoji`] text.
    field: bool,
    pending: bool,
    done: u32,
    /// Another input method has the place.
    taken: bool,
}

impl Dispatch<ZwpInputMethodV2, ()> for Heard {
    fn event(heard: &mut Self, _: &ZwpInputMethodV2, event: zwp_input_method_v2::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        match event {
            zwp_input_method_v2::Event::Activate => heard.pending = true,
            zwp_input_method_v2::Event::Deactivate => heard.pending = false,
            zwp_input_method_v2::Event::Done => {
                heard.field = heard.pending;
                heard.done += 1;
            }
            zwp_input_method_v2::Event::Unavailable => heard.taken = true,
            _ => {}
        }
    }
}

impl Dispatch<wl_registry::WlRegistry, GlobalListContents> for Heard {
    fn event(_: &mut Self, _: &wl_registry::WlRegistry, _: wl_registry::Event, _: &GlobalListContents, _: &Connection, _: &QueueHandle<Self>) {}
}
delegate_noop!(Heard: ignore WlSeat);
delegate_noop!(Heard: ZwlrVirtualPointerManagerV1);
delegate_noop!(Heard: ZwlrVirtualPointerV1);
delegate_noop!(Heard: ZwpVirtualKeyboardManagerV1);
delegate_noop!(Heard: ZwpVirtualKeyboardV1);
delegate_noop!(Heard: ZwpInputMethodManagerV2);

/// Characters past U+FFFF (most emoji) as input method text. Chromium and Electron on Wayland cut a
/// key's character to 16 bits, so there a typed 🙂 is garbage. Made when the first one is typed.
enum Emoji {
    Untried(Option<ZwpInputMethodManagerV2>, WlSeat),
    Method(ZwpInputMethodV2),
}

/// Joins emoji into one ("👨‍👩‍👧"), so it goes the same way as they do.
fn wide(c: char) -> bool {
    u32::from(c) > 0xFFFF || matches!(c, '\u{200D}' | '\u{FE0F}')
}

/// How long the tracked cursor is trusted before Hyprland is asked again (the user's own mouse moves it too).
const CURSOR_FRESH: Duration = Duration::from_millis(250);

/// How long taps wait after the shown monitor changed by itself: the phone still sees the old one
/// until its video has restarted (0.4 s).
const NEW_MONITOR: Duration = Duration::from_millis(500);
/// Hyprland's stand-in when no monitor is connected.
const NO_MONITOR: &str = "FALLBACK";

/// Which of the phone's input is meant for what is on the screen now.
#[derive(Default)]
struct Aim {
    view: Option<View>,
    /// Taps wait until then.
    held: Option<Instant>,
    /// A position was dropped, so the cursor is not where the phone put it: no clicks until the next one.
    astray: bool,
}

impl Aim {
    fn new(view: Option<View>) -> Self {
        Self { view: view.filter(|v| v.target.name != NO_MONITOR), ..Self::default() }
    }

    /// The shown monitor or the layout changed. Only a change the user made on the phone is one he expects there.
    fn look(&mut self, view: Option<View>, now: Instant) {
        let new = Self::new(view).view;
        self.held = match (&self.view, &new) {
            (Some(old), Some(new)) if old.choice != new.choice => None,
            (Some(old), Some(new)) if old.target.name == new.target.name => self.held,
            (_, None) => self.held,
            _ => Some(now + NEW_MONITOR),
        };
        self.view = new;
    }

    fn takes(&mut self, input: &RemoteInput, now: Instant) -> bool {
        use RemoteInput::*;
        // Letting go is always right.
        if matches!(input, Up { .. } | Ping { .. }) {
            return true;
        }
        let open = self.view.is_some() && self.held.is_none_or(|until| now >= until);
        match input {
            Abs { .. } | Rel { .. } => {
                self.astray = !open && (self.astray || matches!(input, Abs { .. }));
                open
            }
            Down { .. } | Click { .. } | Dbl { .. } | Scroll { .. } => open && !self.astray,
            // Keys go to the focused window, whichever monitor is shown.
            _ => self.view.is_some(),
        }
    }
}

/// One phone's pointer and keyboard in the session. Dropping it releases everything it holds.
struct Desk {
    conn: Connection,
    queue: EventQueue<Heard>,
    pointer: ZwlrVirtualPointerV1,
    keyboard: ZwpVirtualKeyboardV1,
    emoji: Emoji,
    heard: Heard,
    extras: Extras,
    aim: Aim,
    buttons: [bool; 3],
    keys: Vec<u32>,
    mods: u32,
    /// The cursor as last asked or placed, and when it was asked.
    at: Option<((f64, f64), Instant)>,
}

/// Milliseconds on the clock compositors stamp real input with.
fn now() -> u32 {
    let mut t = libc::timespec { tv_sec: 0, tv_nsec: 0 };
    unsafe { libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut t) };
    (t.tv_sec as u64 * 1000 + t.tv_nsec as u64 / 1_000_000) as u32
}

fn memory_file(text: &str) -> std::io::Result<(File, u32)> {
    let fd = unsafe { libc::memfd_create(c"home-hub-keymap".as_ptr(), libc::MFD_CLOEXEC) };
    if fd < 0 {
        return Err(std::io::Error::last_os_error());
    }
    let mut file = unsafe { File::from_raw_fd(fd) };
    file.write_all(text.as_bytes())?;
    file.write_all(&[0])?;
    Ok((file, text.len() as u32 + 1))
}

impl Desk {
    fn open(view: Option<View>) -> Result<Self, String> {
        let path = target::wayland_socket()?;
        let stream = UnixStream::connect(&path).map_err(|e| format!("{}: {e}", path.display()))?;
        let conn = Connection::from_socket(stream).map_err(|e| e.to_string())?;
        let (globals, queue) = registry_queue_init::<Heard>(&conn).map_err(|e| e.to_string())?;
        let qh = queue.handle();
        fn missing(what: &'static str) -> impl Fn(wayland_client::globals::BindError) -> String {
            move |e| format!("the compositor has no {what}: {e}")
        }
        let seat: WlSeat = globals.bind(&qh, 1..=1, ()).map_err(missing("seat"))?;
        let pointers: ZwlrVirtualPointerManagerV1 = globals.bind(&qh, 1..=1, ()).map_err(missing("virtual pointer"))?;
        let keyboards: ZwpVirtualKeyboardManagerV1 = globals.bind(&qh, 1..=1, ()).map_err(missing("virtual keyboard"))?;
        let mut desk = Self {
            emoji: Emoji::Untried(globals.bind(&qh, 1..=1, ()).ok(), seat.clone()),
            heard: Heard::default(),
            pointer: pointers.create_virtual_pointer(Some(&seat), &qh, ()),
            keyboard: keyboards.create_virtual_keyboard(&seat, &qh, ()),
            conn,
            queue,
            extras: Extras::new(),
            aim: Aim::new(view),
            buttons: [false; 3],
            keys: Vec::new(),
            mods: 0,
            at: None,
        };
        desk.send_keymap()?;
        desk.settle()?;
        Ok(desk)
    }

    /// Send what is queued.
    fn flush(&mut self) -> Result<(), String> {
        match self.conn.flush() {
            Ok(()) => Ok(()),
            Err(WaylandError::Io(e)) if e.kind() == std::io::ErrorKind::WouldBlock => self.settle(),
            Err(e) => Err(e.to_string()),
        }
    }

    /// Send what is queued and wait until the compositor has handled it.
    fn settle(&mut self) -> Result<(), String> {
        self.queue.roundtrip(&mut self.heard).map(|_| ()).map_err(|e| e.to_string())
    }

    fn send_keymap(&mut self) -> Result<(), String> {
        let (file, size) = memory_file(&self.extras.keymap()).map_err(|e| format!("keymap: {e}"))?;
        self.keyboard.keymap(1, file.as_fd(), size); // 1 = xkb text
        // The file must live until it is sent.
        self.settle()
    }

    // Keyboard.

    fn press(&mut self, code: u32, down: bool) {
        self.keyboard.key(now(), code, u32::from(down));
        self.keys.retain(|k| *k != code);
        if down {
            self.keys.push(code);
        }
    }

    /// Hold exactly `mods`: the keys themselves (Hyprland, X11 apps) and the modifier state (Wayland apps).
    fn hold(&mut self, mods: u32) {
        for (bit, code) in MODS.into_iter().rev() {
            if self.mods & bit != 0 && mods & bit == 0 {
                self.press(code, false);
                self.mods &= !bit;
                self.keyboard.modifiers(self.mods, 0, 0, 0);
            }
        }
        for (bit, code) in MODS {
            if self.mods & bit == 0 && mods & bit != 0 {
                self.press(code, true);
                self.mods |= bit;
                self.keyboard.modifiers(self.mods, 0, 0, 0);
            }
        }
    }

    fn key(&mut self, name: &str, mods: &[Modifier]) -> Result<(), String> {
        let mut bits = mods.iter().fold(0, |bits, m| {
            bits | match m {
                Modifier::Ctrl => CTRL,
                Modifier::Alt => ALT,
                Modifier::Shift => SHIFT,
                Modifier::Win => WIN,
            }
        });
        let code = match name {
            "Win" => {
                bits |= WIN;
                None
            }
            _ => Some(key_code(name).ok_or_else(|| format!("unknown key {name:?}"))?),
        };
        self.hold(bits);
        if let Some(code) = code {
            self.press(code, true);
            self.press(code, false);
        }
        self.hold(0);
        Ok(())
    }

    fn text(&mut self, text: &str) -> Result<(), String> {
        let text = text.replace("\r\n", "\n").replace('\r', "\n");
        let mut rest = text.as_str();
        while let Some(first) = rest.chars().next() {
            // Runs of emoji and of everything else take turns.
            let run = rest.find(|c| wide(c) != wide(first)).unwrap_or(rest.len());
            if wide(first) && self.commit(&rest[..run])? {
                rest = &rest[run..];
                continue;
            }
            let part = self.extras.take(&rest[..run]).0;
            rest = &rest[part.len()..];
            if self.extras.load(part) {
                // X11 apps read a changed keymap late: let them finish what was typed on the old one.
                self.settle()?;
                std::thread::sleep(Duration::from_millis(20));
                self.send_keymap()?;
            }
            for (n, c) in part.chars().enumerate() {
                if let Some((code, mods)) = self.extras.stroke(c) {
                    self.hold(mods);
                    self.press(code, true);
                    self.press(code, false);
                }
                // Don't run ahead of the compositor on a long paste.
                if n % 32 == 31 {
                    self.settle()?;
                }
            }
            self.hold(0);
        }
        Ok(())
    }

    /// Give `text` to the focused text field as an input method. False = it has none: type it.
    fn commit(&mut self, text: &str) -> Result<bool, String> {
        if let Emoji::Untried(manager, seat) = &mut self.emoji {
            let Some(manager) = manager.take() else { return Ok(false) };
            self.emoji = Emoji::Method(manager.get_input_method(seat, &self.queue.handle(), ()));
            // The app is told of the input method and answers with its text field.
            let asked = Instant::now();
            while !self.heard.field && !self.heard.taken && asked.elapsed() < Duration::from_millis(200) {
                self.settle()?;
                std::thread::sleep(Duration::from_millis(5));
            }
        }
        self.settle()?;
        let Emoji::Method(method) = &self.emoji else { return Ok(false) };
        if !self.heard.field || self.heard.taken {
            return Ok(false);
        }
        for part in text.chars().collect::<Vec<_>>().chunks(500) {
            method.commit_string(part.iter().collect());
            method.commit(self.heard.done);
        }
        self.settle()?;
        Ok(true)
    }

    // Pointer.

    fn place(&mut self, at: (i32, i32), layout: Area) {
        let (x, y, w, h) = on_layout(at, layout);
        self.pointer.motion_absolute(now(), x, y, w, h);
        self.pointer.frame();
        self.at = Some(((f64::from(at.0), f64::from(at.1)), Instant::now()));
    }

    /// With a chosen monitor: the cursor, brought onto that monitor if it was elsewhere. None = no monitor was chosen.
    fn on_chosen(&mut self) -> Option<((f64, f64), Target)> {
        let view = self.aim.view.clone().filter(|v| v.pinned)?;
        let at = match self.at {
            Some((at, asked)) if asked.elapsed() < CURSOR_FRESH => Some(at),
            known => target::cursor().or(known.map(|(at, _)| at)),
        };
        let at = match at.filter(|at| inside(*at, &view.target)) {
            Some(at) => at,
            // Mid-drag the cursor is where the user wants it.
            None if self.buttons.contains(&true) && at.is_some() => at?,
            None => {
                let (x, y) = absolute(0.5, 0.5, &view.target)?;
                self.place((x, y), view.layout);
                (f64::from(x), f64::from(y))
            }
        };
        match self.at {
            Some((known, asked)) if known == at && asked.elapsed() < CURSOR_FRESH => {}
            _ => self.at = Some((at, Instant::now())),
        }
        Some((at, view.target))
    }

    fn button(&mut self, button: Button, down: bool) {
        if self.buttons[button as usize] == down {
            return;
        }
        let code = match button {
            Button::Left => 0x110,
            Button::Right => 0x111,
            Button::Middle => 0x112,
        };
        let state = if down { wl_pointer::ButtonState::Pressed } else { wl_pointer::ButtonState::Released };
        self.pointer.button(now(), code, state);
        self.pointer.frame();
        self.buttons[button as usize] = down;
    }

    fn click(&mut self, button: Button) {
        self.button(button, false);
        self.button(button, true);
        self.button(button, false);
    }

    fn scroll(&mut self, axis: wl_pointer::Axis, units: i32, fine: bool) {
        if units == 0 {
            return;
        }
        // 15 per notch is what a real wheel sends; Hyprland turns the fine form into exact 1/120 notches.
        let value = f64::from(units) / 8.0;
        self.pointer.axis_source(wl_pointer::AxisSource::Wheel);
        if fine {
            self.pointer.axis(now(), axis, value);
        } else {
            self.pointer.axis_discrete(now(), axis, value, units / 120);
        }
        self.pointer.frame();
    }

    fn apply(&mut self, input: RemoteInput) -> Result<(), String> {
        if !self.aim.takes(&input, Instant::now()) {
            return Ok(());
        }
        match input {
            RemoteInput::Ping { .. } => {}
            RemoteInput::Abs { x, y } => {
                let view = self.aim.view.clone().ok_or("no monitor")?;
                let at = absolute(x, y, &view.target).ok_or("position out of range")?;
                self.place(at, view.layout);
            }
            RemoteInput::Rel { dx, dy } => {
                let (mut x, mut y) = (f64::from(dx), f64::from(dy));
                if let Some((at, target)) = self.on_chosen() {
                    let to = confined(at, dx, dy, &target);
                    (x, y) = (to.0 - at.0, to.1 - at.1);
                    if let Some((known, _)) = &mut self.at {
                        *known = to;
                    }
                } else {
                    self.at = None;
                }
                self.pointer.motion(now(), x, y);
                self.pointer.frame();
            }
            RemoteInput::Down { b } => {
                self.on_chosen();
                self.button(b, true);
            }
            RemoteInput::Up { b } => self.button(b, false),
            RemoteInput::Click { b } => {
                self.on_chosen();
                self.click(b);
            }
            RemoteInput::Dbl { b } => {
                self.on_chosen();
                self.click(b);
                self.click(b);
            }
            RemoteInput::Scroll { dy, dx, wy, wx } => {
                self.on_chosen();
                let (vertical, horizontal, fine) = wheel(dy, dx, wy, wx);
                self.scroll(wl_pointer::Axis::VerticalScroll, vertical, fine);
                self.scroll(wl_pointer::Axis::HorizontalScroll, horizontal, fine);
            }
            RemoteInput::Key { k, mods } => self.key(&k, &mods)?,
            RemoteInput::Text { s } => self.text(&s)?,
        }
        Ok(())
    }
}

impl Drop for Desk {
    /// Hyprland keeps a closed virtual keyboard's keys down (`release_pressed_on_close` is off), so let go here.
    fn drop(&mut self) {
        for button in [Button::Left, Button::Right, Button::Middle] {
            self.button(button, false);
        }
        self.hold(0);
        for code in std::mem::take(&mut self.keys) {
            self.press(code, false);
        }
        let _ = self.settle();
        if let Emoji::Method(method) = &self.emoji {
            method.destroy();
        }
        self.pointer.destroy();
        self.keyboard.destroy();
        let _ = self.settle();
    }
}

// ------------------------------------------------------------------ the socket

enum Command {
    Input(RemoteInput),
    View(Option<View>),
    /// Notice a dead compositor while nothing is sent.
    Check,
}

/// A [`Desk`] on its own thread; it ends when the sender is dropped or the session is gone.
async fn start(view: Option<View>) -> Result<(mpsc::Sender<Command>, JoinHandle<()>), String> {
    let (tx, mut rx) = mpsc::channel::<Command>(256);
    let (ready, opened) = tokio::sync::oneshot::channel();
    let thread = std::thread::Builder::new()
        .name("remote-input".into())
        .spawn(move || {
            let mut desk = match Desk::open(view) {
                Ok(desk) => desk,
                Err(e) => return drop(ready.send(Err(e))),
            };
            let _ = ready.send(Ok(()));
            while let Some(command) = rx.blocking_recv() {
                let alive = match command {
                    Command::Input(input) => {
                        if let Err(e) = desk.apply(input) {
                            log(&format!("Input rejected: {e}"));
                        }
                        desk.flush()
                    }
                    Command::View(view) => {
                        desk.aim.look(view, Instant::now());
                        Ok(())
                    }
                    Command::Check => desk.settle(),
                };
                if let Err(e) = alive {
                    return log(&format!("Input stopped, the desktop session is gone: {e}"));
                }
            }
        })
        .map_err(|e| e.to_string())?;
    timeout(Duration::from_secs(5), opened).await.map_err(|_| "the desktop does not answer")?.map_err(|_| "the input thread died")??;
    Ok((tx, thread))
}

/// The app pings every 2 s: a silent socket is a dead phone, and whatever it held must be let go.
const SILENCE: Duration = Duration::from_secs(12);
const WAKE_CHECK: Duration = Duration::from_secs(2);

async fn drive(socket: &mut WebSocket, tx: &mpsc::Sender<Command>, views: &mut watch::Receiver<Option<View>>) {
    let mut woken: Option<Instant> = None;
    loop {
        let message = tokio::select! {
            changed = views.changed() => {
                let view = views.borrow_and_update().clone();
                if changed.is_err() || tx.send(Command::View(view)).await.is_err() {
                    return;
                }
                continue;
            }
            message = timeout(SILENCE, socket.recv()) => match message {
                Ok(Some(Ok(message))) => message,
                _ => return,
            },
        };
        let text = match message {
            Message::Text(text) => text,
            Message::Close(_) => {
                let _ = timeout(Duration::from_secs(1), socket.flush()).await;
                return;
            }
            _ => continue,
        };
        let command = match serde_json::from_str::<RemoteInput>(&text) {
            Ok(RemoteInput::Ping { id }) => {
                let pong = Message::Text(json!({"t": "pong", "id": id}).to_string().into());
                if !matches!(timeout(Duration::from_millis(250), socket.send(pong)).await, Ok(Ok(()))) {
                    return;
                }
                Command::Check
            }
            Ok(input) => {
                if woken.is_none_or(|at| at.elapsed() > WAKE_CHECK) {
                    woken = Some(Instant::now());
                    tokio::task::spawn_blocking(|| {
                        if let Err(e) = target::wake() {
                            log(&format!("Could not wake the screens: {e}"));
                        }
                    });
                }
                Command::Input(input)
            }
            Err(_) => continue,
        };
        if tx.send(command).await.is_err() {
            return;
        }
    }
}

/// The one phone's place.
static SLOT: LazyLock<Arc<Semaphore>> = LazyLock::new(|| Arc::new(Semaphore::new(1)));

/// A phone holds the mouse and keyboard (for `/api/sysinfo`).
pub fn controlling() -> bool {
    SLOT.available_permits() == 0
}

async fn input(upgrade: WebSocketUpgrade) -> Result<Response, files::Error> {
    let guard = SLOT
        .clone()
        .try_acquire_owned()
        .map_err(|_| files::error(StatusCode::CONFLICT, "input is already connected"))?;
    let down = |e: String| {
        log(&format!("Input refused: {e}"));
        files::error(StatusCode::SERVICE_UNAVAILABLE, "nobody is logged in on the PC's desktop")
    };
    let mut views = target::views().await.map_err(down)?;
    let view = views.borrow_and_update().clone();
    let (tx, thread) = start(view).await.map_err(down)?;
    Ok(upgrade.max_message_size(8192).max_frame_size(8192).on_upgrade(move |mut socket| async move {
        drive(&mut socket, &tx, &mut views).await;
        // The next phone gets the slot only once this one's buttons and keys are up.
        drop(tx);
        let _ = timeout(Duration::from_secs(3), tokio::task::spawn_blocking(move || thread.join())).await;
        drop(guard);
    }))
}

pub fn routes<S: Clone + Send + Sync + 'static>() -> Router<S> {
    Router::new().route("/api/control/input", get(input))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn key_names_are_the_windows_agents() {
        // Codes from linux/input-event-codes.h.
        for (name, code) in [("Enter", 28), ("Esc", 1), ("Back", 14), ("Del", 111), ("PgUp", 104), ("PgDn", 109), ("Menu", 127), ("a", 30), ("z", 44),
                             ("m", 50), ("1", 2), ("0", 11), ("F1", 59), ("F10", 68), ("F11", 87), ("F12", 88), ("F13", 183), ("F24", 194)] {
            assert_eq!(key_code(name), Some(code), "{name}");
        }
        for name in ["A", "F0", "F25", "", "-", "Ctrl"] {
            assert_eq!(key_code(name), None, "{name}");
        }
    }

    #[test]
    fn text_finds_every_character_and_never_drops_one_still_needed() {
        let mut extras = Extras::new();
        assert!(!extras.load("Hello, გამარჯობა!\n"), "Latin and Georgian need no new keymap");
        assert_eq!(extras.stroke('H'), Some((35, SHIFT)));
        assert_eq!(extras.stroke('ა').map(|(_, mods)| mods & ALTGR), Some(ALTGR));
        assert!(extras.load("🙂") && !extras.load("🙂"));
        // More new characters than fit: typed in parts, each part complete.
        let long: String = (0..200).filter_map(|n| char::from_u32(0x4E00 + n)).collect();
        let (mut rest, mut typed) = (long.as_str(), String::new());
        while !rest.is_empty() {
            let (part, after) = extras.take(rest);
            extras.load(part);
            assert!(part.chars().all(|c| extras.stroke(c).is_some()));
            typed.push_str(part);
            rest = after;
        }
        assert_eq!(typed, long);
    }

    #[test]
    fn taps_wait_when_the_monitor_changes_by_itself() {
        let view = |name: &str, choice| {
            let target = Target { name: name.into(), x: 0, y: 0, width: 1920, height: 1080, scale: 1.0, refresh: 60.0, focused: true };
            Some(View { target, layout: Area { x: 0, y: 0, width: 1920, height: 1080 }, pinned: false, choice })
        };
        let (abs, rel) = (RemoteInput::Abs { x: 0.5, y: 0.5 }, RemoteInput::Rel { dx: 1, dy: 1 });
        let (click, up) = (RemoteInput::Click { b: Button::Left }, RemoteInput::Up { b: Button::Left });
        let key = RemoteInput::Text { s: "x".into() };
        let start = Instant::now();
        let at = |ms| start + Duration::from_millis(ms);
        let mut aim = Aim::new(view("DP-3", 1));
        assert!(aim.takes(&abs, start) && aim.takes(&click, start), "nothing waits when the phone connects");
        aim.look(view("HDMI-A-1", 1), at(0));
        for input in [&rel, &click, &abs, &click] {
            assert!(!aim.takes(input, at(499)));
        }
        assert!(aim.takes(&up, at(499)) && aim.takes(&key, at(499)));
        // The tap's position was dropped, so its click must not land where the cursor happens to be.
        assert!(!aim.takes(&click, at(500)) && aim.takes(&abs, at(500)) && aim.takes(&click, at(500)));
        // the user chose the other one on the phone, or only the layout changed: nothing waits.
        aim.look(view("DP-3", 2), at(1000));
        assert!(aim.takes(&click, at(1000)));
        aim.look(view("DP-3", 2), at(1000));
        assert!(aim.takes(&click, at(1000)));
        // No monitor, or Hyprland's stand-in for one.
        for none in [None, view("FALLBACK", 2)] {
            aim.look(none, at(2000));
            for input in [&abs, &rel, &click, &key] {
                assert!(!aim.takes(input, at(9000)));
            }
            assert!(aim.takes(&up, at(9000)));
            aim.look(view("DP-3", 2), at(9000));
            assert!(!aim.takes(&abs, at(9100)) && aim.takes(&key, at(9100)) && aim.takes(&abs, at(9500)));
        }
    }

    #[test]
    fn positions_land_on_the_chosen_monitor() {
        let t = Target { name: "HDMI-A-1".into(), x: 1920, y: -200, width: 1920, height: 1080, scale: 1.0, refresh: 60.0, focused: false };
        let layout = Area { x: -1280, y: -200, width: 5120, height: 1280 };
        assert_eq!(absolute(0.0, 0.0, &t), Some((1920, -200)));
        assert_eq!(absolute(1.0, 1.0, &t), Some((3839, 879)));
        assert_eq!(absolute(1.01, 0.0, &t), None);
        assert_eq!(absolute(f64::NAN, 0.0, &t), None);
        let (x, y, w, h) = on_layout((3839, 879), layout);
        let back = (f64::from(x) / f64::from(w) * 5120.0 - 1280.0, f64::from(y) / f64::from(h) * 1280.0 - 200.0);
        assert_eq!((back.0.floor(), back.1.floor()), (3839.0, 879.0));
        assert_eq!(confined((3800.0, 0.0), 500, -5000, &t), (3839.0, -200.0));
        assert_eq!(wheel(1, -2, None, None), (-120, -240, false));
        assert_eq!(wheel(1, 0, Some(37), None), (-37, 0, true));
    }
}
