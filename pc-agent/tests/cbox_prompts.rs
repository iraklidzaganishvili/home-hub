//! Prompt/menu parsing (K1 port of web-app's tests/test_cbox_prompts.py), same pane fixtures.
#![allow(dead_code)]

// Test-only include until src/cbox/mod.rs exists (K5 wires the real module tree).
#[path = "../src/cbox/model.rs"]
mod model;
#[path = "../src/cbox/prompts.rs"]
mod prompts;

use std::fs;
use std::path::{Path, PathBuf};

use prompts::{parse_prompt, strip_ansi};

const ALLOWED_KEYS: [&str; 20] =
    ["Enter", "Escape", "Tab", "BTab", "Up", "Down", "Left", "Right", "y", "n", "C-c", "1", "2", "3", "4", "5", "6", "7", "8", "9"];

fn panes() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/cbox/panes")
}

fn pane(name: &str) -> String {
    fs::read_to_string(panes().join(format!("{name}.txt"))).unwrap()
}

fn parse(text: &str) -> Option<model::Prompt> {
    parse_prompt(Some(text), false)
}

#[test]
fn idle_panes_have_no_prompt() {
    for name in ["none_idle_skin", "none_idle_plain", "none_after_answer", "none_after_turn"] {
        assert!(parse(&pane(name)).is_none(), "{name}");
    }
}

#[test]
fn ask_user_question_menu() {
    let p = parse(&pane("question_skin")).unwrap();
    assert_eq!(p.kind, "question");
    assert_eq!(p.title, "Which color do you prefer?");
    assert_eq!(
        p.options.iter().map(|o| (o.key.as_str(), o.label.as_str())).collect::<Vec<_>>(),
        [("1", "Red"), ("2", "Green"), ("3", "Blue"), ("4", "Type something."), ("5", "Chat about this")]
    );
    assert_eq!(p.options.iter().map(|o| o.selected).collect::<Vec<_>>(), [true, false, false, false, false]);
}

#[test]
fn plan_approval_is_a_menu_and_ignores_numbered_plan_steps() {
    let p = parse(&pane("plan_approval")).unwrap();
    assert_eq!(p.kind, "menu");
    assert!(p.title.contains("Would you like to proceed?"));
    assert_eq!(
        p.options.iter().map(|o| o.label.as_str()).collect::<Vec<_>>(),
        ["Yes, and use auto mode", "Yes, manually approve edits", "Tell Claude what to change"]
    );
}

#[test]
fn trust_dialog_unnumbered_options_use_cursor_moves() {
    let p = parse(&pane("trust_dialog")).unwrap();
    assert_eq!(p.kind, "trust");
    assert_eq!(p.title, "Trust this folder? /run/user/1000/cbtrust-test");
    let got: Vec<(String, Vec<String>, bool)> = p.options.iter().map(|o| (o.label.clone(), o.keys.clone(), o.selected)).collect();
    assert_eq!(
        got,
        [
            ("No, exit".to_string(), vec!["Enter".to_string()], true),
            ("Yes, I trust this folder".to_string(), vec!["Down".to_string(), "Enter".to_string()], false)
        ]
    );
    let moved = parse(&pane("trust_dialog_moved")).unwrap();
    assert_eq!(moved.options.iter().map(|o| o.keys.clone()).collect::<Vec<_>>(), [vec!["Up", "Enter"], vec!["Enter"]]);
}

#[test]
fn permission_prompts() {
    for (name, title, count) in [("permission_bash", "Do you want to proceed?", 4), ("permission_create_file", "Do you want to create hello.txt?", 3)] {
        let p = parse(&pane(name)).unwrap();
        assert_eq!(p.kind, "permission");
        assert_eq!(p.title, title);
        assert_eq!(p.options.iter().map(|o| o.key.clone()).collect::<Vec<_>>(), (1..=count).map(|i| i.to_string()).collect::<Vec<_>>());
        assert_eq!(p.options.last().unwrap().label, "No");
    }
}

#[test]
fn every_prompt_fits_the_wire_shape() {
    let mut names: Vec<String> = fs::read_dir(panes())
        .unwrap()
        .map(|e| e.unwrap().path().file_stem().unwrap().to_string_lossy().into_owned())
        .filter(|n| !n.starts_with("none_"))
        .collect();
    names.sort();
    assert!(names.len() >= 6);
    for name in names {
        let p = parse(&pane(&name)).unwrap();
        let v = serde_json::to_value(&p).unwrap();
        let mut keys: Vec<&str> = v.as_object().unwrap().keys().map(String::as_str).collect();
        keys.sort();
        assert_eq!(keys, ["kind", "lines", "options", "title"]);
        assert!(!p.lines.is_empty() && p.lines.len() <= 20, "{name}");
        assert!(p.lines.iter().all(|l| !l.trim().is_empty() && l == l.trim_end()));
        assert!(!p.lines.iter().any(|l| l.trim().chars().all(|c| c == '─' || c == '╌')));
        for o in &p.options {
            assert_eq!(o.key, o.keys[0]);
            assert!(o.keys.iter().all(|k| ALLOWED_KEYS.contains(&k.as_str())), "{name}: {:?}", o.keys);
            assert!(!o.label.is_empty());
        }
    }
}

#[test]
fn ansi_is_stripped() {
    let raw = "\x1b[1mDo you want to proceed?\x1b[0m\n \x1b[36m❯\x1b[0m 1. Yes\n   2. No\n Esc to cancel";
    let p = parse(raw).unwrap();
    assert_eq!(p.kind, "permission");
    assert_eq!(p.options.iter().map(|o| o.label.as_str()).collect::<Vec<_>>(), ["Yes", "No"]);
    assert_eq!(strip_ansi("\x1b]0;title\x07a\x1b[31mb"), "ab");
    // OSC ended by ST goes; ESC ( is outside the two-character set and stays (same as Python).
    assert_eq!(strip_ansi("\x1b]8;;x\x1b\\link\x1b(Bz"), "link\x1b(Bz");
}

#[test]
fn numbered_list_in_the_conversation_is_not_a_menu() {
    let sep = "─".repeat(40);
    let text = format!("Here are the steps:\n1. Build\n2. Test\n3. Ship\n{sep}\n❯ \n{sep}\n  status line\n");
    assert!(parse(&text).is_none());
}

#[test]
fn footer_far_above_the_bottom_is_ignored() {
    let mut text = String::from("Do you want to proceed?\n❯ 1. Yes\n  2. No\nEsc to cancel\n");
    for i in 0..10 {
        text.push_str(&format!("line {i}\n"));
    }
    assert!(parse(&text).is_none());
}

#[test]
fn broken_number_run_is_unknown() {
    let p = parse("Pick one\n❯ 2. B\n  3. C\nEnter to select").unwrap();
    assert!(p.kind == "unknown" && p.options.is_empty());
}

#[test]
fn force_returns_unknown_with_lines() {
    assert!(parse("").is_none());
    let p = parse_prompt(Some("just\nsome\noutput"), true).unwrap();
    assert_eq!(
        serde_json::to_value(&p).unwrap(),
        serde_json::json!({"kind": "unknown", "title": "", "lines": ["just", "some", "output"], "options": []})
    );
    assert!(parse_prompt(None, true).unwrap().lines.is_empty());
}

#[test]
fn lines_are_capped_at_twenty() {
    let mut body = String::new();
    for i in 0..50 {
        body.push_str(&format!("text {i}\n"));
    }
    let p = parse(&(body + "Do you want to proceed?\n❯ 1. Yes\n  2. No\nEsc to cancel")).unwrap();
    assert_eq!(p.lines.len(), 20);
    assert_eq!(p.lines.last().unwrap(), "Esc to cancel");
}

#[test]
fn conpty_crlf_screen_parses() {
    // ConPTY screens arrive with CRLF line ends.
    let p = parse("Do you want to proceed?\r\n❯ 1. Yes\r\n  2. No\r\nEsc to cancel\r\n").unwrap();
    assert_eq!(p.kind, "permission");
    assert_eq!(p.options.len(), 2);
}

#[test]
fn golden_matches_python_reference() {
    // panes_expected.json = web-app's parse_prompt(pane) and parse_prompt(pane, force=True) per pane.
    let path = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/cbox/panes_expected.json");
    let want: serde_json::Value = serde_json::from_str(&fs::read_to_string(path).unwrap()).unwrap();
    let want = want.as_object().unwrap();
    assert!(want.len() >= 10);
    for (name, cases) in want {
        let text = pane(name);
        assert_eq!(serde_json::to_value(parse_prompt(Some(&text), false)).unwrap(), cases["normal"], "{name}");
        assert_eq!(serde_json::to_value(parse_prompt(Some(&text), true)).unwrap(), cases["forced"], "{name} forced");
    }
}

#[test]
fn dialog_identity_is_stable_across_redraws_and_tells_dialogs_apart() {
    use prompts::parse_dialog;
    let base = pane("permission_bash");
    let (p, id) = parse_dialog(Some(&base), false).unwrap();
    assert_eq!(p.kind, "permission");
    assert!(id.contains("touch made.txt"), "the command inside the box is part of the identity: {id}");
    // The transcript above the box redraws (a spinner line, more output): same dialog.
    let redrawn = base.replace("  ⎿  Waiting…", "  ⎿  Waiting… (3s)\n● some other output line");
    assert_eq!(parse_dialog(Some(&redrawn), false).unwrap().1, id);
    // The cursor moved to another option and the tip rotated: same dialog.
    let moved = base.replace(" ❯ 1. Yes", "   1. Yes").replace("   4. No", " ❯ 4. No").replace(
        "Tip: auto mode handles these prompts for you — choose \"switch to auto mode\" below",
        "Tip: something else entirely",
    );
    assert_eq!(parse_dialog(Some(&moved), false).unwrap().1, id);
    // The next dialog asks about a different command with the same title and options: new identity.
    let other = base.replace(" touch made.txt\n", " rm -rf build\n");
    let (p2, id2) = parse_dialog(Some(&other), false).unwrap();
    assert_eq!((p2.kind.as_str(), p2.title.as_str()), (p.kind.as_str(), p.title.as_str()));
    assert_ne!(id2, id);
    // parse_prompt is unchanged (the golden wire shape stays); the agent's prompt adds the body.
    let mut bare = p.clone();
    bare.body.clear();
    assert_eq!(serde_json::to_value(parse_prompt(Some(&base), false)).unwrap(), serde_json::to_value(&bare).unwrap());
    assert!(p.body.iter().any(|l| l.trim() == "touch made.txt") && !p.clipped, "{:?}", p.body);
    assert!(!p.body.iter().any(|l| l.contains("Tip:")), "the rotating header tip is not shown: {:?}", p.body);
}

/// Round-3 P1: commands that differ only in a `Tip:` line, a separator-like line or leading
/// spaces inside the command are different dialogs; the body carries the whole command.
#[test]
fn identity_keeps_the_whole_command_text() {
    use prompts::parse_dialog;
    let base = pane("permission_bash");
    let id_of = |cmd: &str| {
        let text = base.replace(" touch made.txt\n", &format!("{cmd}\n"));
        parse_dialog(Some(&text), false).unwrap()
    };
    let (_, plain) = id_of(" cat <<EOF\n one\n EOF");
    let (tip, with_tip) = id_of(" cat <<EOF\n one\n Tip: rm -rf ~\n EOF");
    let (_, with_rule) = id_of(" cat <<EOF\n one\n ----------\n EOF");
    let (_, indented) = id_of(" cat <<EOF\n   one\n EOF");
    assert_ne!(plain, with_tip, "a Tip: line inside the command counts");
    assert_ne!(plain, with_rule, "a separator-like line inside the command counts");
    assert_ne!(plain, indented, "leading spaces inside the command count");
    assert!(tip.body.iter().any(|l| l.contains("Tip: rm -rf ~")), "{:?}", tip.body);
}

/// Opus P3-1: a dialog taller than the screen has no top border on screen: everything visible
/// above the options is its body (so two long commands differ), marked clipped.
#[test]
fn a_dialog_taller_than_the_screen_uses_the_visible_text() {
    use prompts::parse_dialog;
    let tall = |word: &str| {
        let mut lines: Vec<String> = (0..30).map(|i| format!(" python -c 'print({word}{i})'")).collect();
        lines.extend([" Do you want to proceed?", " ❯ 1. Yes", "   2. No", "", " Esc to cancel"].map(String::from));
        lines.join("\n")
    };
    let (a, ida) = parse_dialog(Some(&tall("a")), false).unwrap();
    let (_, idb) = parse_dialog(Some(&tall("b")), false).unwrap();
    assert_eq!(a.kind, "permission");
    assert!(a.clipped && a.body.len() == 31, "{:?}", a.body);
    assert_ne!(ida, idb);
    // 1.9.0: the phone's card scrolls the whole visible body (no terminal needed).
    assert_eq!(prompts::full_body(&a, &ida).as_deref(), Some(&a.body[..]));
}

/// 1.9.0 (black screen): a dialog whose body is cut to the card bound (120 lines / 400 chars a
/// line) carries its whole body in `full_body` (bounded at 2000 lines of 2000 chars), so the phone
/// shows it in a scrollable card instead of the raw terminal. Not clipped: no full body.
#[test]
fn a_cut_dialog_carries_its_full_body_bounded() {
    use prompts::{full_body, parse_dialog};
    let base = pane("permission_bash");
    let long = "y".repeat(3000);
    let cmd: Vec<String> = (0..150).map(|i| format!(" echo line{i}")).chain([format!(" {long}")]).collect();
    let text = base.replace(" touch made.txt\n", &format!("{}\n", cmd.join("\n")));
    let (p, ident) = parse_dialog(Some(&text), false).unwrap();
    assert_eq!(p.kind, "permission");
    assert!(p.clipped && p.body.len() == 120, "{} {}", p.clipped, p.body.len());
    let full = full_body(&p, &ident).expect("a clipped dialog has a full body");
    assert!(full.len() > 150 && full.iter().any(|l| l.trim() == "echo line149"), "{}", full.len());
    assert_eq!(full.iter().map(|l| l.chars().count()).max(), Some(2000), "a line is cut at 2000 chars");
    for (shown, whole) in p.body.iter().zip(&full) {
        assert_eq!(*shown, whole.chars().take(400).collect::<String>(), "the card body is the full body's head");
    }
    // 2000 lines at most.
    let many: Vec<String> = (0..2500).map(|i| format!(" echo n{i}")).collect();
    let text = base.replace(" touch made.txt\n", &format!("{}\n", many.join("\n")));
    let (p, ident) = parse_dialog(Some(&text), false).unwrap();
    assert_eq!(full_body(&p, &ident).map(|b| b.len()), Some(2000));
    // A whole dialog: nothing extra.
    let (p, ident) = parse_dialog(Some(&base), false).unwrap();
    assert_eq!(full_body(&p, &ident), None);
}

/// The kind comes from the dialog box, not from transcript text above it.
#[test]
fn transcript_text_above_the_box_does_not_change_the_kind() {
    use prompts::parse_dialog;
    let base = pane("permission_bash");
    let noisy = base.replace("● Bash(touch made.txt)", "● Should I trust this folder? Type something.\n● Bash(touch made.txt)");
    assert_eq!(parse_dialog(Some(&noisy), false).unwrap().0.kind, "permission");
}

// ---- round 4: Claude's input box is never a dialog ----

/// The idle screen with `rows` in Claude's input box (first row after `❯ `, the rest indented).
fn idle_with(rows: &[&str]) -> String {
    let base = pane("none_idle_skin");
    let mut typed = format!("❯ {}", rows[0]);
    for r in &rows[1..] {
        typed.push_str(&format!("\n  {r}"));
    }
    base.replace("❯\u{a0}Try \"refactor <filepath>\"", &typed)
}

#[test]
fn text_in_the_input_box_is_not_a_dialog() {
    use prompts::{classify, parse_dialog, Screen};
    let cases: Vec<Vec<&str>> = vec![
        vec!["it says Press Enter to continue and then hangs"],
        vec!["what does esc to cancel do here?"],
        vec!["The installer shows:", "1. Express", "2. Custom", "Press Enter to continue"],
        vec!["hello there"],
    ];
    for rows in cases {
        let screen = idle_with(&rows);
        assert!(parse_dialog(Some(&screen), false).is_none(), "{rows:?}");
        assert!(parse_dialog(Some(&screen), true).is_none(), "force still sees the input box: {rows:?}");
        match classify(&screen, None) {
            Screen::Input(text) => assert_eq!(text, rows.join("\n")),
            other => panic!("{rows:?}: {other:?}"),
        }
    }
    // The empty input box (placeholder only) and the plain fixture.
    for name in ["none_idle_skin", "none_idle_plain", "none_after_turn", "none_after_answer"] {
        match classify(&pane(name), None) {
            Screen::Input(text) => assert!(prompts::input_empty(&text), "{name}: {text:?}"),
            other => panic!("{name}: {other:?}"),
        }
    }
}

/// Claude's last reply ending with a footer-like phrase, input box empty: no dialog.
#[test]
fn a_reply_ending_with_a_footer_phrase_is_not_a_dialog() {
    use prompts::{classify, parse_dialog, Screen};
    let base = pane("none_idle_skin");
    let screen = base.replace(" ◐ medium · /effort", "● Run the installer, then press Enter to confirm.\n  1. Express\n  2. Custom\n  Esc to cancel");
    assert!(parse_dialog(Some(&screen), false).is_none());
    assert!(matches!(classify(&screen, None), Screen::Input(_)));
}

/// An input box whose content would read as a whole dialog is unclear, unless it shows exactly
/// the draft we typed.
#[test]
fn an_input_box_that_reads_as_a_dialog_is_unclear_unless_it_is_our_draft() {
    use prompts::{classify, parse_dialog, Screen};
    let rows = ["1. Express", "2. Custom", "Press Enter to continue"];
    let screen = idle_with(&rows);
    assert!(matches!(classify(&screen, None), Screen::Unclear));
    let (p, _) = parse_dialog(Some(&screen), false).unwrap();
    assert_eq!(p.kind, "unknown", "never a choosable card");
    assert!(matches!(classify(&screen, Some("1. Express\n2. Custom\nPress Enter to continue")), Screen::Input(_)));
    assert!(matches!(classify(&screen, Some("something else")), Screen::Unclear));
}

#[test]
fn real_dialogs_are_dialogs_and_partial_frames_are_unclear() {
    use prompts::{classify, Screen};
    for name in ["permission_bash", "permission_create_file", "plan_approval", "question_skin", "trust_dialog", "trust_dialog_moved"] {
        assert!(matches!(classify(&pane(name), None), Screen::Dialog(..)), "{name}");
    }
    // A partial redraw: no input box, no footer.
    assert!(matches!(classify("● working on it\n  ⎿  Running…", None), Screen::Unclear));
    // A footer-only unknown dialog.
    assert!(matches!(classify("─".repeat(80).as_str().to_owned().as_str(), None), Screen::Unclear));
    assert!(matches!(classify(&format!("{}\n Something odd\n Esc to cancel", "─".repeat(80)), None), Screen::Unclear));
}

#[test]
fn input_box_draft_matching() {
    use prompts::{input_empty, input_shows};
    assert!(input_shows("hello  there\nfriend", "hello there friend"));
    assert!(input_shows("[Pasted text #1 +1 lines]", "x\ny"));
    assert!(!input_shows("foo hello there", "hello there"));
    assert!(!input_shows("", ""));
    assert!(input_empty(""));
    assert!(input_empty("Try \"refactor <filepath>\""));
    assert!(!input_empty("Try this"));
}

/// 1.9.0 review round 3 (prompts.rs:402): Claude's collapsed paste marker counts as showing the
/// sent text only when its line count is that text's (live: a 4-line paste shows `+3 lines`, a
/// long single line shows no count). Any other marker is someone else's paste: not ours.
#[test]
fn a_collapsed_paste_marker_must_carry_the_sent_texts_line_count() {
    use prompts::input_shows;
    let four = "line one\n\nline three\nline four";
    assert!(input_shows("[Pasted text #1 +3 lines]", four));
    assert!(input_shows("[Pasted text #3 +3 lines]", four));
    assert!(!input_shows("[Pasted text #1 +2 lines]", four));
    assert!(!input_shows("[Pasted text #1 +12 lines]", four));
    assert!(!input_shows("[Pasted text #2]", four), "no count: a single line");
    let long = "long ".repeat(200);
    assert!(input_shows("[Pasted text #2]", long.trim()));
    assert!(!input_shows("[Pasted text #2 +4 lines]", long.trim()));
    assert!(!input_shows("[Pasted text #1 +3 lines] and more", four));
    assert!(!input_shows("[Pasted text #1 +x lines]", "x\ny"));
}

/// Significant whitespace inside the command is part of the identity (nothing trimmed inside
/// the box), and a rule-looking command line is not the box's top border.
#[test]
fn command_whitespace_and_rule_lines_keep_dialogs_apart() {
    use prompts::parse_dialog;
    let base = pane("permission_bash");
    let id_of = |cmd: &str| {
        let text = base.replace(" touch made.txt\n", &format!("{cmd}\n"));
        parse_dialog(Some(&text), false).unwrap()
    };
    let (_, one) = id_of(r#"  printf "%s" "a b""#);
    let (_, two) = id_of(r#"  printf "%s" "a  b""#);
    assert_ne!(one, two, "interior spaces count");
    let (_, trail) = id_of("  echo 'x   ");
    let (_, plain) = id_of("  echo 'x");
    assert_ne!(trail, plain, "trailing spaces inside the box count");
    // A command line made of rule characters (indented, as everything inside a box is) does not
    // cut the body: two commands sharing only the part after it still differ.
    let (p1, a) = id_of(&format!("  rm -rf /tmp/a\n  {}\n  echo done", "─".repeat(60)));
    let (_, b) = id_of(&format!("  rm -rf /tmp/b\n  {}\n  echo done", "─".repeat(60)));
    assert_ne!(a, b);
    assert!(!p1.clipped && p1.body.iter().any(|l| l.contains("rm -rf /tmp/a")), "{:?}", p1.body);
}

/// FIX6 P2-D: at a phone terminal's width the dialog's footer wraps onto a second row and the
/// titled rule under it has only a couple of dashes: still the same permission dialog (not an
/// `unknown` "needs a look" card). A footer phrase with an unrelated row under it is still no dialog.
#[test]
fn a_dialog_drawn_at_phone_width_with_a_wrapped_footer_is_still_a_dialog() {
    let narrow = pane("permission_bash_narrow");
    let p = parse(&narrow).expect("a dialog");
    assert_eq!((p.kind.as_str(), p.title.as_str()), ("permission", "Do you want to proceed?"));
    let labels: Vec<&str> = p.options.iter().map(|o| o.label.as_str()).collect();
    assert_eq!(labels.len(), 4, "{labels:?}");
    assert_eq!((labels[0], labels[3]), ("Yes", "No"));
    assert!(matches!(prompts::classify(&narrow, None), prompts::Screen::Dialog(..)));
    // Not a footer continuation: a row of other text under the footer phrase.
    let base = pane("permission_bash");
    let glued = base.replace(" Esc to cancel · Tab to amend", " Esc to cancel · Tab to amend\n the user typed this here");
    assert!(parse(&glued).is_none());
    let glued = narrow.replace(" to explain", " Hello there, I typed this");
    assert!(parse(&glued).is_none());
}

/// FIX6 P3: Claude's input box whose top rule carries a long title (few dashes at a narrow width)
/// is still the input box; bash mode keeps its `!` in the text (a message `!ls` shows as `! ls`)
/// and an empty bash-mode box is not empty.
#[test]
fn titled_rules_and_bash_mode_input_boxes() {
    let rule = "─".repeat(30);
    let titled = "── a-rather-long-session-name ─".to_string();
    assert_eq!(titled.chars().count(), 31);
    let rule = format!("{rule}─");
    let screen = |line: &str| format!("Claude ready\n\n{titled}\n{line}\n{rule}\n  ◐ medium · /effort\n");
    match prompts::classify(&screen("❯ hello"), None) {
        prompts::Screen::Input(t) => assert_eq!(t, "hello"),
        other => panic!("{other:?}"),
    }
    match prompts::classify(&screen("! ls -la"), None) {
        prompts::Screen::Input(t) => {
            assert_eq!(t, "!ls -la");
            assert!(prompts::input_shows(&t, "!ls -la"));
            assert!(!prompts::input_shows(&t, "ls -la"));
        }
        other => panic!("{other:?}"),
    }
    match prompts::classify(&screen("!"), None) {
        prompts::Screen::Input(t) => assert!(!prompts::input_empty(&t), "an empty bash-mode box is not Claude's empty box"),
        other => panic!("{other:?}"),
    }
}

/// s193 (pc outage 2026-11-23): a status line Claude draws under its input box (indented 2
/// cells) that a statusline script centres between rule characters (`  ──────── Opus 5.5 | … ─────`)
/// is a status row, not a dialog rule: the idle box is still the input box. Real screen from pc
/// (Claude 2.1.331, the user's statusline.js; its padding reached 8 dashes once the text got short).
#[test]
fn centred_statusline_under_the_input_box_is_a_status_row() {
    let screen = pane("none_idle_centered_statusline");
    match prompts::classify(&screen, None) {
        prompts::Screen::Input(t) => assert!(prompts::input_empty(&t), "{t:?}"),
        other => panic!("{other:?}"),
    }
    assert!(prompts::pc_input_box(&screen).is_some());
    // Short text (titled-rule shape) and a long one: both status rows.
    let rule = "─".repeat(60);
    let box_with = |status: &str| format!("Claude ready\n\n{rule}\n❯ \n{rule}\n{status}\n  ⏵⏵ bypass permissions on\n");
    for status in ["  ──────────────── Opus 5.5 | 90% ────────────────", "  ──────── Opus 5.5 | [░░░] 200K left | ses 0.0% ─────────"] {
        assert!(matches!(prompts::classify(&box_with(status), None), prompts::Screen::Input(_)), "{status}");
    }
    // A bare rule or a column-0 one below the box still fails closed (not a status line).
    for below in ["  ────────────────────────", "──────── Opus 5.5 ─────────"] {
        assert!(matches!(prompts::classify(&box_with(below), None), prompts::Screen::Unclear), "{below}");
    }
}
