//! Pure pointer math for relative (trackpad) moves. No Win32 here, so it is unit-tested on every
//! platform; desktop.rs feeds it the cursor reading and the virtual desktop rectangle.

use std::time::{Duration, Instant};

/// The virtual desktop rectangle (all monitors), in physical pixels.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Desk {
    pub x: i32,
    pub y: i32,
    pub w: i32,
    pub h: i32,
}

/// Cursor + delta clamped to the virtual desktop, in pixels.
pub fn relative_pixel(cursor: (i32, i32), dx: i32, dy: i32, desk: Desk) -> Option<(i32, i32)> {
    if desk.w <= 0 || desk.h <= 0 {
        return None;
    }
    let clamp = |position: i32, delta: i32, origin: i32, extent: i32| {
        i64::from(position)
            .saturating_add(i64::from(delta))
            .clamp(i64::from(origin), i64::from(origin) + i64::from(extent) - 1) as i32
    };
    Some((
        clamp(cursor.0, dx, desk.x, desk.w),
        clamp(cursor.1, dy, desk.y, desk.h),
    ))
}

/// A pixel on the virtual desktop as MOUSEEVENTF_VIRTUALDESK coordinates (0..65535). `desk` must be
/// non-empty (relative_pixel already checked it).
pub fn desk_coords(pixel: (i32, i32), desk: Desk) -> (i32, i32) {
    let normalize = |position: i32, origin: i32, extent: i32| {
        let offset = (i64::from(position) - i64::from(origin)).clamp(0, i64::from(extent) - 1);
        ((offset as u64 * 65536).div_ceil(extent as u64)) as i32
    };
    (
        normalize(pixel.0, desk.x, desk.w),
        normalize(pixel.1, desk.y, desk.h),
    )
}

/// Cursor position + delta, clamped to the virtual desktop, as MOUSEEVENTF_VIRTUALDESK coordinates.
#[cfg_attr(not(test), allow(dead_code))]
pub fn relative_target(cursor: (i32, i32), dx: i32, dy: i32, desk: Desk) -> Option<(i32, i32)> {
    relative_pixel(cursor, dx, dy, desk).map(|pixel| desk_coords(pixel, desk))
}

impl Desk {
    fn contains(&self, p: (i32, i32)) -> bool {
        self.w > 0
            && self.h > 0
            && i64::from(p.0) >= i64::from(self.x)
            && i64::from(p.0) < i64::from(self.x) + i64::from(self.w)
            && i64::from(p.1) >= i64::from(self.y)
            && i64::from(p.1) < i64::from(self.y) + i64::from(self.h)
    }

    /// The pixel of this rectangle closest to `p` (unchanged when `p` is inside). Empty rect: `p`.
    fn clamp(&self, p: (i32, i32)) -> (i32, i32) {
        if self.w <= 0 || self.h <= 0 {
            return p;
        }
        let axis = |v: i32, origin: i32, extent: i32| {
            i64::from(v).clamp(i64::from(origin), i64::from(origin) + i64::from(extent) - 1) as i32
        };
        (axis(p.0, self.x, self.w), axis(p.1, self.y, self.h))
    }

    fn distance2(&self, p: (i32, i32)) -> i64 {
        let q = self.clamp(p);
        let (dx, dy) = (i64::from(p.0) - i64::from(q.0), i64::from(p.1) - i64::from(q.1));
        dx * dx + dy * dy
    }
}

/// Where Windows will really put the cursor for `target`: on the monitor nearest to it (the virtual
/// desktop's bounding box has dead areas wherever monitors differ in size or don't line up), then
/// inside the ClipCursor rectangle. `monitor_near` answers like MonitorFromPoint with
/// MONITOR_DEFAULTTONEAREST + GetMonitorInfoW's rcMonitor; None (no answer) keeps the target. A
/// target recorded where the cursor can't go would make the next moves start from that dead spot,
/// so the cursor wouldn't move back until the phone had undone all the overshoot.
pub fn reachable(
    target: (i32, i32),
    monitor_near: impl Fn((i32, i32)) -> Option<Desk>,
    clip: Option<Desk>,
) -> (i32, i32) {
    let on_monitor = monitor_near(target).map_or(target, |m| m.clamp(target));
    clip.map_or(on_monitor, |c| c.clamp(on_monitor))
}

/// MONITOR_DEFAULTTONEAREST over a list of monitor rectangles (the containing one, else the
/// closest). Used by tests and as a stand-in where Win32 isn't available.
#[cfg_attr(not(test), allow(dead_code))]
pub fn nearest_monitor(monitors: &[Desk], p: (i32, i32)) -> Option<Desk> {
    monitors
        .iter()
        .find(|m| m.contains(p))
        .or_else(|| monitors.iter().filter(|m| m.w > 0 && m.h > 0).min_by_key(|m| m.distance2(p)))
        .copied()
}

/// SendInput only queues a move; the cursor position updates a moment later. When relative moves
/// arrive back to back (Wi-Fi delivers phone packets in bursts), reading the cursor for the second
/// one can still return the position from before the first, and that first move is silently lost:
/// the trackpad feels sticky and uneven. This remembers the targets still in flight, so a reading
/// that is any of them (or the spot they started from) continues from the newest target instead.
/// Any other reading (a real mouse moved, Windows snapped the cursor off a monitor gap) wins.
#[derive(Default)]
pub struct PointerTrack {
    origin: (i32, i32),
    in_flight: Vec<(i32, i32)>,
    at: Option<Instant>,
}

impl PointerTrack {
    /// After this long every queued move has long been applied, so the reading is the truth.
    const FRESH: Duration = Duration::from_millis(250);
    const MAX_IN_FLIGHT: usize = 32;

    /// Where the next relative move should start, given the cursor position Windows reports now.
    pub fn base(&self, reading: (i32, i32), now: Instant) -> (i32, i32) {
        let fresh = self
            .at
            .is_some_and(|at| now.saturating_duration_since(at) < Self::FRESH);
        match self.in_flight.last() {
            Some(&newest)
                if fresh && (reading == self.origin || self.in_flight.contains(&reading)) =>
            {
                newest
            }
            _ => reading,
        }
    }

    /// A move from `reading` (the cursor as read for it) to `target` was injected at `now`.
    pub fn placed(&mut self, reading: (i32, i32), target: (i32, i32), now: Instant) {
        let continues =
            self.base(reading, now) != reading || self.in_flight.last() == Some(&reading);
        if !continues {
            self.origin = reading;
            self.in_flight.clear();
        } else if let Some(applied) = self.in_flight.iter().position(|&p| p == reading) {
            // Everything up to the reading has landed; only later targets are still queued.
            self.origin = reading;
            self.in_flight.drain(..=applied);
        }
        if self.in_flight.len() >= Self::MAX_IN_FLIGHT {
            self.in_flight.remove(0);
        }
        self.in_flight.push(target);
        self.at = Some(now);
    }

    /// An absolute move or a non-tracked relative move happened: trust the next reading.
    pub fn forget(&mut self) {
        self.in_flight.clear();
        self.at = None;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const DESK: Desk = Desk {
        x: -1920,
        y: 0,
        w: 3840,
        h: 1080,
    };

    #[test]
    fn relative_moves_become_clamped_virtual_desktop_coordinates() {
        // The primary monitor's top-left pixel sits in the middle of a two-monitor desk.
        assert_eq!(relative_target((0, 0), 0, 0, DESK), Some((32768, 0)));
        assert_eq!(relative_target((10, 10), -5, 3, DESK), Some((32854, 789)));
        assert_eq!(
            relative_target((1900, 1070), 500, 500, DESK),
            Some((65519, 65476))
        );
        assert_eq!(relative_target((-1900, 0), -500, -9, DESK), Some((0, 0)));
        assert_eq!(relative_target((0, 0), i32::MAX, 0, DESK), Some((65519, 0)));
        assert_eq!(relative_target((0, 0), 1, 1, Desk { w: 0, ..DESK }), None);
    }

    #[test]
    fn every_pixel_round_trips_through_virtual_desk_coordinates() {
        // Windows maps a VIRTUALDESK coordinate back to pixel floor(c * extent / 65536).
        for extent in [1080, 1440, 2560, 3840, 5120] {
            let desk = Desk {
                x: 0,
                y: 0,
                w: extent,
                h: extent,
            };
            for pixel in 0..extent {
                let (c, _) = desk_coords((pixel, 0), desk);
                assert_eq!((i64::from(c) * i64::from(extent)) >> 16, i64::from(pixel));
            }
        }
    }

    #[test]
    fn stale_cursor_readings_do_not_lose_back_to_back_moves() {
        let t0 = Instant::now();
        let ms = |n| t0 + Duration::from_millis(n);
        let mut track = PointerTrack::default();
        // Move 1 from (100,100) by +5: nothing in flight yet, the reading is the base.
        assert_eq!(track.base((100, 100), t0), (100, 100));
        track.placed((100, 100), (105, 100), t0);
        // Move 2 arrives before Windows applied move 1: the reading is still (100,100).
        let base = track.base((100, 100), ms(1));
        assert_eq!(base, (105, 100));
        track.placed((100, 100), (110, 100), ms(1));
        // Move 3: Windows has applied move 1 but not move 2.
        let base = track.base((105, 100), ms(2));
        assert_eq!(base, (110, 100));
        track.placed((105, 100), (115, 100), ms(2));
        // Move 4: everything landed.
        assert_eq!(track.base((115, 100), ms(10)), (115, 100));
        track.placed((115, 100), (120, 100), ms(10));
        // Move 5: move 4 still queued; the old origin (100,100) is no longer "in flight".
        assert_eq!(track.base((115, 100), ms(11)), (120, 100));
        assert_eq!(track.base((100, 100), ms(11)), (100, 100));
    }

    #[test]
    fn a_real_mouse_or_old_history_wins_over_the_tracked_target() {
        let t0 = Instant::now();
        let mut track = PointerTrack::default();
        track.placed((100, 100), (105, 100), t0);
        // Someone moved the real mouse: the reading is unrelated to what we injected.
        assert_eq!(track.base((700, 300), t0), (700, 300));
        // A reading that looks stale but is old is trusted (the move must have been dropped).
        assert_eq!(
            track.base((100, 100), t0 + Duration::from_secs(1)),
            (100, 100)
        );
        track.forget();
        assert_eq!(track.base((100, 100), t0), (100, 100));
    }

    /// A 1920x1080 monitor left of a 2560x1440 one, tops aligned: the virtual desktop is 4480x1440,
    /// and x < 1920, y >= 1080 is a dead area no cursor can reach.
    const MIXED: [Desk; 2] = [
        Desk { x: 0, y: 0, w: 1920, h: 1080 },
        Desk { x: 1920, y: 0, w: 2560, h: 1440 },
    ];
    const MIXED_DESK: Desk = Desk { x: 0, y: 0, w: 4480, h: 1440 };

    /// Windows as the fake: an injected target lands where Windows would put it (nearest monitor,
    /// then the clip rect), and the cursor reading lags one move behind (SendInput is queued).
    struct FakeWindows {
        clip: Option<Desk>,
        landed: (i32, i32),
        queued: Option<(i32, i32)>,
    }

    impl FakeWindows {
        fn read(&mut self) -> (i32, i32) {
            let now = self.landed;
            if let Some(q) = self.queued.take() {
                self.landed = q;
            }
            now
        }
        fn inject(&mut self, target: (i32, i32)) {
            let near = |p| nearest_monitor(&MIXED, p);
            let real = reachable(target, near, self.clip);
            if let Some(q) = self.queued.replace(real) {
                self.landed = q;
            }
        }
    }

    /// One relative move as desktop.rs does it.
    fn relative_move(win: &mut FakeWindows, track: &mut PointerTrack, dx: i32, dy: i32, now: Instant) {
        let cursor = win.read();
        let raw = relative_pixel(track.base(cursor, now), dx, dy, MIXED_DESK).unwrap();
        let target = reachable(raw, |p| nearest_monitor(&MIXED, p), win.clip);
        win.inject(target);
        track.placed(cursor, target, now);
    }

    fn settle(win: &mut FakeWindows) -> (i32, i32) {
        win.read();
        win.read()
    }

    #[test]
    fn overshooting_a_short_monitors_edge_never_leaves_the_cursor_dead() {
        let t0 = Instant::now();
        let ms = |n| t0 + Duration::from_millis(n);
        let mut win = FakeWindows { clip: None, landed: (500, 1070), queued: None };
        let mut track = PointerTrack::default();
        // 10 moves down past the bottom of the short monitor (into the dead area).
        for i in 0..10 {
            relative_move(&mut win, &mut track, 0, 20, ms(i));
        }
        // Back up: the very first move must already move the cursor.
        relative_move(&mut win, &mut track, 0, -20, ms(10));
        assert_eq!(settle(&mut win), (500, 1059));
    }

    #[test]
    fn crossing_onto_the_taller_monitor_still_reaches_its_lower_part() {
        let t0 = Instant::now();
        let mut win = FakeWindows { clip: None, landed: (1910, 1000), queued: None };
        let mut track = PointerTrack::default();
        relative_move(&mut win, &mut track, 30, 0, t0);
        relative_move(&mut win, &mut track, 0, 300, t0 + Duration::from_millis(1));
        assert_eq!(settle(&mut win), (1940, 1300));
    }

    #[test]
    fn a_clipped_cursor_turns_around_at_the_clip_edge_at_once() {
        let t0 = Instant::now();
        let ms = |n| t0 + Duration::from_millis(n);
        // A game clipped the cursor to a 800x600 window at (100,100).
        let clip = Some(Desk { x: 100, y: 100, w: 800, h: 600 });
        let mut win = FakeWindows { clip, landed: (880, 400), queued: None };
        let mut track = PointerTrack::default();
        for i in 0..10 {
            relative_move(&mut win, &mut track, 25, 0, ms(i));
        }
        relative_move(&mut win, &mut track, -10, 0, ms(10));
        assert_eq!(settle(&mut win), (889, 400));
    }

    #[test]
    fn reachable_keeps_targets_windows_would_keep() {
        let near = |p| nearest_monitor(&MIXED, p);
        assert_eq!(reachable((10, 10), near, None), (10, 10));
        assert_eq!(reachable((3000, 1400), near, None), (3000, 1400));
        assert_eq!(reachable((500, 1300), near, None), (500, 1079));
        // Closer to the tall monitor's left edge than the short one's bottom: onto the tall one.
        assert_eq!(reachable((1915, 1400), near, None), (1920, 1400));
        assert_eq!(reachable((5, 5), |_| None, None), (5, 5));
        assert_eq!(nearest_monitor(&[], (0, 0)), None);
    }

    #[test]
    fn in_flight_history_stays_bounded() {
        let t0 = Instant::now();
        let mut track = PointerTrack::default();
        for i in 0..200 {
            let reading = (0, 0);
            let base = track.base(reading, t0);
            track.placed(reading, (base.0 + 1, 0), t0);
            assert!(track.in_flight.len() <= PointerTrack::MAX_IN_FLIGHT);
            assert_eq!(base.0, i);
        }
    }
}
