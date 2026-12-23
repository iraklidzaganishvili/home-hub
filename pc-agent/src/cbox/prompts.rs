//! Parse a Claude Code prompt/menu out of a captured terminal screen (pure, no I/O).
//!
//! Rust port of web-app's `the Python prototype's cbox/prompts.py`; same pane fixtures (`tests/fixtures/cbox/panes/`).
//!
//! Prompt (wire, spec "Prompts and menus"):
//!     `{kind: "permission"|"question"|"menu"|"trust"|"unknown", title, lines: [str], options: [{key, label}]}`
//! Each option also carries `keys` (the full key sequence to choose it, already inside the keys
//! allowlist) and `selected` (the cursor is on it). Numbered options are chosen with their digit;
//! unnumbered ones (the trust dialog) with Up/Down moves from the cursor and Enter.

use super::model::{Prompt, PromptOption};

const MAX_LINES: usize = 20;
/// Non-empty lines considered at the bottom of the pane.
const TAIL: usize = 40;
/// The footer must be among the last N non-empty lines.
const FOOTER_WINDOW: usize = 6;
/// Options must start within N lines above the footer.
const OPTION_WINDOW: usize = 30;

const SEP_CHARS: [char; 7] = ['─', '━', '╌', '┄', '┈', '═', '-'];
const FOOTERS: [&str; 9] = [
    "esc to cancel",
    "esc to exit",
    "esc to go back",
    "enter to select",
    "enter to confirm",
    "enter to continue",
    "↑/↓ to navigate",
    "ctrl+g to edit",
    "tab to amend",
];
const TRUST: [&str; 3] = ["trust this folder", "trust the files in this folder", "quick safety check"];
const QUESTION_LABELS: [&str; 3] = ["type something.", "chat about this", "type something"];

/// Remove CSI, OSC and two-character escape sequences.
pub fn strip_ansi(text: &str) -> String {
    let chars: Vec<char> = text.chars().collect();
    let mut out = String::with_capacity(text.len());
    let mut i = 0;
    while i < chars.len() {
        if chars[i] == '\x1b' {
            if let Some(len) = escape_len(&chars[i..]) {
                i += len;
                continue;
            }
        }
        out.push(chars[i]);
        i += 1;
    }
    out
}

/// Length of the escape sequence at the start of `s` (which begins with ESC), if any.
fn escape_len(s: &[char]) -> Option<usize> {
    let next = *s.get(1)?;
    if next == '[' {
        // \x1b\[[0-?]*[ -/]*[@-~]
        let mut j = 2;
        while s.get(j).is_some_and(|c| ('0'..='?').contains(c)) {
            j += 1;
        }
        while s.get(j).is_some_and(|c| (' '..='/').contains(c)) {
            j += 1;
        }
        if s.get(j).is_some_and(|c| ('@'..='~').contains(c)) {
            return Some(j + 1);
        }
        return None; // '[' is not in the two-character set below
    }
    if next == ']' {
        // \x1b\][^\x07\x1b]*(?:\x07|\x1b\\)
        let mut j = 2;
        while s.get(j).is_some_and(|c| *c != '\x07' && *c != '\x1b') {
            j += 1;
        }
        match s.get(j) {
            Some('\x07') => return Some(j + 1),
            Some('\x1b') if s.get(j + 1) == Some(&'\\') => return Some(j + 2),
            _ => {}
        }
    }
    // \x1b[@-Z\\-_]
    (('@'..='Z').contains(&next) || ('\\'..='_').contains(&next)).then_some(2)
}

/// `str.splitlines()` (all of Python's line boundaries).
fn splitlines(text: &str) -> Vec<&str> {
    let mut out = Vec::new();
    let mut start = 0;
    let mut iter = text.char_indices().peekable();
    while let Some((i, c)) = iter.next() {
        if matches!(c, '\n' | '\r' | '\x0b' | '\x0c' | '\x1c' | '\x1d' | '\x1e' | '\u{85}' | '\u{2028}' | '\u{2029}') {
            out.push(&text[start..i]);
            let mut end = i + c.len_utf8();
            if c == '\r' && iter.peek().is_some_and(|(_, n)| *n == '\n') {
                iter.next();
                end += 1;
            }
            start = end;
        }
    }
    if start < text.len() {
        out.push(&text[start..]);
    }
    out
}

/// `^\s*[─━╌┄┈═\-]{8,}.*[─━╌┄┈═\-]\s*$`
/// Also a solid rule with a title (`──── name ─`) however few its dashes (a long session name
/// at a narrow width leaves only a couple).
fn is_separator(line: &str) -> bool {
    let u: Vec<char> = line.trim().chars().collect();
    let lead = u.iter().take_while(|c| SEP_CHARS.contains(c)).count();
    (lead >= 8 && u.len() >= 9 && u.last().is_some_and(|c| SEP_CHARS.contains(c))) || titled_rule(line.trim())
}

/// `^[─━═]{2,} <title> [─━═]+$`: a solid rule carrying a title (Claude draws the session name
/// into the rule under its input box or dialog). The title has no rule characters.
fn titled_rule(line: &str) -> bool {
    let chars: Vec<char> = line.trim_end().chars().collect();
    let lead = chars.iter().take_while(|c| solid(c)).count();
    let trail = chars.iter().rev().take_while(|c| solid(c)).count();
    if lead < 2 || trail < 1 || lead + trail + 3 > chars.len() {
        return false;
    }
    let mid = &chars[lead..chars.len() - trail];
    mid.first() == Some(&' ') && mid.last() == Some(&' ') && mid.len() <= 64
        && !mid.iter().any(|c| SEP_CHARS.contains(c) && *c != '-')
        && mid.iter().any(|c| !c.is_whitespace())
}

/// A row under the input box's bottom rule that means it is no idle input box: a dialog footer
/// (not the multi-line draft hint) or a rule. s193: Claude indents its status line 2 cells, and a
/// statusline script may centre its text between rule characters (`  ──────── Opus | … ─────`);
/// such an indented row with text in it is a status row, not a rule (a bare indented rule or a
/// column-0 one still blocks).
fn below_box_blocks(line: &str) -> bool {
    if is_footer(line) && !draft_hint(line) {
        return true;
    }
    if !is_separator(line) {
        return false;
    }
    let status_row = line.starts_with("  ") && line.trim().chars().any(|c| !c.is_whitespace() && !SEP_CHARS.contains(&c));
    !status_row
}

/// The hint Claude shows under its input box while a multi-line draft is in it.
fn draft_hint(line: &str) -> bool {
    let low = line.trim().to_lowercase();
    low.starts_with("ctrl+g to edit") && !low.contains("esc to") && !low.contains("enter to")
}

fn is_footer(line: &str) -> bool {
    let low = line.to_lowercase();
    FOOTERS.iter().any(|f| low.contains(f))
}

/// `rows` (a footer row and the rows under it) read as one wrapped footer: joined, every
/// `·`-separated part is a short `<key> to <action>` phrase ("Esc to cancel", "ctrl+e to explain").
fn footer_continues(rows: &[String]) -> bool {
    if rows.len() < 2 || rows[1..].iter().any(|r| !r.starts_with([' ', '\u{a0}']) && !r.trim_start().starts_with(char::is_lowercase)) {
        return false;
    }
    let joined = rows.iter().map(|r| r.trim()).collect::<Vec<_>>().join(" ");
    joined.split('·').all(|part| {
        let words: Vec<&str> = part.split_whitespace().collect();
        (3..=7).contains(&words.len()) && words[1].eq_ignore_ascii_case("to") && part.trim().chars().count() <= 48
    })
}

/// `^\s*(❯|>)?\s*(\d)\.\s+(\S.*?)\s*$` -> (number, label, selected).
fn numbered(line: &str) -> Option<(u32, String, bool)> {
    let s = line.trim_start();
    let (selected, s) = match s.strip_prefix('❯').or_else(|| s.strip_prefix('>')) {
        Some(rest) => (true, rest.trim_start()),
        None => (false, s),
    };
    let mut chars = s.chars();
    let digit = chars.next()?.to_digit(10)?;
    let rest = chars.as_str().strip_prefix('.')?;
    let label = rest.trim_start();
    if label.len() == rest.len() || label.is_empty() {
        return None;
    }
    Some((digit, label.trim_end().to_string(), selected))
}

/// `^(\s*)(❯|>)\s+(\S.*?)\s*$` -> (label column in chars, label).
fn cursor(line: &str) -> Option<(usize, String)> {
    let s = line.trim_start();
    let lead = line.len() - s.len();
    let rest = s.strip_prefix('❯').or_else(|| s.strip_prefix('>'))?;
    let label = rest.trim_start();
    if label.len() == rest.len() || label.is_empty() {
        return None;
    }
    let column = line[..lead + (s.len() - rest.len()) + (rest.len() - label.len())].chars().count();
    Some((column, label.trim_end().to_string()))
}

/// Walk up from the footer collecting a 1..N run of numbered options: (index, number, label, selected).
fn numbered_run(block: &[String]) -> Vec<(usize, u32, String, bool)> {
    let mut found = Vec::new();
    let mut expected: Option<u32> = None;
    for index in (block.len().saturating_sub(OPTION_WINDOW)..block.len()).rev() {
        let Some((number, label, selected)) = numbered(&block[index]) else { continue };
        if expected.is_some_and(|e| e != number) {
            break;
        }
        found.push((index, number, label, selected));
        if number == 1 {
            found.reverse();
            return found;
        }
        if number == 0 {
            break;
        }
        expected = Some(number - 1);
    }
    Vec::new()
}

/// A folded group in a numbered menu (`▸   More models`, `▾` once open): (label, selected).
fn fold_row(line: &str) -> Option<(String, bool)> {
    let s = line.trim();
    let (selected, s) = match s.strip_prefix('❯').or_else(|| s.strip_prefix('>')) {
        Some(rest) => (true, rest.trim_start()),
        None => (false, s),
    };
    let name = s.strip_prefix('▸').or_else(|| s.strip_prefix('▾'))?.trim();
    (!name.is_empty()).then(|| (format!("{} {name}", &s[..'▸'.len_utf8()]), selected))
}

/// The options around the `❯` cursor that share its label column: (index, label, selected).
fn unnumbered(block: &[String]) -> Vec<(usize, String, bool)> {
    let low = if block.len() > OPTION_WINDOW { block.len() - OPTION_WINDOW } else { 0 };
    let Some((index, (column, label))) = (low..block.len()).rev().find_map(|i| cursor(&block[i]).map(|c| (i, c))) else {
        return Vec::new();
    };
    if numbered(&block[index]).is_some() {
        return Vec::new(); // a numbered run that failed the 1..N check is not a plain menu
    }
    let label_at = |line: &str| -> Option<String> {
        let chars: Vec<char> = line.chars().collect();
        if chars.len() <= column || chars[column] == ' ' || !chars[..column].iter().collect::<String>().trim().is_empty() {
            return None;
        }
        let l = chars[column..].iter().collect::<String>().trim().to_string();
        (!l.is_empty()).then_some(l)
    };
    let mut options = vec![(index, label, true)];
    let mut up = index;
    while up > 0 {
        let Some(l) = label_at(&block[up - 1]) else { break };
        options.insert(0, (up - 1, l, false));
        up -= 1;
    }
    let mut down = index + 1;
    while down < block.len() {
        let Some(l) = label_at(&block[down]) else { break };
        options.push((down, l, false));
        down += 1;
    }
    if options.len() >= 2 { options } else { Vec::new() }
}

fn title_above(block: &[String], first: usize) -> String {
    block[..first].iter().rev().map(|l| l.trim()).find(|t| !t.is_empty()).unwrap_or("").to_string()
}

fn unknown(lines: Vec<String>) -> Prompt {
    Prompt { kind: "unknown".into(), title: String::new(), lines, options: Vec::new(), body: Vec::new(), clipped: false, session_only: false }
}

fn last_n(v: &[String], n: usize) -> Vec<String> {
    v[v.len().saturating_sub(n)..].to_vec()
}

/// A Prompt when the pane's bottom shows a prompt/menu, else None.
///
/// `force` (a Notification hook said Claude is waiting) turns "nothing recognised" into an
/// `unknown` prompt carrying the last lines, so the phone can still show the card and the terminal
/// button.
/// This is web-app's parser as is (the golden tests compare it); the agent uses [`parse_dialog`]
/// and [`classify`], which also know Claude's input box.
#[allow(dead_code)]
pub fn parse_prompt(pane: Option<&str>, force: bool) -> Option<Prompt> {
    parse_rows(&rows(pane.unwrap_or("")), force).map(|(mut p, _)| {
        p.body.clear(); // web-app's wire form has no body
        p.clipped = false;
        p
    })
}

/// Lines of a dialog body sent to the phone (the identity always uses all of it).
const BODY_MAX: usize = 120;
/// Bounds of [`full_body`] (the scrollable card of a clipped dialog): lines, chars a line.
pub const FULL_BODY_MAX: usize = 2000;
pub const FULL_LINE_MAX: usize = 2000;

/// The whole body of a `clipped` dialog (what is on screen of it, not cut to [`BODY_MAX`] lines of
/// 400 chars), bounded at [`FULL_BODY_MAX`] lines of [`FULL_LINE_MAX`] chars, read back from its
/// identity (see `ident`: the identity always holds the whole body). None when not clipped (the
/// card's `body` is already whole). The phone shows it in a scrollable card (1.9.0: an
/// unanswerable-looking dialog never sends the phone to the raw terminal).
pub fn full_body(p: &Prompt, ident: &str) -> Option<Vec<String>> {
    if !p.clipped {
        return None;
    }
    let head = ident.split('\u{1d}').next().unwrap_or_default();
    Some(head.split('\u{1e}').skip(1).take(FULL_BODY_MAX).map(|l| l.chars().take(FULL_LINE_MAX).collect()).collect())
}

/// The last [`MAX_LINES`] non-empty rows of a screen (right-trimmed): the snapshot a card shows
/// when the screen is not a dialog the parser knows.
pub fn screen_lines(pane: &str) -> Vec<String> {
    let lines: Vec<String> = rows(pane).iter().filter(|l| !l.trim().is_empty()).map(|l| l.trim_end().to_string()).collect();
    last_n(&lines, MAX_LINES)
}

/// The dialog box body above its first option (raw row `ridx`): every row from below the box's
/// top border, verbatim (nothing trimmed inside the box: significant spaces in a command count;
/// the command between the dashed rules is kept whole, separator-like and `Tip:` lines included).
/// Only a `Tip:` line in the box header (before the first dashed rule, or the first two rows
/// without one) is dropped: Claude rotates it. The top border is the last full-width solid rule
/// above the options ([`full_rules`]: column 0, screen-wide; text inside a box is indented, so a
/// rule-looking command line is never taken for it). Without one the dialog is taller than the
/// screen: everything visible above the options is the body, and it is `clipped`. Returns (body,
/// clipped, first row of the box).
fn dialog_body(raw: &[String], ridx: usize) -> (Vec<String>, bool, usize) {
    let rules = full_rules(raw);
    let top = (0..ridx).rev().find(|i| rules.contains(i) || eighth_rule(&raw[*i]));
    let (start, clipped) = match top {
        Some(t) => (t + 1, false),
        None => (0, true),
    };
    let region = &raw[start..ridx];
    let first_rule = region.iter().position(|l| is_separator(l) && !is_border(l));
    let header_end = if clipped { 0 } else { first_rule.unwrap_or(2.min(region.len())) };
    let mut body: Vec<String> = region
        .iter()
        .enumerate()
        .filter(|(i, l)| !(*i < header_end && l.trim_start().to_lowercase().starts_with("tip:")))
        .map(|(_, l)| l.to_string())
        .collect();
    while body.first().is_some_and(|l| l.trim().is_empty()) {
        body.remove(0);
    }
    while body.last().is_some_and(|l| l.trim().is_empty()) {
        body.pop();
    }
    (body, clipped, top.unwrap_or(0))
}

/// The top edge Claude Code draws over a menu since about 2.1.350 (`/model`): a row of nothing but
/// `▔` from column 0. A dialog's own text is indented, so it is never one.
fn eighth_rule(line: &str) -> bool {
    let l = line.trim_end();
    l.chars().count() >= 20 && l.chars().all(|c| c == '▔')
}

/// A solid box border (`─━═`); the dashed rules inside a dialog (`╌┄┈-`) are not borders.
fn is_border(line: &str) -> bool {
    is_separator(line) && line.trim().chars().any(|c| matches!(c, '─' | '━' | '═'))
}

fn solid(c: &char) -> bool {
    matches!(c, '─' | '━' | '═')
}

/// A solid rule that starts at column 0: at least 8 rule characters first, a rule character
/// last, mostly rule characters (the input box's top rule may carry a title: `──── name ─`).
fn column0_rule(line: &str) -> bool {
    if titled_rule(line) {
        return true; // `──── name ─` at any width (its dash count depends on the name and width)
    }
    let chars: Vec<char> = line.trim_end().chars().collect();
    let lead = chars.iter().take_while(|c| solid(c)).count();
    let total = chars.iter().filter(|c| solid(c)).count();
    lead >= 8 && chars.len() >= 20 && chars.last().is_some_and(solid) && total * 10 >= chars.len() * 6
}

/// Rows that are full-width solid rules: column-0 rules as wide as the widest one on screen (the
/// screen width; Claude draws its box borders and the input box rules across the whole screen).
fn full_rules(raw: &[String]) -> Vec<usize> {
    let width = |l: &String| l.trim_end().chars().count();
    let widest = raw.iter().filter(|l| column0_rule(l)).map(width).max().unwrap_or(0);
    (0..raw.len()).filter(|i| column0_rule(&raw[*i]) && width(&raw[*i]) + 1 >= widest).collect()
}

/// Claude's input box at the bottom of the screen: the last two full-width rules, the first row
/// between them starting with the prompt character at column 0 (`❯`, `>`, or `!` in bash mode),
/// and only status rows below the second rule (no dialog footer there). While it is on screen no
/// dialog is open (Claude draws a dialog in its place). The text typed into it is returned
/// (prompt character and continuation indent removed; bash mode's `!` kept). `ambiguous`: the box's content would
/// also read as a whole dialog (a numbered run from `1.` on its first row plus a dialog footer).
pub struct InputBox {
    pub text: String,
    pub ambiguous: bool,
}

fn input_box(raw: &[String]) -> Option<InputBox> {
    let rules = full_rules(raw);
    let (&r2, rest) = rules.split_last()?;
    let &r1 = rest.last()?;
    // Below the box only status rows: never a dialog footer or rule (the multi-line draft hint
    // "ctrl+g to edit in Notepad" is Claude's own status row, not a footer).
    if r1 + 1 >= r2 || raw[r2 + 1..].iter().any(|l| below_box_blocks(l)) {
        return None;
    }
    let first = &raw[r1 + 1];
    // Bash mode (`!` prompt): the `!` is part of what was typed (a message `!ls` shows as `! ls`),
    // so it stays in the text; an empty bash-mode box reads `!` (not empty: a pasted message
    // there would run as a shell command).
    let (bang, after) = match first.strip_prefix('❯').or_else(|| first.strip_prefix('>')) {
        Some(after) => (false, after),
        None => (true, first.strip_prefix('!')?),
    };
    if !(after.is_empty() || after.starts_with([' ', '\u{a0}'])) {
        return None;
    }
    let mut lines = vec![after.trim_start_matches([' ', '\u{a0}']).to_string()];
    for l in &raw[r1 + 2..r2] {
        lines.push(l.strip_prefix("  ").unwrap_or(l).to_string());
    }
    let ambiguous = numbered(first).is_some_and(|(n, _, _)| n == 1) && raw[r1 + 1..r2].iter().any(|l| is_footer(l));
    let text = lines.join("\n").trim_end().to_string();
    let text = if bang { format!("!{text}") } else { text };
    Some(InputBox { text, ambiguous })
}

/// fx-send2 (PC chats only; the phone engine keeps [`input_box`]): Claude's input box exactly as
/// on screen, for the PC sender's exact compare. Found as [`input_box`] finds it; nothing in it is
/// trimmed (`wezterm cli get-text` itself drops a row's trailing blanks).
#[derive(Debug)]
pub struct PcBox {
    /// The first row after its prompt character (the separator blank included).
    pub first: String,
    /// The rows below it inside the box, as on screen (continuation indent included).
    pub rest: Vec<String>,
    /// Bash mode (`!` prompt).
    pub bang: bool,
    /// The rows above the box's top rule, nearest first (Claude's status row is among them).
    pub above: Vec<String>,
}

pub fn pc_input_box(pane: &str) -> Option<PcBox> {
    let raw = rows(pane);
    let rules = full_rules(&raw);
    let (&r2, rest) = rules.split_last()?;
    let &r1 = rest.last()?;
    if r1 + 1 >= r2 || raw[r2 + 1..].iter().any(|l| below_box_blocks(l)) {
        return None;
    }
    let first = &raw[r1 + 1];
    let (bang, after) = match first.strip_prefix('❯').or_else(|| first.strip_prefix('>')) {
        Some(after) => (false, after),
        None => (true, first.strip_prefix('!')?),
    };
    if !(after.is_empty() || after.starts_with([' ', '\u{a0}'])) {
        return None;
    }
    Some(PcBox {
        first: after.to_string(),
        rest: raw[r1 + 2..r2].to_vec(),
        bang,
        above: raw[..r1].iter().rev().map(|l| l.trim_end().to_string()).collect(),
    })
}

/// Rows above the box searched for Claude's working row (blank and indented rows, e.g. its todo
/// list, may sit between them).
const PC_STATUS_ROWS: usize = 8;

/// fx-send2 F5 (PC chats only): the screen shows Claude's live working row: the first row above
/// the input box's top rule that is not blank or indented (transcript text under a `⏺` and the
/// todo list are indented) is a spinner row: a glyph that is no message bullet or prompt at the
/// left edge, a blank, a capitalised word ending in `…`, and `esc to interrupt` on the row. Text
/// in the box (the user's draft), a transcript row or a spinner row further up never counts.
pub fn pc_working_row(pane: &str) -> bool {
    let Some(b) = pc_input_box(pane) else { return false };
    let Some(row) = b.above.iter().take(PC_STATUS_ROWS).find(|r| !(r.trim().is_empty() || r.starts_with(char::is_whitespace))) else {
        return false;
    };
    let mut chars = row.chars();
    let Some(mark) = chars.next() else { return false };
    if mark.is_alphanumeric() || "⏺●>❯!│|_─-".contains(mark) {
        return false;
    }
    let Some(body) = chars.as_str().strip_prefix([' ', '\u{a0}']) else { return false };
    let word_end = body.find(|c: char| !(c.is_alphanumeric() || c == '\'' || c == '-')).unwrap_or(body.len());
    let capital = body.chars().next().is_some_and(char::is_uppercase);
    capital && (body[word_end..].starts_with('…') || body[word_end..].starts_with("...")) && row.to_lowercase().contains("esc to interrupt")
}

/// Claude's input box as it shows a draft: whitespace-insensitive (wrapping moves spaces), or a
/// long paste collapsed to `[Pasted text #N +M lines]` whose M is the sent text's line count
/// less one (live: a 4-line paste shows `+3 lines`; a long single line shows `[Pasted text #N]`).
/// 1.9.0 review round 3: a marker with any other count is not this text (someone else's paste);
/// one that cannot be read is not either.
pub fn input_shows(shown: &str, sent: &str) -> bool {
    let squash = |s: &str| s.chars().filter(|c| !c.is_whitespace()).collect::<String>();
    let shown_sq = squash(shown);
    if !shown_sq.is_empty() && shown_sq == squash(sent) {
        return true;
    }
    pasted_lines(shown.trim()).is_some_and(|more| {
        // `lines` like the reference app's `splitlines`; a trailing newline may also count as one more.
        more == sent.lines().count().saturating_sub(1) || more == sent.matches('\n').count()
    })
}

/// `[Pasted text #N +M lines]` -> M; `[Pasted text #N]` -> 0; anything else -> None.
fn pasted_lines(t: &str) -> Option<usize> {
    let rest = t.strip_prefix("[Pasted text #")?.strip_suffix(']')?;
    let (n, more) = match rest.split_once(' ') {
        None => (rest, None),
        Some((n, tail)) => {
            let m = tail.strip_prefix('+')?.strip_suffix(" lines").or_else(|| tail.strip_prefix('+')?.strip_suffix(" line"))?;
            (n, Some(m))
        }
    };
    let digits = |s: &str| !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit());
    if !digits(n) {
        return None;
    }
    match more {
        None => Some(0),
        Some(m) if digits(m) => m.parse().ok(),
        Some(_) => None,
    }
}

/// The input box is empty: nothing typed, or only Claude's grey placeholder (`Try "…"`).
pub fn input_empty(shown: &str) -> bool {
    let t = shown.trim();
    t.is_empty() || (t.starts_with("Try \"") && t.ends_with('"') && !t.contains('\n'))
}

/// What the bottom of the screen shows, for anything that types into Claude.
#[derive(Debug)]
pub enum Screen {
    /// Claude's input box, with the text in it: typing goes into the box.
    Input(String),
    /// A dialog of a known kind, with its identity.
    Dialog(Prompt, String),
    /// Anything else (an unrecognised dialog, a partial redraw, an input box whose content reads
    /// as a dialog): nothing may be typed and no dialog answered from it.
    Unclear,
}

/// Classify the screen. `expected`: a draft we just typed; an input box showing exactly it is
/// the input box even when its content looks like a dialog.
pub fn classify(pane: &str, expected: Option<&str>) -> Screen {
    let raw = rows(pane);
    if let Some(b) = input_box(&raw) {
        if !b.ambiguous || expected.is_some_and(|e| input_shows(&b.text, e)) {
            return Screen::Input(b.text);
        }
        return Screen::Unclear;
    }
    match parse_rows(&raw, false) {
        Some((p, id)) if p.kind != "unknown" => Screen::Dialog(p, id),
        _ => Screen::Unclear,
    }
}

fn rows(pane: &str) -> Vec<String> {
    splitlines(pane).into_iter().map(strip_ansi).collect()
}

/// Like [`parse_prompt`], plus the dialog's identity: kind, title, the body lines inside the
/// dialog box (from the last solid border above the first option; e.g. the command a permission
/// dialog asks about) and the option labels. Redraws of the transcript above the box, a moved
/// cursor or a rotating "Tip:" line keep the identity; two different dialogs in a row differ.
/// Without a box border the body is left out (it would be transcript text).
///
/// Claude's input box on screen means no dialog is open: None (even with `force`), so text the
/// user typed into it ("Enter to continue", a numbered list) is never read as a dialog; an input
/// box whose content reads as a whole dialog gives an `unknown` prompt (never a choosable one).
pub fn parse_dialog(pane: Option<&str>, force: bool) -> Option<(Prompt, String)> {
    let raw = rows(pane.unwrap_or(""));
    if let Some(b) = input_box(&raw) {
        let lines: Vec<String> = raw.iter().filter(|l| !l.trim().is_empty()).map(|l| l.trim_end().to_string()).collect();
        return b.ambiguous.then(|| ident(unknown(last_n(&lines, MAX_LINES)), Vec::new()));
    }
    parse_rows(&raw, force)
}

/// The screen parse without the input box check (web-app's parser; [`parse_prompt`] uses it).
fn parse_rows(raw_rows: &[String], force: bool) -> Option<(Prompt, String)> {
    let raw: Vec<String> = raw_rows.iter().map(|l| l.trim_end().to_string()).collect();
    let mut content: Vec<String> = Vec::new();
    let mut at: Vec<usize> = Vec::new();
    for (i, l) in raw.iter().enumerate() {
        if !l.trim().is_empty() && !is_separator(l) {
            content.push(l.clone());
            at.push(i);
        }
    }
    let tail_off = content.len().saturating_sub(TAIL);
    let tail = last_n(&content, TAIL);
    let low = tail.len().saturating_sub(FOOTER_WINDOW);
    let Some(mut footer) = (low..tail.len()).rev().find(|i| is_footer(&tail[*i])) else {
        return force.then(|| ident(unknown(last_n(&tail, MAX_LINES)), Vec::new()));
    };
    // A real dialog sits at the bottom of the live screen: its footer is the last thing drawn
    // (only blank rows or the box's bottom rule below it). A footer phrase with anything else
    // under it (Claude's reply above the input box, the user's own text, a status row) is never
    // a dialog.
    // At a narrow width (a phone terminal tab sized it) the footer wraps: rows under it that
    // only continue its `<key> to <action> · …` phrases still end the dialog.
    let mut end = footer;
    while end + 1 < tail.len() && end - footer < 2 && footer_continues(&tail[footer..=end + 1]) {
        end += 1;
    }
    if end + 1 != tail.len() {
        return force.then(|| ident(unknown(last_n(&tail, MAX_LINES)), Vec::new()));
    }
    // A menu footer can span two lines (the plan dialog ends with "ctrl+g to edit…" under the options).
    while footer > 0 && is_footer(&tail[footer - 1]) {
        footer -= 1;
    }
    let block = &tail[..footer];
    let lines = last_n(&tail, MAX_LINES);

    let run = numbered_run(block);
    let first = run.first().map(|r| r.0).or_else(|| unnumbered(block).first().map(|p| p.0));
    let (body, clipped, box_top) = match first {
        Some(first) => dialog_body(raw_rows, at[tail_off + first]),
        None => (Vec::new(), false, 0),
    };
    // The kind is judged on the dialog itself (from its box top down), never on transcript text
    // above it.
    let in_box: Vec<&String> = (0..tail.len()).filter(|i| at[tail_off + i] >= box_top).map(|i| &tail[i]).collect();
    let text = in_box.iter().map(|l| l.as_str()).collect::<Vec<_>>().join("\n");
    let (options, mut title): (Vec<PromptOption>, String) = if !run.is_empty() {
        let title = title_above(block, run[0].0);
        let from = run[0].0;
        // (row, number, label, selected); a fold row has no number: it is reached with the arrows.
        let mut rows: Vec<(usize, Option<u32>, String, bool)> = run.into_iter().map(|(i, n, l, s)| (i, Some(n), l, s)).collect();
        rows.extend((from..block.len()).filter_map(|i| fold_row(&block[i]).map(|(l, s)| (i, None, l, s))));
        rows.sort_by_key(|r| r.0);
        let cursor_at = rows.iter().position(|r| r.3).unwrap_or(0);
        let options = rows
            .into_iter()
            .enumerate()
            .map(|(pos, (_, n, label, selected))| match n {
                Some(n) => PromptOption { key: n.to_string(), label, keys: vec![n.to_string()], selected },
                None => {
                    let mut keys: Vec<String> = vec![if pos > cursor_at { "Down" } else { "Up" }.into(); pos.abs_diff(cursor_at)];
                    keys.push("Enter".into());
                    PromptOption { key: "Enter".into(), label, keys, selected }
                }
            })
            .collect();
        (options, title)
    } else {
        let plain = unnumbered(block);
        if plain.is_empty() {
            return Some(ident(unknown(lines), Vec::new()));
        }
        let cursor_at = plain.iter().position(|(_, _, s)| *s).unwrap_or(0);
        let title = title_above(block, plain[0].0);
        let options = plain
            .into_iter()
            .enumerate()
            .map(|(pos, (_, label, selected))| {
                let mut keys: Vec<String> = if pos > cursor_at {
                    vec!["Down".into(); pos - cursor_at]
                } else {
                    vec!["Up".into(); cursor_at - pos]
                };
                keys.push("Enter".into());
                PromptOption { key: keys[0].clone(), label, keys, selected }
            })
            .collect();
        (options, title)
    };

    let text_low = text.to_lowercase();
    let labels: Vec<String> = options.iter().map(|o| o.label.trim().to_lowercase()).collect();
    let question_tab = block.iter().enumerate().filter(|(i, _)| at[tail_off + i] >= box_top).map(|(_, l)| l).any(|l| {
        let s = l.trim_start();
        let mut c = s.chars();
        matches!(c.next(), Some('☐' | '☒' | '✔' | '✓')) && {
            let rest = c.as_str();
            let after = rest.trim_start();
            after.len() < rest.len() && !after.is_empty()
        }
    });
    let kind = if TRUST.iter().any(|t| text_low.contains(t)) {
        let workspace = (0..tail.len().saturating_sub(1))
            .find(|i| tail[*i].trim().to_lowercase().starts_with("accessing workspace"))
            .map(|i| tail[i + 1].trim().to_string())
            .unwrap_or_default();
        title = format!("Trust this folder? {workspace}").trim().to_string();
        "trust"
    } else if labels.iter().any(|l| QUESTION_LABELS.contains(&l.as_str())) || question_tab {
        "question"
    } else if title.to_lowercase().starts_with("do you want to") {
        "permission"
    } else {
        "menu"
    };
    // A picker's heading is the first row of its box ("Select model"), not the line just above
    // the options (a description).
    if kind == "menu"
        && !clipped
        && let Some(head) = body.iter().map(|l| l.trim()).find(|l| !l.is_empty())
    {
        title = head.to_string();
    }
    let shown: Vec<String> = body.iter().take(BODY_MAX).map(|l| l.chars().take(400).collect()).collect();
    let cut = body.len() > BODY_MAX || body.iter().any(|l| l.chars().count() > 400);
    let session_only = kind == "menu" && title == "Select model" && body.iter().any(|l| l.contains("default for new sessions"));
    let (p, id) = ident(Prompt { kind: kind.into(), title, lines, options, body: Vec::new(), clipped: clipped || cut, session_only }, body);
    Some((Prompt { body: shown, ..p }, id))
}

fn ident(p: Prompt, body: Vec<String>) -> (Prompt, String) {
    let mut id = format!("{}\u{1f}{}", p.kind, p.title.trim());
    for l in &body {
        id.push('\u{1e}');
        id.push_str(l);
    }
    for o in &p.options {
        id.push('\u{1d}');
        id.push_str(o.label.trim());
    }
    (p, id)
}
