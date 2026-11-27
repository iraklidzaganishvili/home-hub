//! `/api/health` additive fields (1.9.2): `machine` and `features`, so the app can tell the user's PC
//! (`pc`) from the laptop agent (`laptop`, see `laptop.rs`). Old apps ignore both.

/// `machine` of the Windows agent on the user's PC.
pub const PC: &str = "pc";

/// What pc's agent serves, given what started: Claude box (+ computer sessions), consoles,
/// and the always-on screen/input/video/power/browse/sysinfo routes; `/api/files` is off in test mode.
pub fn comp_features(cbox: bool, computer: bool, term: bool, test_mode: bool) -> Vec<&'static str> {
    let mut out = Vec::new();
    if cbox {
        out.push("cbox");
    }
    if cbox && computer {
        out.push("computer");
    }
    out.extend(["screen", "input", "video", "power", "browse", "sysinfo"]);
    if !test_mode {
        out.push("files");
    }
    if term {
        out.push("term");
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn comp_features_follow_what_started() {
        assert_eq!(comp_features(true, true, true, false), ["cbox", "computer", "screen", "input", "video", "power", "browse", "sysinfo", "files", "term"]);
        let off = comp_features(false, true, false, true);
        assert!(!off.contains(&"cbox") && !off.contains(&"computer") && !off.contains(&"files") && !off.contains(&"term"), "{off:?}");
        assert!(off.contains(&"screen"));
    }
}
