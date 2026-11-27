//! Sub-agent tree (K1 port of web-app's tests/test_cbox_tree.py): golden fixtures + the two skin
//! bugs it must not copy (frozen parent clock, wrong nesting).
#![allow(dead_code)]

// Test-only include until src/cbox/mod.rs exists (K5 wires the real module tree).
#[path = "../src/cbox/model.rs"]
mod model;
#[path = "../src/cbox/tree.rs"]
mod tree;
#[path = "../src/cbox/transcript.rs"]
mod transcript;

use std::collections::HashMap;
use std::fs;
use std::path::{Path, PathBuf};

use model::Node;
use serde_json::{Value, json};
use tree::{TreeInputs, build_tree, short_model, short_type};

const T0: f64 = 1795291200.0; // 2026-11-21T20:00:00Z
const CASES: [&str; 10] = [
    "foreground", "background", "nested", "nested_real", "failed", "aijob_parent", "aijob_command",
    "aijob_unmatched", "ledger", "hooks_stopped",
];

fn fix() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/cbox/tree")
}

fn inputs_for(case_dir: &Path) -> TreeInputs {
    let case: Value = serde_json::from_str(&fs::read_to_string(case_dir.join("case.json")).unwrap()).unwrap();
    let sids: Vec<String> = case["sids"].as_array().unwrap().iter().map(|s| s.as_str().unwrap().to_string()).collect();
    let hooks = fs::read_to_string(case_dir.join("hooks.jsonl"))
        .map(|t| t.lines().filter(|l| !l.trim().is_empty()).map(|l| serde_json::from_str(l).unwrap()).collect())
        .unwrap_or_default();
    TreeInputs {
        session_dir: case_dir.join("project"),
        transcripts: sids.iter().map(|s| case_dir.join("project").join(format!("{s}.jsonl"))).collect(),
        sids,
        hook_events: hooks,
        ai_jobs_dir: case_dir.join("ai-jobs"),
        ledger_glob: case_dir.join("jobs").join("*").join("ledger.jsonl").to_string_lossy().into_owned(),
        live: case["live"].as_bool().unwrap(),
        idle: false,
        guard: None,
    }
}

fn tree_of(case: &str) -> Vec<Node> {
    build_tree(&inputs_for(&fix().join(case)), T0 + 3600.0)
}

fn by_id(nodes: Vec<Node>) -> HashMap<String, Node> {
    nodes.into_iter().map(|n| (n.id.clone(), n)).collect()
}

fn rel(t: Option<f64>) -> Option<f64> {
    t.map(|t| ((t - T0) * 100.0).round() / 100.0)
}

fn copy_dir(src: &Path, dst: &Path) {
    fs::create_dir_all(dst).unwrap();
    for e in fs::read_dir(src).unwrap() {
        let e = e.unwrap();
        let to = dst.join(e.file_name());
        if e.file_type().unwrap().is_dir() {
            copy_dir(&e.path(), &to);
        } else {
            fs::copy(e.path(), to).unwrap();
        }
    }
}

#[test]
fn fixture_cases_present() {
    for case in CASES {
        assert!(fix().join(case).join("case.json").exists(), "{case}");
    }
}

#[test]
fn golden() {
    for case in CASES {
        let got = serde_json::to_value(tree_of(case)).unwrap();
        let want: Value = serde_json::from_str(&fs::read_to_string(fix().join(case).join("expected.json")).unwrap()).unwrap();
        assert_eq!(got, want, "golden mismatch: {case}");
    }
}

#[test]
fn nodes_hold_no_elapsed_and_are_ordered() {
    let keys = ["ai", "badge", "effort", "ended", "id", "label", "model", "parent", "started", "state", "tokens", "turn", "type"];
    for case in CASES {
        let nodes = tree_of(case);
        for n in &nodes {
            let v = serde_json::to_value(n).unwrap();
            let mut got: Vec<&str> = v.as_object().unwrap().keys().map(String::as_str).collect();
            got.sort();
            assert_eq!(got, keys);
            assert!(["running", "done", "failed", "stopped"].contains(&n.state.as_str()));
            assert!(["claude", "codex", "agy"].contains(&n.ai.as_str()));
            if n.state == "running" {
                assert!(n.ended.is_none());
            }
            if let Some(e) = n.ended {
                assert!(e >= n.started);
            }
        }
        for w in nodes.windows(2) {
            assert!((w[0].started, &w[0].id) <= (w[1].started, &w[1].id), "{case} order");
        }
        let ids: Vec<&str> = nodes.iter().map(|n| n.id.as_str()).collect();
        assert!(nodes.iter().all(|n| n.parent.as_deref().is_none_or(|p| ids.contains(&p))));
    }
}

// --- clock rule: a parent's clock never freezes ---

#[test]
fn output_does_not_depend_on_now() {
    for case in CASES {
        let inp = inputs_for(&fix().join(case));
        assert_eq!(build_tree(&inp, T0), build_tree(&inp, T0 + 10_000.0), "{case}");
    }
}

#[test]
fn running_parent_keeps_its_own_clock_after_a_child_finishes() {
    let nodes = by_id(tree_of("nested"));
    let (parent, done_child, running_child) = (&nodes["ap0001"], &nodes["ac0001"], &nodes["ac0002"]);
    assert_eq!(done_child.parent.as_deref(), Some("ap0001"));
    assert_eq!(running_child.parent.as_deref(), Some("ap0001"));
    assert!(done_child.state == "done" && rel(done_child.ended) == Some(20.5));
    assert!(parent.state == "running" && parent.ended.is_none());
    assert_eq!(rel(Some(parent.started)), Some(1.0));
    assert_eq!(rel(Some(done_child.started)), Some(5.0));
    assert_eq!(rel(Some(running_child.started)), Some(6.0));
    assert!(running_child.state == "running" && running_child.ended.is_none());
}

#[test]
fn finished_parent_has_its_own_end_not_the_childs() {
    let nodes = by_id(tree_of("nested_real"));
    let (parent, child) = (&nodes["a8b6a07fc73f35d53"], &nodes["a4c38e4a9d8200fef"]);
    assert_eq!(child.parent.as_deref(), Some(parent.id.as_str()));
    assert!(parent.state == "done" && child.state == "done");
    assert!(parent.started < child.started);
    assert!(child.started < child.ended.unwrap() && child.ended.unwrap() < parent.ended.unwrap());
}

// --- Codex / agy nest under the agent that launched them ---

#[test]
fn ai_job_with_parent_nests_under_that_agent() {
    let nodes = by_id(tree_of("aijob_parent"));
    let job = &nodes["c0ffee01"];
    assert!(job.parent.as_deref() == Some("am0001") && job.ai == "codex" && job.state == "running");
    assert_eq!(job.tokens, Some(48000));
    assert_eq!(job.turn, nodes["am0001"].turn);
    assert!(nodes["c0ffee02"].parent.is_none());
}

#[test]
fn ai_job_launched_from_a_sub_agent_bash_nests_under_it() {
    let nodes = by_id(tree_of("aijob_command"));
    let agy = &nodes["a9e00001"];
    assert!(agy.ai == "agy" && agy.parent.as_deref() == Some("ar0001"));
    assert_eq!(agy.turn, nodes["ar0001"].turn);
    let codex = &nodes["c0de0001"];
    assert!(codex.parent.is_none() && codex.turn.is_some());
    assert_eq!(rel(Some(codex.started)), Some(7.0));
    assert_eq!(rel(codex.ended), Some(100.0));
}

#[test]
fn ai_job_unmatched_or_outside_window_is_root() {
    let nodes = by_id(tree_of("aijob_unmatched"));
    let mut ids: Vec<&String> = nodes.keys().collect();
    ids.sort();
    assert_eq!(ids, ["c0de0002", "c0de0003"]);
    assert!(nodes["c0de0002"].parent.is_none() && nodes["c0de0002"].turn.is_none());
    assert!(nodes["c0de0003"].parent.is_none());
}

#[test]
fn launch_is_claimed_once() {
    let tmp = tempfile::tempdir().unwrap();
    let case = tmp.path().join("c");
    copy_dir(&fix().join("aijob_command"), &case);
    let mut dup: Value = serde_json::from_str(&fs::read_to_string(case.join("ai-jobs/a9e00001.json")).unwrap()).unwrap();
    dup["id"] = json!("a9e00002");
    dup["started"] = json!(dup["started"].as_f64().unwrap() + 2000.0);
    fs::write(case.join("ai-jobs/a9e00002.json"), dup.to_string()).unwrap();
    let nodes = by_id(build_tree(&inputs_for(&case), T0));
    assert_eq!(nodes["a9e00001"].parent.as_deref(), Some("ar0001"));
    assert!(nodes["a9e00002"].parent.is_none());
}

// --- states ---

#[test]
fn foreground_and_background_states() {
    let fg = &tree_of("foreground")[0];
    assert_eq!((fg.kind.as_str(), fg.model.as_deref(), fg.state.as_str()), ("researcher", Some("sonnet"), "done"));
    assert_eq!(rel(fg.ended), Some(40.0));
    assert_eq!(fg.tokens, Some(2 + 5000 + 1000 + 50));
    let bg = by_id(tree_of("background"));
    assert!(bg["abg001"].state == "done" && rel(bg["abg001"].ended) == Some(90.0));
    assert!(bg["abg002"].state == "running" && bg["abg002"].ended.is_none());
}

#[test]
fn failed_and_killed() {
    let f = by_id(tree_of("failed"));
    assert!(f["af0001"].state == "failed" && rel(f["af0001"].ended) == Some(9.0));
    assert!(f["af0002"].state == "failed" && rel(f["af0002"].ended) == Some(50.0));
    assert_eq!(by_id(tree_of("nested"))["ak0001"].state, "stopped");
}

#[test]
fn hooks_first_and_stopped_when_not_live() {
    let nodes = by_id(tree_of("hooks_stopped"));
    assert!(nodes["ah0001"].state == "done" && rel(nodes["ah0001"].ended) == Some(31.0));
    assert!(nodes["ah0002"].state == "stopped" && rel(nodes["ah0002"].ended) == Some(44.0));
    assert_eq!(nodes["c0de0005"].state, "stopped");
    let mut inp = inputs_for(&fix().join("hooks_stopped"));
    inp.live = true;
    let live = by_id(build_tree(&inp, T0));
    assert!(live["ah0002"].state == "running" && live["c0de0005"].state == "running");
}

#[test]
fn hook_start_after_stop_means_running_again() {
    let mut inp = inputs_for(&fix().join("hooks_stopped"));
    inp.live = true;
    inp.hook_events.push(json!({"event": "SubagentStart", "ts": T0 + 40.0, "agent_id": "ah0001"}));
    assert_eq!(by_id(build_tree(&inp, T0))["ah0001"].state, "running");
}

#[test]
fn ledger_badge_only_after_end() {
    let nodes = by_id(tree_of("ledger"));
    assert_eq!(nodes["al0001"].badge.as_deref(), Some("PARTIAL"));
    assert!(nodes["al0002"].badge.is_none());
}

#[test]
fn turn_groups_by_user_message() {
    let nodes = by_id(tree_of("nested"));
    assert_ne!(nodes["ap0001"].turn, nodes["ak0001"].turn);
    let bg = by_id(tree_of("background"));
    assert_eq!(bg["abg001"].turn, bg["abg002"].turn);
}

#[test]
fn missing_and_partial_files_are_tolerated() {
    let tmp = tempfile::tempdir().unwrap();
    let case = tmp.path().join("c");
    copy_dir(&fix().join("background"), &case);
    let main = fs::read_dir(case.join("project"))
        .unwrap()
        .map(|e| e.unwrap().path())
        .find(|p| p.extension().is_some_and(|x| x == "jsonl"))
        .unwrap();
    let mut text = fs::read_to_string(&main).unwrap();
    text.push_str("{\"type\": \"assistant\", \"uuid\": \"trunc"); // Claude mid-write
    fs::write(&main, text).unwrap();
    fs::create_dir_all(case.join("ai-jobs")).unwrap();
    fs::write(case.join("ai-jobs/junk.json"), "{\"backend\": \"codex\"").unwrap();
    assert_eq!(build_tree(&inputs_for(&case), T0).len(), 2);
    let empty = TreeInputs {
        session_dir: tmp.path().join("none"),
        transcripts: vec![tmp.path().join("none.jsonl")],
        sids: vec!["x".into()],
        hook_events: vec![],
        ai_jobs_dir: tmp.path().join("nojobs"),
        ledger_glob: String::new(),
        live: true,
        idle: false,
        guard: None,
    };
    assert!(build_tree(&empty, T0).is_empty());
}

#[test]
fn short_names() {
    assert_eq!(short_type(Some("general-purpose")), "agent");
    assert_eq!(short_type(Some("")), "agent");
    assert_eq!(short_type(None), "agent");
    assert_eq!(short_type(Some("kaneki-skins:agy")), "kaneki-skins:agy");
    assert_eq!(short_type(Some("A-Very-Long-Agent-Type-Name")), "a-very-long-agen");
    assert_eq!(short_model(Some("claude-opus-5-5")).as_deref(), Some("opus"));
    assert_eq!(short_model(Some("inherit")), None);
    assert_eq!(short_model(Some("gpt-6.2-sol")).as_deref(), Some("gpt-6.2-sol"));
    assert_eq!(short_model(Some("claude-x-20260101")).as_deref(), Some("x"));
}

#[test]
fn start_hook_without_stop_still_ends_from_the_transcript() {
    // Esc-interrupted agent or a lost SubagentStop: the tool_result in the transcript ends it.
    let mut inp = inputs_for(&fix().join("foreground"));
    inp.hook_events = vec![json!({"event": "SubagentStart", "ts": T0 + 2.0, "agent_id": "afg001"})];
    let node = &by_id(build_tree(&inp, T0 + 3600.0))["afg001"];
    assert_eq!((node.state.as_str(), rel(node.ended)), ("done", Some(40.0)));
    // A start newer than that evidence is a resumed agent: running again.
    inp.hook_events = vec![json!({"event": "SubagentStart", "ts": T0 + 50.0, "agent_id": "afg001"})];
    let node = &by_id(build_tree(&inp, T0 + 3600.0))["afg001"];
    assert_eq!((node.state.as_str(), node.ended), ("running", None));
}

#[test]
fn an_old_start_hook_does_not_reopen_a_node_settled_without_an_end_time() {
    // The tool_result carries no timestamp, so the node is done with ended = None; the
    // SubagentStart from its own launch must not reopen it (only a start after its last activity).
    let tmp = tempfile::tempdir().unwrap();
    let src = fix().join("foreground");
    let dst = tmp.path().join("foreground");
    for rel in ["case.json", "project/11111111-2222-4333-8444-555555555555/subagents/agent-afg001.jsonl",
        "project/11111111-2222-4333-8444-555555555555/subagents/agent-afg001.meta.json"] {
        fs::create_dir_all(dst.join(rel).parent().unwrap()).unwrap();
        fs::copy(src.join(rel), dst.join(rel)).unwrap();
    }
    let main = "project/11111111-2222-4333-8444-555555555555.jsonl";
    let text = fs::read_to_string(src.join(main)).unwrap();
    let edited: Vec<String> = text
        .lines()
        .map(|l| if l.contains("tool_result") { l.replace("\"timestamp\":\"2026-11-21T20:00:40Z\",", "") } else { l.to_string() })
        .collect();
    assert_ne!(edited.join("\n"), text.trim_end());
    fs::write(dst.join(main), edited.join("\n") + "\n").unwrap();
    let mut inp = inputs_for(&dst);
    inp.hook_events = vec![json!({"event": "SubagentStart", "ts": T0 + 2.0, "agent_id": "afg001"})];
    let node = &by_id(build_tree(&inp, T0 + 3600.0))["afg001"];
    assert_eq!(node.state, "done");
    inp.hook_events = vec![json!({"event": "SubagentStart", "ts": T0 + 50.0, "agent_id": "afg001"})];
    let node = &by_id(build_tree(&inp, T0 + 3600.0))["afg001"];
    assert_eq!(node.state, "running", "a start after its last activity is a resume");
}

/// Round-3 (Codex P2 / Opus P3-2): the tree reads transcripts and sub-agent files only inside the
/// projects folder; a link planted there that leads outside is never parsed.
#[cfg(unix)]
#[test]
fn tree_reads_stay_inside_the_projects_folder() {
    let tmp = tempfile::tempdir().unwrap();
    let projects = tmp.path().join("projects");
    let case = projects.join("case");
    copy_dir(&fix().join("nested"), &case);
    let mut inputs = inputs_for(&case);
    inputs.guard = Some(projects.clone());
    let honest = build_tree(&inputs, T0 + 3600.0).len();
    assert!(honest > 0, "contained files are read");
    // Move the real project out and leave a link in its place.
    let outside = tmp.path().join("outside");
    fs::rename(case.join("project"), &outside).unwrap();
    std::os::unix::fs::symlink(&outside, case.join("project")).unwrap();
    assert!(build_tree(&inputs, T0 + 3600.0).is_empty(), "nothing parsed through the link");
    inputs.guard = None;
    assert_eq!(build_tree(&inputs, T0 + 3600.0).len(), honest, "without a guard the same files read (control)");
}

/// Round 4: a sub-agent folder that is a link out of the projects folder is not enumerated (the
/// folder is checked before it is listed), and a file read is checked on the opened handle.
#[cfg(unix)]
#[test]
fn a_linked_subagent_folder_is_not_enumerated_and_handles_are_checked() {
    let tmp = tempfile::tempdir().unwrap();
    let projects = tmp.path().join("projects");
    let case = projects.join("case");
    copy_dir(&fix().join("nested"), &case);
    let mut inputs = inputs_for(&case);
    inputs.guard = Some(projects.clone());
    let honest = build_tree(&inputs, T0 + 3600.0).len();
    assert!(honest > 0);
    // Replace every sub-agent folder with a link to a copy outside.
    let mut moved = 0;
    for sid_dir in fs::read_dir(case.join("project")).unwrap().flatten() {
        let sub = sid_dir.path().join("subagents");
        if sub.is_dir() {
            let outside = tmp.path().join(format!("out{moved}"));
            fs::rename(&sub, &outside).unwrap();
            std::os::unix::fs::symlink(&outside, &sub).unwrap();
            moved += 1;
        }
    }
    assert!(moved > 0);
    let linked = build_tree(&inputs, T0 + 3600.0);
    assert!(linked.len() < honest, "sub-agents behind the link are not read: {} vs {honest}", linked.len());
    assert!(matches!(transcript::dir_contained(&projects, &case.join("project")), Ok(true)));
    // The handle check: a file opened through a linked folder resolves outside.
    let outside_file = tmp.path().join("secret.jsonl");
    fs::write(&outside_file, "{}\n").unwrap();
    let fh = fs::File::open(&outside_file).unwrap();
    assert_eq!(transcript::handle_path(&fh).unwrap(), fs::canonicalize(&outside_file).unwrap());
    assert!(transcript::open_contained(&projects, &outside_file).is_err());
    assert!(transcript::open_contained(&projects, &projects.join("case/missing.jsonl")).unwrap().is_none());
}

/// Copy the foreground case without its main-transcript tool_result (a lost SubagentStop and no
/// result yet), optionally replacing the agent's own transcript.
fn foreground_without_result(tmp: &Path, agent_jsonl: Option<&str>) -> PathBuf {
    let src = fix().join("foreground");
    let dst = tmp.join("foreground");
    let sub = "project/11111111-2222-4333-8444-555555555555/subagents";
    for rel in ["case.json".to_string(), format!("{sub}/agent-afg001.jsonl"), format!("{sub}/agent-afg001.meta.json")] {
        fs::create_dir_all(dst.join(&rel).parent().unwrap()).unwrap();
        fs::copy(src.join(&rel), dst.join(&rel)).unwrap();
    }
    if let Some(body) = agent_jsonl {
        fs::write(dst.join(format!("{sub}/agent-afg001.jsonl")), body).unwrap();
    }
    let main = "project/11111111-2222-4333-8444-555555555555.jsonl";
    let text = fs::read_to_string(src.join(main)).unwrap();
    let kept: Vec<&str> = text.lines().filter(|l| !l.contains("tool_result")).collect();
    fs::write(dst.join(main), kept.join("\n") + "\n").unwrap();
    dst
}

const AGENT_TOOL_USE: &str = r#"{"type":"user","timestamp":"2026-11-21T20:00:02Z","message":{"role":"user","content":"go"}}
{"type":"assistant","timestamp":"2026-11-21T20:00:10Z","message":{"role":"assistant","model":"claude-opus-5-5","stop_reason":"tool_use","content":[{"type":"tool_use","id":"t1","name":"Read","input":{}}],"usage":{"input_tokens":5,"output_tokens":5}}}
{"type":"user","timestamp":"2026-11-21T20:00:11Z","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"t1","content":"x"}]}}
"#;

#[test]
fn end_turn_in_the_agents_own_transcript_ends_it_without_a_stop_hook() {
    let tmp = tempfile::tempdir().unwrap();
    let body = format!(
        "{AGENT_TOOL_USE}{}\n",
        r#"{"type":"assistant","timestamp":"2026-11-21T20:00:30Z","message":{"role":"assistant","model":"claude-opus-5-5","stop_reason":"end_turn","content":[{"type":"text","text":"done"}]}}"#
    );
    let mut inp = inputs_for(&foreground_without_result(tmp.path(), Some(&body)));
    inp.hook_events = vec![json!({"event": "SubagentStart", "ts": T0 + 2.0, "agent_id": "afg001"})];
    let node = &by_id(build_tree(&inp, T0 + 3600.0))["afg001"];
    assert_eq!((node.state.as_str(), rel(node.ended)), ("done", Some(30.0)));
    // A resume (SubagentStart after that end_turn) makes it run again.
    inp.hook_events = vec![json!({"event": "SubagentStart", "ts": T0 + 50.0, "agent_id": "afg001"})];
    assert_eq!(by_id(build_tree(&inp, T0 + 3600.0))["afg001"].state, "running");
}

#[test]
fn end_turn_followed_by_more_work_is_still_running() {
    let tmp = tempfile::tempdir().unwrap();
    let body = format!(
        "{}\n{AGENT_TOOL_USE}",
        r#"{"type":"assistant","timestamp":"2026-11-21T20:00:05Z","message":{"role":"assistant","model":"claude-opus-5-5","stop_reason":"end_turn","content":[{"type":"text","text":"early"}]}}"#
    );
    let inp = inputs_for(&foreground_without_result(tmp.path(), Some(&body)));
    let node = &by_id(build_tree(&inp, T0 + 3600.0))["afg001"];
    assert_eq!((node.state.as_str(), node.ended), ("running", None));
}

#[test]
fn idle_session_stops_a_foreground_agent_without_a_result() {
    let tmp = tempfile::tempdir().unwrap();
    let mut inp = inputs_for(&foreground_without_result(tmp.path(), Some(AGENT_TOOL_USE)));
    assert_eq!(by_id(build_tree(&inp, T0 + 3600.0))["afg001"].state, "running", "turn still going");
    inp.idle = true;
    // The original case: the turn ended (Stop hook after the launch) but SubagentStop and the
    // tool_result were lost: the node must clear.
    inp.hook_events = vec![json!({"event": "Stop", "ts": T0 + 20.0})];
    let node = &by_id(build_tree(&inp, T0 + 3600.0))["afg001"];
    assert_eq!((node.state.as_str(), rel(node.ended)), ("stopped", Some(11.0)));
}

#[test]
fn idle_session_stops_it_on_a_transcript_turn_end_too() {
    // No Stop hook at all (missed): an Esc interrupt row or a turn_duration row in the main
    // transcript after the launch is the same proof.
    for row in [
        r#"{"type":"user","timestamp":"2026-11-21T20:00:30Z","message":{"role":"user","content":[{"type":"text","text":"[Request interrupted by user for tool use]"}]}}"#,
        r#"{"type":"system","subtype":"turn_duration","timestamp":"2026-11-21T20:00:30Z"}"#,
        r#"{"type":"assistant","timestamp":"2026-11-21T20:00:30Z","message":{"role":"assistant","stop_reason":"end_turn","content":[{"type":"text","text":"ok"}]}}"#,
    ] {
        let tmp = tempfile::tempdir().unwrap();
        let case = foreground_without_result(tmp.path(), Some(AGENT_TOOL_USE));
        let main = case.join("project/11111111-2222-4333-8444-555555555555.jsonl");
        let text = fs::read_to_string(&main).unwrap() + row + "\n";
        fs::write(&main, text).unwrap();
        let mut inp = inputs_for(&case);
        inp.idle = true;
        assert_eq!(by_id(build_tree(&inp, T0 + 3600.0))["afg001"].state, "stopped", "{row}");
    }
}

#[test]
fn idle_session_keeps_an_agent_launched_by_a_wake_turn_running() {
    // the normal flow: a background agent's <task-notification> wakes the idle session, and that
    // turn launches a foreground agent. The session may stay `idle` the whole turn; the last turn
    // end (Stop hook, end_turn) is older than the launch, so the agent is still running.
    let tmp = tempfile::tempdir().unwrap();
    let case = foreground_without_result(tmp.path(), Some(AGENT_TOOL_USE));
    let main = case.join("project/11111111-2222-4333-8444-555555555555.jsonl");
    let launch_and_rest = fs::read_to_string(&main).unwrap();
    let mut lines: Vec<&str> = launch_and_rest.lines().collect();
    // Before the launch (20:00:02): the previous turn's end, then the wake row.
    let before = [
        r#"{"type":"assistant","timestamp":"2026-11-21T19:59:50Z","message":{"role":"assistant","stop_reason":"end_turn","content":[{"type":"text","text":"started a bg agent"}]}}"#,
        r#"{"type":"system","subtype":"turn_duration","timestamp":"2026-11-21T19:59:50Z"}"#,
        r#"{"type":"user","timestamp":"2026-11-21T20:00:01Z","message":{"role":"user","content":"<task-notification>\n<task-id>bg1</task-id>\n<status>completed</status>\n</task-notification>"}}"#,
    ];
    lines.splice(0..1, before);
    fs::write(&main, lines.join("\n") + "\n").unwrap();
    let mut inp = inputs_for(&case);
    inp.idle = true;
    inp.hook_events = vec![json!({"event": "Stop", "ts": T0 - 10.0})];
    let node = &by_id(build_tree(&inp, T0 + 3600.0))["afg001"];
    assert_eq!((node.state.as_str(), node.ended), ("running", None));
    // No turn-end evidence at all: still running (idle alone proves nothing).
    inp.hook_events.clear();
    fs::write(&main, lines[2..].join("\n") + "\n").unwrap();
    assert_eq!(by_id(build_tree(&inp, T0 + 3600.0))["afg001"].state, "running");
    // Once that turn ends (Stop after the launch) a lost result clears it.
    inp.hook_events = vec![json!({"event": "Stop", "ts": T0 + 60.0})];
    assert_eq!(by_id(build_tree(&inp, T0 + 3600.0))["afg001"].state, "stopped");
}

#[test]
fn idle_session_keeps_a_background_agent_running() {
    // Background agents get an async tool_result at once; the idle rule must not touch them.
    let mut inp = inputs_for(&fix().join("background"));
    let before: Vec<(String, String)> = build_tree(&inp, T0 + 3600.0).into_iter().map(|n| (n.id, n.state)).collect();
    assert!(before.iter().any(|(_, s)| s == "running"), "fixture has a running background agent");
    inp.idle = true;
    let after: Vec<(String, String)> = build_tree(&inp, T0 + 3600.0).into_iter().map(|n| (n.id, n.state)).collect();
    assert_eq!(before, after);
}

#[test]
fn context_window_only_from_a_1m_model_id() {
    use tree::context_window_of;
    assert_eq!(context_window_of([Some("claude-opus-5-5[1m]"), None]), Some(1_000_000));
    assert_eq!(context_window_of([Some("opus"), Some("claude-sonnet-5-5[1M]")]), Some(1_000_000));
    assert_eq!(context_window_of([Some("opus"), Some("claude-opus-5-5")]), None);
    assert_eq!(context_window_of([None, None]), None);
    // Left out of the wire JSON when unknown (old phones and goldens unchanged); sent when known.
    let tmp = tempfile::tempdir().unwrap();
    let body = AGENT_TOOL_USE.replace("claude-opus-5-5", "claude-opus-5-5[1m]");
    let inp = inputs_for(&foreground_without_result(tmp.path(), Some(&body)));
    let node = by_id(build_tree(&inp, T0 + 3600.0)).remove("afg001").unwrap();
    assert_eq!(node.context_window, Some(1_000_000));
    assert_eq!(serde_json::to_value(&node).unwrap()["context_window"], json!(1_000_000));
    let plain = by_id(tree_of("foreground")).remove("afg001").unwrap();
    assert!(serde_json::to_value(&plain).unwrap().get("context_window").is_none());
}
