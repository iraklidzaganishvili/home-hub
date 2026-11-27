//! T-HUB scenario findings (live run on pc, 2026-11-21) that reproduce in the pure prompt parser.
//! Each pane is what the session's screen really showed (or the same shape); none of them is a
//! dialog of Claude's, so none may become a prompt card or block input.
#![allow(dead_code)]

#[path = "../src/cbox/model.rs"]
mod model;
#[path = "../src/cbox/prompts.rs"]
mod prompts;

use std::path::Path;

use prompts::parse_dialog;

fn pane(name: &str) -> String {
    std::fs::read_to_string(Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/cbox/scen").join(name)).unwrap()
}

/// What `input_blocked` and the monitor's capture see (parse_dialog with force = false).
fn as_card(name: &str) -> Option<(String, Vec<String>)> {
    parse_dialog(Some(&pane(name)), false)
        .filter(|(p, _)| p.kind != "unknown")
        .map(|(p, _)| (p.kind.clone(), p.options.iter().map(|o| o.label.clone()).collect()))
}

/// F1 (P1): the user's own multi-line message on Claude's input line ("1. Yes / 2. No / Press Enter
/// to continue · Esc to cancel") was parsed as a menu: the session went `waiting` with a fake card,
/// every send was refused 409 prompt_open, and answering the card typed "2" into the input line.
#[test]
fn scen_f1_composer_text_with_numbered_list_is_not_a_prompt() {
    assert_eq!(as_card("f1_composer_numbered_list.txt"), None);
}

/// F1c (P2): Claude's own reply listing options and ending with the footer phrase, with the empty
/// input line under it: Claude is idle at its prompt, not showing a dialog.
#[test]
fn scen_f1c_reply_text_above_an_empty_input_line_is_not_a_prompt() {
    assert_eq!(as_card("f1c_reply_numbered_list.txt"), None);
}

fn classify(name: &str) -> prompts::Screen {
    prompts::classify(&pane(name), None)
}

/// The real `/model` picker on pc (Claude Code 2.1.330): a menu card titled with the picker's
/// heading (F8: not the description line above the options), its five numbered options.
#[test]
fn model_picker_is_a_menu_with_its_heading_as_title() {
    let (p, _) = parse_dialog(Some(&pane("model_picker.txt")), false).expect("picker");
    assert_eq!(p.kind, "menu");
    assert_eq!(p.title, "Select model");
    let keys: Vec<&str> = p.options.iter().map(|o| o.key.as_str()).collect();
    assert_eq!(keys, ["1", "2", "3", "4", "5"]);
    assert!(p.options[4].selected);
    assert!(matches!(classify("model_picker.txt"), prompts::Screen::Dialog(..)));
}

/// F3: a multi-line draft in Claude's input box (pc): the "ctrl+g to edit in Notepad" status row
/// under the box is not a dialog footer, so the box (with both lines) is recognised.
#[test]
fn multi_line_draft_with_the_edit_hint_is_the_input_box() {
    match classify("multiline_draft.txt") {
        prompts::Screen::Input(text) => assert_eq!(text, "enc two\nline two"),
        other => panic!("not the input box: {other:?}"),
    }
}

/// Design (a): a footer phrase with anything but blank rows or a rule under it is not a dialog,
/// even when the input box is not recognised (here: the box's rules are gone, a status row
/// remains under the reply).
#[test]
fn a_footer_phrase_that_is_not_at_the_bottom_is_never_a_dialog() {
    let text = pane("f1c_reply_numbered_list.txt");
    let no_box: String = text.lines().filter(|l| !l.contains("────────") && l.trim() != ">").collect::<Vec<_>>().join("\n");
    assert!(no_box.contains("Esc to cancel") && no_box.contains("bypass permissions"));
    assert_eq!(parse_dialog(Some(&no_box), false).map(|(p, _)| p.kind), None);
    assert!(matches!(prompts::classify(&no_box, None), prompts::Screen::Unclear));
}
