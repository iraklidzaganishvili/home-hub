//! Claude box wire types (spec "Transcript -> messages", "Sub-agent tree", "Prompts and menus").
//!
//! Field names match web-app's C2Message / Node / Prompt JSON exactly, so the same golden fixtures
//! pass on both sides and the phone renders either backend unchanged.

use serde::{Deserialize, Serialize};
use serde_json::Value;

/// One conversation message (C2Message field names).
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct Message {
    pub id: String,
    #[serde(rename = "chatId")]
    pub chat_id: String,
    pub seq: u64,
    /// "user" | "assistant"
    pub role: String,
    pub text: String,
    /// Assistant only (1.9.2): Claude's separate text entries in this reply, cleaned like `text`,
    /// blank ones dropped; sent only when there are 2+ and `parts.join("\n\n") == text` (else
    /// empty and left out of the JSON, and the app shows `text` as one block).
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub parts: Vec<String>,
    /// "done" | "streaming" | "stopped" | "error"
    pub status: String,
    pub activity: Vec<String>,
    /// Attachment dicts returned by [`crate::cbox::transcript::SendFiles`] (must carry "id").
    pub attachments: Vec<Value>,
    /// Unix seconds (always a float on the wire).
    pub created: f64,
    pub model: Option<String>,
    pub error: Option<String>,
    /// Tree nodes launched from this turn (filled by the session layer).
    pub agents: Vec<Value>,
    pub sites: Vec<Value>,
    /// Assistant only (plan 3.1): the reply in the order it ran: text, tool, thinking, note,
    /// compacted, recap and elided blocks.
    /// Bounded per message; left out of the JSON when empty, so old app builds see no change.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub blocks: Vec<Value>,
    /// Assistant only (plan 3.5): how long the turn took (Claude Code's `turn_duration`), once over.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub worked_secs: Option<u64>,
}

/// Raw markers seen while reading a transcript (`TranscriptReader::events`).
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum Event {
    Title {
        title: String,
        /// "ai" | "custom"
        source: String,
    },
    ContinuedIn {
        sid: String,
        ts: f64,
    },
    TurnEnd {
        id: String,
        ts: f64,
    },
    Interrupted {
        id: Option<String>,
        ts: f64,
    },
    User {
        id: String,
        ts: f64,
    },
    /// Either `error` (an API error entry) or `stop_reason` (possibly null) is present, never both.
    Assistant {
        id: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        error: Option<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        stop_reason: Option<Value>,
        ts: f64,
    },
    /// A `[[site:/abs]]` line for the caller to publish.
    Site {
        id: String,
        path: String,
    },
}

impl Event {
    pub fn kind(&self) -> &'static str {
        match self {
            Event::Title { .. } => "title",
            Event::ContinuedIn { .. } => "continued_in",
            Event::TurnEnd { .. } => "turn_end",
            Event::Interrupted { .. } => "interrupted",
            Event::User { .. } => "user",
            Event::Assistant { .. } => "assistant",
            Event::Site { .. } => "site",
        }
    }
}

/// One node of the live sub-agent tree.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct Node {
    pub id: String,
    /// None = the session itself.
    pub parent: Option<String>,
    /// "claude" | "codex" | "agy"
    pub ai: String,
    #[serde(rename = "type")]
    pub kind: String,
    pub label: String,
    pub model: Option<String>,
    pub effort: Option<String>,
    /// "running" | "done" | "failed" | "stopped"
    pub state: String,
    /// Unix seconds. The phone ticks running nodes from this; the server never sends an elapsed value.
    pub started: f64,
    pub ended: Option<f64>,
    pub tokens: Option<i64>,
    /// Context window size, only when it is known for sure (a `[1m]` model id); else left out.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub context_window: Option<i64>,
    /// Message id of the turn that launched it (top-level ancestor's turn).
    pub turn: Option<String>,
    /// Ledger STATUS word once the node has ended.
    pub badge: Option<String>,
}

/// A Claude Code prompt/menu parsed from the terminal screen.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct Prompt {
    /// "permission" | "question" | "menu" | "trust" | "unknown"
    pub kind: String,
    pub title: String,
    pub lines: Vec<String>,
    pub options: Vec<PromptOption>,
    /// The dialog box's body as on screen (e.g. the whole command a permission dialog asks about),
    /// bounded; empty when there is no box.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub body: Vec<String>,
    /// The body is incomplete: the dialog's top is off screen (taller than the terminal) or it was
    /// cut to the bound. The phone then points at the terminal for the rest.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub clipped: bool,
    /// Claude Code's `/model` list, whose digit and Enter also save the pick as the default for
    /// every new session. A choice from the phone presses `s` there instead: this chat only.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub session_only: bool,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct PromptOption {
    pub key: String,
    pub label: String,
    /// Full key sequence that chooses it (inside the keys allowlist).
    pub keys: Vec<String>,
    /// The cursor is on it.
    pub selected: bool,
}

// ---- small helpers shared by the pure cbox modules (Python semantics they port) ----

/// Python truthiness of a JSON value (`if value:`).
pub fn truthy(v: Option<&Value>) -> bool {
    match v {
        None | Some(Value::Null) => false,
        Some(Value::Bool(b)) => *b,
        Some(Value::Number(n)) => n.as_f64().is_some_and(|f| f != 0.0),
        Some(Value::String(s)) => !s.is_empty(),
        Some(Value::Array(a)) => !a.is_empty(),
        Some(Value::Object(o)) => !o.is_empty(),
    }
}

/// `str(value or "")`: the value as text when truthy, else "". Non-strings use their JSON text
/// (Python would print its repr; only the odd malformed entry differs).
pub fn text_or_empty(v: Option<&Value>) -> String {
    if !truthy(v) {
        return String::new();
    }
    match v {
        Some(Value::String(s)) => s.clone(),
        Some(Value::Bool(true)) => "True".into(),
        Some(other) => other.to_string(),
        None => String::new(),
    }
}

/// A truthy string value (`x.get(k) or None` where only strings make sense).
pub fn str_truthy<'a>(v: Option<&'a Value>) -> Option<&'a str> {
    match v {
        Some(Value::String(s)) if !s.is_empty() => Some(s.as_str()),
        _ => None,
    }
}

/// Python `str.split()` + `" ".join(...)`.
pub fn collapse_ws(text: &str) -> String {
    text.split_whitespace().collect::<Vec<_>>().join(" ")
}

/// Last path component, accepting both `/` and `\` (transcripts from Windows read anywhere),
/// like `Path(p).name`: trailing separators are ignored and a bare drive (`C:`) has no name.
pub fn basename(path: &str) -> String {
    let trimmed = path.trim_end_matches(['/', '\\']);
    let last = trimmed.rsplit(['/', '\\']).next().unwrap_or("");
    let bytes = last.as_bytes();
    if bytes.len() >= 2 && bytes[1] == b':' && bytes[0].is_ascii_alphabetic() && !trimmed.contains(['/', '\\']) {
        return last[2..].to_string();
    }
    last.to_string()
}

fn days_from_civil(y: i64, m: i64, d: i64) -> i64 {
    let y = if m <= 2 { y - 1 } else { y };
    let era = (if y >= 0 { y } else { y - 399 }) / 400;
    let yoe = y - era * 400;
    let mp = (m + 9) % 12;
    let doy = (153 * mp + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

fn digits(s: &[u8], n: usize) -> Option<i64> {
    if s.len() < n || !s[..n].iter().all(u8::is_ascii_digit) {
        return None;
    }
    Some(s[..n].iter().fold(0i64, |acc, b| acc * 10 + i64::from(b - b'0')))
}

/// `datetime.fromisoformat(s.replace("Z", "+00:00")).timestamp()` for the forms Claude Code writes:
/// `YYYY-MM-DD[(T| )HH[:MM[:SS[.f+]]]][Z|±HH[:MM]]`. A missing offset is taken as UTC (Python would
/// use local time; transcripts always carry `Z`). Computed from integer microseconds, so the float
/// equals Python's to the last bit.
pub fn iso_ts(s: &str) -> Option<f64> {
    let b = s.as_bytes();
    let year = digits(b, 4)?;
    if b.get(4) != Some(&b'-') || b.get(7) != Some(&b'-') {
        return None;
    }
    let month = digits(&b[5..], 2)?;
    let day = digits(b.get(8..)?, 2)?;
    if !(1..=12).contains(&month) || day < 1 {
        return None;
    }
    let leap = (year % 4 == 0 && year % 100 != 0) || year % 400 == 0;
    let mdays = [31, if leap { 29 } else { 28 }, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31][(month - 1) as usize];
    if day > mdays {
        return None;
    }
    let mut i = 10;
    let (mut hh, mut mm, mut ss, mut us) = (0i64, 0i64, 0i64, 0i64);
    let mut offset = 0i64;
    if i < b.len() {
        if b[i] != b'T' && b[i] != b' ' {
            return None;
        }
        i += 1;
        hh = digits(&b[i..], 2)?;
        i += 2;
        if b.get(i) == Some(&b':') {
            mm = digits(&b[i + 1..], 2)?;
            i += 3;
            if b.get(i) == Some(&b':') {
                ss = digits(&b[i + 1..], 2)?;
                i += 3;
                if matches!(b.get(i), Some(b'.') | Some(b',')) {
                    i += 1;
                    let start = i;
                    while i < b.len() && b[i].is_ascii_digit() {
                        i += 1;
                    }
                    if i == start {
                        return None;
                    }
                    let frac = &s[start..i.min(start + 6)];
                    us = frac.parse::<i64>().ok()? * 10i64.pow((6 - frac.len()) as u32);
                }
            }
        }
        if hh > 23 || mm > 59 || ss > 59 {
            return None;
        }
        match b.get(i) {
            None => {}
            Some(b'Z') if i + 1 == b.len() => {}
            Some(&sign @ (b'+' | b'-')) => {
                let rest = &b[i + 1..];
                let oh = digits(rest, 2)?;
                let om = match rest.len() {
                    2 => 0,
                    5 if rest[2] == b':' => digits(&rest[3..], 2)?,
                    4 => digits(&rest[2..], 2)?,
                    _ => return None,
                };
                if oh > 23 || om > 59 {
                    return None;
                }
                offset = (oh * 3600 + om * 60) * if sign == b'-' { -1 } else { 1 };
            }
            _ => return None,
        }
    }
    let secs = days_from_civil(year, month, day) * 86_400 + hh * 3600 + mm * 60 + ss - offset;
    Some((secs * 1_000_000 + us) as f64 / 1e6)
}
