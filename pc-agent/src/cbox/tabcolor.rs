//! The colour the user gave a chat's kitty tab (Alt+C on the PC), as his AGS bar shows it, so the phone can
//! show the same one. Read only, from the files the bar itself reads:
//!
//! - `/tmp/ags-state.json`: `{"kitty": {"k<tab id>": {"color": "#rrggbb"}}}` (`hypr/accent.sh`);
//! - `/tmp/kitty-tabs.json`: `[{"id": <tab>, "windowId": <active window>, "windowIds": [<all>]}]`
//!   (`kitty/tab_watcher.py`; `windowIds` is absent until kitty restarted with the newer watcher).
//!
//! A chat's kitty window is the `KITTY_WINDOW_ID` in the environment of the tmux client showing its
//! session: an exact id, never a title. Any doubt (no client, no entry, an odd colour) = no colour.

use std::collections::HashMap;
use std::io::Read;
use std::path::{Path, PathBuf};

use serde_json::Value;

/// Neither file is ever near this big.
const MAX_FILE: u64 = 1024 * 1024;

/// tmux client pid -> its kitty window id.
type WindowOf = Box<dyn Fn(u32) -> Option<u64> + Send + Sync>;

pub struct TabColors {
    state: PathBuf,
    tabs: PathBuf,
    window_of: WindowOf,
}

impl TabColors {
    pub fn new(state: PathBuf, tabs: PathBuf, window_of: WindowOf) -> Self {
        TabColors { state, tabs, window_of }
    }

    /// The files and process environments of this machine.
    pub fn system() -> Self {
        TabColors::new("/tmp/ags-state.json".into(), "/tmp/kitty-tabs.json".into(), Box::new(kitty_window_of))
    }

    /// Colours by kitty window id, read now. Empty = no tab has one.
    pub fn by_window(&self) -> HashMap<u64, String> {
        let Some(state) = read_json(&self.state) else { return HashMap::new() };
        let colored: HashMap<u64, String> = state["kitty"]
            .as_object()
            .into_iter()
            .flatten()
            .filter_map(|(cell, v)| Some((cell.strip_prefix('k')?.parse().ok()?, hex(v["color"].as_str()?)?)))
            .collect();
        if colored.is_empty() {
            return HashMap::new();
        }
        let tabs = read_json(&self.tabs).unwrap_or_default();
        let mut out = HashMap::new();
        for tab in tabs.as_array().into_iter().flatten() {
            let Some(color) = tab["id"].as_u64().and_then(|id| colored.get(&id)) else { continue };
            let all = tab["windowIds"].as_array().into_iter().flatten().filter_map(Value::as_u64);
            for window in all.chain(tab["windowId"].as_u64()) {
                out.insert(window, color.clone());
            }
        }
        out
    }

    pub fn window_of(&self, client_pid: u32) -> Option<u64> {
        (self.window_of)(client_pid)
    }
}

/// `#rrggbb`, lower case; anything else is no colour.
fn hex(s: &str) -> Option<String> {
    let digits = s.strip_prefix('#')?;
    (digits.len() == 6 && digits.bytes().all(|b| b.is_ascii_hexdigit())).then(|| s.to_ascii_lowercase())
}

fn read_json(path: &Path) -> Option<Value> {
    let mut raw = Vec::new();
    std::fs::File::open(path).ok()?.take(MAX_FILE).read_to_end(&mut raw).ok()?;
    serde_json::from_slice(&raw).ok()
}

fn window_in(environ: &[u8]) -> Option<u64> {
    let value = environ.split(|b| *b == 0).find_map(|kv| kv.strip_prefix(b"KITTY_WINDOW_ID="))?;
    std::str::from_utf8(value).ok()?.parse().ok()
}

fn kitty_window_of(pid: u32) -> Option<u64> {
    window_in(&std::fs::read(format!("/proc/{pid}/environ")).ok()?)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn colors(state: &str, tabs: &str) -> HashMap<u64, String> {
        let dir = tempfile::tempdir().unwrap();
        let (s, t) = (dir.path().join("state.json"), dir.path().join("tabs.json"));
        std::fs::write(&s, state).unwrap();
        std::fs::write(&t, tabs).unwrap();
        TabColors::new(s, t, Box::new(|_| None)).by_window()
    }

    #[test]
    fn a_window_gets_its_own_tabs_color() {
        let state = r##"{"workspaces":{"35":{"color":"#000000"}},"firefox":{"f35":{"color":"#111111"}},
            "kitty":{"k35":{"color":"#EB6F92"},"k40":{"color":"#9ccfd8"},"k41":{"color":null,"name":"logs"},"k99":{"color":"#c4a7e7"}}}"##;
        let tabs = r#"[{"id":35,"windowId":37},{"id":40,"windowId":42,"windowIds":[42,50]},{"id":41,"windowId":43},{"id":44,"windowId":46}]"#;
        let want: HashMap<u64, String> = [(37, "#eb6f92"), (42, "#9ccfd8"), (50, "#9ccfd8")].map(|(w, c)| (w, c.to_string())).into();
        assert_eq!(colors(state, tabs), want);
    }

    #[test]
    fn odd_files_and_colors_are_no_color() {
        let tabs = r#"[{"id":1,"windowId":2}]"#;
        for state in ["", "[]", "{", r#"{"kitty":[]}"#, r#"{"kitty":{"k1":{"color":"red"}}}"#, r##"{"kitty":{"k1":{"color":"#12345"}}}"##, r##"{"kitty":{"k1":{"color":"#12345g"}}}"##, r##"{"kitty":{"1":{"color":"#123456"}}}"##] {
            assert!(colors(state, tabs).is_empty(), "{state}");
        }
        for tabs in ["", "{}", r#"[{"id":"1","windowId":2}]"#, r#"[{"id":1}]"#] {
            assert!(colors(r##"{"kitty":{"k1":{"color":"#123456"}}}"##, tabs).is_empty(), "{tabs}");
        }
        let none = TabColors::new("/nonexistent/a".into(), "/nonexistent/b".into(), Box::new(|_| None));
        assert!(none.by_window().is_empty());
    }

    #[test]
    fn the_window_id_comes_from_the_clients_environment() {
        assert_eq!(window_in(b"A=1\0KITTY_WINDOW_ID=46\0KITTY_PID=9\0"), Some(46));
        assert_eq!(window_in(b"XKITTY_WINDOW_ID=46\0"), None);
        assert_eq!(window_in(b"KITTY_WINDOW_ID=\0"), None);
    }
}
