//! Who sets a Claude box terminal's size. While a PC window ("Show on PC", the `pc-agent.exe view`
//! tab in the user's WezTerm) is open on a chat, that window's size wins: a phone terminal tab (the raw
//! screen, which the user or the app opens while Claude is stuck) never shrinks it. Its size is kept and
//! applied once the last PC window has closed. Like the reference app, where the phone's tmux client
//! is `ignore-size` while the chat has a desk viewer (the Python prototype's term.py `_spawn`).
//!
//! Before 1.8.2 every viewer's resize went straight to the console, and the last one won. A phone
//! tab attaching (or reconnecting) while the PC window was open resized Claude to phone width;
//! the WezTerm tab still had its own size, so it showed Claude's small frame in its top-left
//! corner over the rest of the old frame, its input box still at the bottom (reproduced through
//! ConPTY on pc, see the 182-d report). The PC window sends a size only when its own console
//! changes, so it stayed that way.

use super::pty::PtyProc;
use std::sync::{Arc, Mutex};

pub type Size = (u16, u16);

/// The sizes the open PC windows and phone tabs of one terminal ask for, latest last.
#[derive(Debug, Default)]
pub struct Owners {
    next: u64,
    desks: Vec<(u64, Size)>,
    phones: Vec<(u64, Option<Size>)>,
}

impl Owners {
    fn key(&mut self) -> u64 {
        self.next += 1;
        self.next
    }

    /// A PC window opened at `size`: its key; the console takes `size`.
    pub fn desk_open(&mut self, size: Size) -> u64 {
        let key = self.key();
        self.desks.push((key, size));
        key
    }

    /// A PC window's console changed size: the size to give the console (None: not open).
    pub fn desk_resize(&mut self, key: u64, size: Size) -> Option<Size> {
        let at = self.desks.iter().position(|(k, _)| *k == key)?;
        self.desks.remove(at);
        self.desks.push((key, size));
        Some(size)
    }

    /// A PC window closed: the size the console goes back to, if any. Another open PC window's
    /// (the latest), else the size the latest phone tab asked for; else it keeps its size.
    pub fn desk_close(&mut self, key: u64) -> Option<Size> {
        let at = self.desks.iter().position(|(k, _)| *k == key)?;
        self.desks.remove(at);
        self.wanted()
    }

    pub fn phone_open(&mut self) -> u64 {
        let key = self.key();
        self.phones.push((key, None));
        key
    }

    /// A phone tab asked for `size`: the size to give the console now, or None while a PC window
    /// is open (kept for when the last one closes).
    pub fn phone_resize(&mut self, key: u64, size: Size) -> Option<Size> {
        let at = self.phones.iter().position(|(k, _)| *k == key)?;
        self.phones.remove(at);
        self.phones.push((key, Some(size)));
        self.desks.is_empty().then_some(size)
    }

    pub fn phone_close(&mut self, key: u64) {
        self.phones.retain(|(k, _)| *k != key);
    }

    #[cfg(test)]
    pub fn desk_open_now(&self) -> bool {
        !self.desks.is_empty()
    }

    fn wanted(&self) -> Option<Size> {
        self.desks.last().map(|(_, s)| *s).or_else(|| self.phones.iter().rev().find_map(|(_, s)| *s))
    }
}

#[derive(Clone, Copy, Debug, PartialEq)]
enum Kind {
    Desk,
    Phone,
}

/// One PC window's or phone tab's say in the size. Dropping it gives the console back to the
/// others (see [`Owners::desk_close`]) on a thread of its own, through
/// [`PtyProc::resize_if`]: a resize made meanwhile is never undone.
pub struct SizeClaim {
    proc: Arc<PtyProc>,
    key: u64,
    kind: Kind,
}

impl SizeClaim {
    /// This PC window's console or this phone tab now has `size`: the size to give the console
    /// (None: nothing to do; a phone tab while a PC window is open).
    pub fn resize(&self, size: Size) -> Option<Size> {
        let mut owners = lock(&self.proc.owners);
        match self.kind {
            Kind::Desk => owners.desk_resize(self.key, size),
            Kind::Phone => owners.phone_resize(self.key, size),
        }
    }
}

impl Drop for SizeClaim {
    fn drop(&mut self) {
        let back = {
            let mut owners = lock(&self.proc.owners);
            match self.kind {
                Kind::Desk => owners.desk_close(self.key),
                Kind::Phone => {
                    owners.phone_close(self.key);
                    None
                }
            }
        };
        let Some((cols, rows)) = back else { return };
        let now = self.proc.size();
        if now == (cols, rows) || self.proc.exit_code().is_some() {
            return;
        }
        let proc = self.proc.clone();
        let _ = std::thread::Builder::new().name(format!("pty-size-{}", proc.name)).spawn(move || {
            let _ = proc.resize_if(now, cols, rows);
        });
    }
}

impl PtyProc {
    /// A PC window opened at `size`: its claim and the size to give the console (`size`).
    pub fn desk_claim(self: &Arc<Self>, size: Size) -> (SizeClaim, Size) {
        let key = lock(&self.owners).desk_open(size);
        (SizeClaim { proc: self.clone(), key, kind: Kind::Desk }, size)
    }

    /// A phone terminal tab attached: its claim (its resizes go through [`SizeClaim::resize`]).
    pub fn phone_claim(self: &Arc<Self>) -> SizeClaim {
        let key = lock(&self.owners).phone_open();
        SizeClaim { proc: self.clone(), key, kind: Kind::Phone }
    }
}

fn lock<T>(mutex: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|p| p.into_inner())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_phone_never_resizes_while_a_pc_window_is_open() {
        let mut o = Owners::default();
        let phone = o.phone_open();
        assert_eq!(o.phone_resize(phone, (50, 30)), Some((50, 30)), "no PC window: the phone sizes it");
        let desk = o.desk_open((211, 49));
        assert!(o.desk_open_now());
        assert_eq!(o.phone_resize(phone, (48, 28)), None, "the PC window's size wins");
        assert_eq!(o.desk_resize(desk, (200, 45)), Some((200, 45)), "the PC window follows its pane");
        assert_eq!(o.desk_close(desk), Some((48, 28)), "closed: the phone's latest size comes back");
        assert!(!o.desk_open_now());
        assert_eq!(o.phone_resize(phone, (52, 30)), Some((52, 30)));
    }

    #[test]
    fn closing_a_pc_window_hands_the_size_to_the_next_owner() {
        let mut o = Owners::default();
        let a = o.desk_open((211, 49));
        let b = o.desk_open((150, 40));
        assert_eq!(o.desk_resize(a, (210, 49)), Some((210, 49)));
        // b closes: a (still open) is the latest PC window; its size comes back.
        assert_eq!(o.desk_close(b), Some((210, 49)));
        // a closes, no phone tab: the console keeps its size.
        assert_eq!(o.desk_close(a), None);
        assert_eq!(o.desk_close(a), None, "twice is harmless");
        assert_eq!(o.desk_resize(a, (1, 1)), None, "a closed window sizes nothing");
    }

    #[test]
    fn a_phone_tab_that_never_sized_or_left_gives_nothing_back() {
        let mut o = Owners::default();
        let p1 = o.phone_open();
        let p2 = o.phone_open();
        let desk = o.desk_open((211, 49));
        assert_eq!(o.phone_resize(p1, (50, 30)), None);
        o.phone_close(p1);
        assert_eq!(o.desk_close(desk), None, "p1 left, p2 never asked for a size");
        let desk = o.desk_open((211, 49));
        assert_eq!(o.phone_resize(p2, (44, 20)), None);
        assert_eq!(o.desk_close(desk), Some((44, 20)));
    }
}
