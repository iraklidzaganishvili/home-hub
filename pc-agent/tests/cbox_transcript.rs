//! cbox transcript -> Message (K1 port of web-app's tests/test_cbox_transcript.py).
//! Fixtures are web-app's scrubbed real transcripts with Windows paths (C:\Users\User\...); the
//! expected JSON was produced by the Python reference on these same files.
#![allow(dead_code)]

// Test-only include until src/cbox/mod.rs exists (K5 wires the real module tree). The modules sit at
// the test crate root, so their `super::model` paths resolve exactly as under `crate::cbox`.
#[path = "../src/cbox/model.rs"]
mod model;
#[path = "../src/cbox/transcript.rs"]
mod transcript;

use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

use model::{Event, Message};
use transcript::{SendFiles, TranscriptReader, extract_directives, send_blocked, tool_activity};
use serde_json::{Value, json};

const NAMES: [&str; 6] = ["plain", "tools_interrupt", "slash", "api_error", "send", "image"];
const WIN_HOME: &str = r"C:\Users\User";
const TERM: &[char] = &[' ', '\t', '\r', '\n', '"', '\'', '`', ']', ')', '>', ',', ';', '|'];
const C2_KEYS: [&str; 13] =
    ["id", "chatId", "seq", "role", "text", "status", "activity", "attachments", "created", "model", "error", "agents", "sites"];

fn fix() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/cbox/transcript")
}

#[derive(Default)]
struct FakeSendFiles {
    calls: Mutex<Vec<(PathBuf, String)>>,
    fail: bool,
}

impl SendFiles for FakeSendFiles {
    fn copy(&self, path: &Path, chat_id: &str) -> Result<Value, Box<dyn std::error::Error + Send + Sync>> {
        if self.fail {
            return Err(format!("disk full writing {}", path.display()).into());
        }
        let mut calls = self.calls.lock().unwrap();
        calls.push((path.to_path_buf(), chat_id.to_string()));
        Ok(json!({"id": format!("f{}", calls.len()), "name": path.file_name().unwrap().to_string_lossy(),
                  "mime": "application/pdf", "size": fs::metadata(path)?.len(), "kind": "file"}))
    }
}

/// Raw jsonl text: `C:\\Users\\User\\a\\b` (JSON-escaped) -> `<home>/a/b`, so [[send:]] finds real files.
fn to_tmp(raw: &str, home: &str) -> String {
    let esc = WIN_HOME.replace('\\', r"\\");
    // The temp home goes into JSON text, so it must be JSON-escaped too (Windows: C:\\Users\\...\\Temp).
    let home_json = serde_json::to_string(home).unwrap();
    let home = &home_json[1..home_json.len() - 1];
    let mut out = String::new();
    let mut rest = raw;
    while let Some(j) = rest.find(&esc) {
        out.push_str(&rest[..j]);
        out.push_str(home);
        let mut tail = &rest[j + esc.len()..];
        loop {
            if let Some(t) = tail.strip_prefix(r"\\") {
                out.push('/');
                tail = t;
                continue;
            }
            match tail.chars().next() {
                Some(c) if !TERM.contains(&c) && c != '\\' => {
                    out.push(c);
                    tail = &tail[c.len_utf8()..];
                }
                _ => break,
            }
        }
        rest = tail;
    }
    out.push_str(rest);
    out
}

/// Decoded string: `<home>/a/b` -> `C:\Users\User\a\b`.
fn from_tmp(s: &str, home: &str) -> String {
    let mut out = String::new();
    let mut rest = s;
    while let Some(j) = rest.find(home) {
        out.push_str(&rest[..j]);
        out.push_str(WIN_HOME);
        let mut tail = &rest[j + home.len()..];
        while let Some(c) = tail.chars().next().filter(|c| !TERM.contains(c)) {
            out.push(if c == '/' { '\\' } else { c });
            tail = &tail[c.len_utf8()..];
        }
        rest = tail;
    }
    out.push_str(rest);
    out
}

fn unwalk(v: Value, home: &str) -> Value {
    match v {
        Value::String(s) => Value::String(from_tmp(&s, home)),
        Value::Array(a) => Value::Array(a.into_iter().map(|x| unwalk(x, home)).collect()),
        Value::Object(o) => Value::Object(o.into_iter().map(|(k, x)| (k, unwalk(x, home))).collect()),
        other => other,
    }
}

fn install(name: &str, tmp: &Path) -> (PathBuf, PathBuf) {
    let home = tmp.join("home");
    fs::create_dir_all(&home).unwrap();
    let dest = tmp.join(format!("{name}.jsonl"));
    let raw = fs::read_to_string(fix().join(format!("{name}.jsonl"))).unwrap();
    fs::write(&dest, to_tmp(&raw, home.to_str().unwrap())).unwrap();
    (dest, home)
}

fn read_all(name: &str, tmp: &Path, files: Option<Arc<dyn SendFiles>>) -> TranscriptReader {
    let (path, home) = install(name, tmp);
    let mut reader = TranscriptReader::new(path, "chat-1", files, Some(home));
    reader.poll();
    reader
}

fn expected(name: &str) -> Value {
    serde_json::from_str(&fs::read_to_string(fix().join(format!("{name}.expected.json"))).unwrap()).unwrap()
}

fn summary(reader: &mut TranscriptReader) -> Value {
    let home = reader.home.to_str().unwrap().to_string();
    let got = json!({
        "title": reader.title(),
        "events": reader.events.iter().map(Event::kind).collect::<Vec<_>>(),
        "messages": reader.messages(),
    });
    unwalk(got, &home)
}

fn setup_send_home(tmp: &Path) {
    let home = tmp.join("home");
    fs::create_dir_all(home.join("proj")).unwrap();
    fs::write(home.join("proj/report.pdf"), b"%PDF-1.4").unwrap();
    fs::create_dir_all(home.join(".ssh")).unwrap();
    fs::write(home.join(".ssh/id_ed25519"), "not a key").unwrap();
    fs::write(home.join("proj/.env.local"), "X=1").unwrap();
}

#[test]
fn golden() {
    for name in NAMES {
        let tmp = tempfile::tempdir().unwrap();
        let files: Option<Arc<dyn SendFiles>> = if name == "send" {
            setup_send_home(tmp.path());
            Some(Arc::new(FakeSendFiles::default()))
        } else {
            None
        };
        let mut reader = read_all(name, tmp.path(), files);
        let mut got = summary(&mut reader);
        // The goldens are the Python reference's C2Message fields; the blocks wire (plan 3.1, not
        // in the reference) is checked by its own tests.
        for msg in got["messages"].as_array_mut().unwrap() {
            let obj = msg.as_object_mut().unwrap();
            obj.remove("blocks");
            obj.remove("worked_secs");
        }
        for msg in got["messages"].as_array().unwrap() {
            let keys: Vec<&str> = msg.as_object().unwrap().keys().map(String::as_str).collect();
            let mut want = C2_KEYS.to_vec();
            want.sort();
            let mut keys = keys;
            keys.sort();
            assert_eq!(keys, want, "{name}");
            assert_eq!(msg["chatId"], "chat-1");
        }
        assert_eq!(got, expected(name), "golden mismatch: {name}");
    }
}

#[test]
fn fixtures_are_scrubbed_and_windows() {
    for entry in fs::read_dir(fix()).unwrap() {
        let path = entry.unwrap().path();
        let text = fs::read_to_string(&path).unwrap();
        assert!(!text.contains("sk-ant") && !text.contains("@gmail.com") && !text.contains("accountUuid"));
        assert!(!text.contains("/home/"), "{}: unix home path", path.display());
    }
    assert!(fs::read_to_string(fix().join("tools_interrupt.jsonl")).unwrap().contains(r"C:\\Users\\User\\"));
}

#[test]
fn partial_lines_any_cut() {
    for name in NAMES {
        let tmp = tempfile::tempdir().unwrap();
        let (src, home) = install(name, tmp.path());
        let data = fs::read(&src).unwrap();
        let mut full = TranscriptReader::new(&src, "chat-1", None, Some(home.clone()));
        full.poll();
        let path = tmp.path().join("growing.jsonl");
        fs::write(&path, b"").unwrap();
        let mut reader = TranscriptReader::new(&path, "chat-1", None, Some(home));
        let mut seen = std::collections::HashMap::<String, Message>::new();
        let (mut start, mut step) = (0usize, 7usize);
        while start < data.len() {
            let end = (start + step).min(data.len());
            fs::OpenOptions::new().append(true).open(&path).unwrap().write_all(&data[start..end]).unwrap();
            start = end;
            for msg in reader.poll() {
                seen.insert(msg.id.clone(), msg);
            }
            step = step * 37 % 1013 + 1;
        }
        let want = full.messages();
        assert_eq!(reader.messages(), want, "{name}");
        assert_eq!(want.iter().map(|m| seen[&m.id].clone()).collect::<Vec<_>>(), want, "{name}");
        assert!(reader.poll().is_empty());
    }
}

fn entries(path: &Path, items: &[Value]) {
    let mut fh = fs::OpenOptions::new().create(true).append(true).open(path).unwrap();
    for item in items {
        writeln!(fh, "{item}").unwrap();
    }
}

fn user(uid: &str, content: Value) -> Value {
    json!({"type": "user", "uuid": uid, "timestamp": "2026-11-21T10:00:00Z",
           "message": {"role": "user", "content": content}})
}

fn with(mut v: Value, k: &str, x: Value) -> Value {
    v[k] = x;
    v
}

fn assistant(uid: &str, blocks: Value, stop: Value) -> Value {
    json!({"type": "assistant", "uuid": uid, "timestamp": "2026-11-21T10:00:01Z",
           "message": {"id": format!("m-{uid}"), "role": "assistant", "model": "claude-sonnet-5-5",
                       "content": blocks, "stop_reason": stop}})
}

fn text(t: &str) -> Value {
    json!([{"type": "text", "text": t}])
}

#[test]
fn multibyte_split_mid_codepoint() {
    let tmp = tempfile::tempdir().unwrap();
    let raw = format!("{}\n", user("u1", json!("გამარჯობა 🖼 hi")));
    let raw = raw.as_bytes();
    let cut = raw.windows(4).position(|w| w == "🖼".as_bytes()).unwrap() + 2;
    let path = tmp.path().join("t.jsonl");
    fs::write(&path, &raw[..cut]).unwrap();
    let mut reader = TranscriptReader::new(&path, "c", None, None);
    assert!(reader.poll().is_empty());
    fs::OpenOptions::new().append(true).open(&path).unwrap().write_all(&raw[cut..]).unwrap();
    let msgs = reader.poll();
    assert_eq!(msgs.len(), 1);
    assert_eq!(msgs[0].text, "გამარჯობა 🖼 hi");
}

#[test]
fn repoll_is_idempotent() {
    for name in NAMES {
        let tmp = tempfile::tempdir().unwrap();
        let mut reader = read_all(name, tmp.path(), Some(Arc::new(FakeSendFiles::default())));
        let before = reader.messages();
        assert!(reader.poll().is_empty());
        assert!(reader.poll().is_empty());
        assert_eq!(reader.messages(), before);
    }
}

#[test]
fn poll_returns_only_changed() {
    let tmp = tempfile::tempdir().unwrap();
    let (src, home) = install("tools_interrupt", tmp.path());
    let text = fs::read_to_string(src).unwrap();
    let lines: Vec<&str> = text.split_inclusive('\n').collect();
    let path = tmp.path().join("live.jsonl");
    let cut = lines.iter().position(|l| l.contains("\"stop_hook_summary\"")).unwrap();
    fs::write(&path, lines[..cut].concat()).unwrap();
    let mut reader = TranscriptReader::new(&path, "chat-1", None, Some(home));
    let first = reader.poll();
    assert_eq!(first.iter().map(|m| m.seq).collect::<Vec<_>>(), [1, 2]);
    assert_eq!(first.last().unwrap().status, "streaming");
    entries_raw(&path, lines[cut]);
    let changed = reader.poll();
    assert_eq!(changed.len(), 1);
    assert!(changed[0].seq == 2 && changed[0].status == "done");
    entries_raw(&path, &lines[cut + 1..].concat());
    // 2 again: the turn_duration right after the stop hook gives it `worked_secs` (plan 3.5).
    let changed = reader.poll();
    assert_eq!(changed.iter().map(|m| m.seq).collect::<Vec<_>>(), [2, 3, 4]);
    assert_eq!(changed[0].worked_secs, Some(36));
}

fn entries_raw(path: &Path, s: &str) {
    fs::OpenOptions::new().append(true).open(path).unwrap().write_all(s.as_bytes()).unwrap();
}

#[test]
fn working_override() {
    let tmp = tempfile::tempdir().unwrap();
    let mut reader = read_all("plain", tmp.path(), None);
    assert_eq!(reader.messages().last().unwrap().status, "done");
    reader.working = Some(true);
    let msgs = reader.poll();
    assert_eq!(msgs.len(), 1);
    assert_eq!(msgs[0].status, "streaming");
    reader.working = Some(false);
    assert_eq!(reader.poll()[0].status, "done");
    // stopped/error win over working
    let tmp2 = tempfile::tempdir().unwrap();
    let mut stopped = read_all("tools_interrupt", tmp2.path(), None);
    stopped.working = Some(true);
    assert_eq!(stopped.messages().last().unwrap().status, "stopped");
}

#[test]
fn ids_stable_across_rereads() {
    let tmp = tempfile::tempdir().unwrap();
    let a = read_all("tools_interrupt", tmp.path(), None).messages();
    let b = read_all("tools_interrupt", tmp.path(), None).messages();
    assert_eq!(a.iter().map(|m| &m.id).collect::<Vec<_>>(), b.iter().map(|m| &m.id).collect::<Vec<_>>());
    assert_eq!(a[1].id, "4dc8de66-712c-4b5b-b518-6ae50a9a70f1"); // first assistant entry of the group
}

#[test]
fn truncation_restarts() {
    let tmp = tempfile::tempdir().unwrap();
    let (src, home) = install("plain", tmp.path());
    let path = tmp.path().join("t.jsonl");
    fs::copy(&src, &path).unwrap();
    let mut reader = TranscriptReader::new(&path, "c", None, Some(home));
    assert_eq!(reader.poll().len(), 2);
    fs::write(&path, "").unwrap();
    reader.poll();
    fs::copy(&src, &path).unwrap();
    assert!(reader.poll().is_empty()); // same content again: nothing changed
    assert_eq!(reader.messages().len(), 2);
}

#[test]
fn missing_file_and_garbage_lines() {
    let tmp = tempfile::tempdir().unwrap();
    let mut reader = TranscriptReader::new(tmp.path().join("nope.jsonl"), "c", None, None);
    assert!(reader.poll().is_empty() && reader.messages().is_empty());
    let path = tmp.path().join("g.jsonl");
    fs::write(&path, "not json\n[1,2]\n{\"type\":\"user\",\"uuid\":\"u\",\"message\":{\"content\":\"hi\"}}\n").unwrap();
    let mut reader = TranscriptReader::new(&path, "c", None, None);
    assert_eq!(reader.poll().iter().map(|m| m.text.as_str()).collect::<Vec<_>>(), ["hi"]);
}

#[test]
fn non_messages_are_skipped() {
    let tmp = tempfile::tempdir().unwrap();
    let path = tmp.path().join("t.jsonl");
    entries(&path, &[
        user("u1", json!("real prompt")),
        with(user("m1", json!("<system-reminder>x</system-reminder>")), "isMeta", json!(true)),
        with(user("s1", json!("side")), "isSidechain", json!(true)),
        with(assistant("sa", text("sidechain"), json!("end_turn")), "isSidechain", json!(true)),
        user("t1", json!("<task-notification>\n<tool-use-id>x</tool-use-id>\n</task-notification>")),
        with(user("c1", json!("summary")), "isCompactSummary", json!(true)),
        assistant("a1", json!([{"type": "tool_use", "id": "tu", "name": "Read",
                                "input": {"file_path": r"C:\x\y.py"}}]), json!("tool_use")),
        user("r1", json!([{"type": "tool_result", "tool_use_id": "tu", "content": "ok"}])),
        assistant("a2", json!([{"type": "thinking", "thinking": "secret thoughts"}, {"type": "text", "text": "answer"}]),
                  json!("end_turn")),
        json!({"type": "system", "subtype": "turn_duration", "uuid": "sy"}),
    ]);
    let msgs = TranscriptReader::new(&path, "c", None, None).poll();
    assert_eq!(
        msgs.iter().map(|m| (m.role.as_str(), m.text.as_str())).collect::<Vec<_>>(),
        [("user", "real prompt"), ("assistant", "answer")]
    );
    assert_eq!(msgs[1].id, "a1");
    assert_eq!(msgs[1].activity, ["📖 reading y.py"]);
    assert_eq!(msgs[1].status, "done");
    assert!(!serde_json::to_string(&msgs).unwrap().contains("secret thoughts"));
}

#[test]
fn synthetic_no_response_is_not_shown() {
    // A background-task notification turn that Claude ends with no text: Claude Code writes a
    // `<synthetic>` "No response requested." It must not land at the bottom of the last reply.
    let tmp = tempfile::tempdir().unwrap();
    let path = tmp.path().join("t.jsonl");
    entries(&path, &[
        user("u1", json!("go")),
        assistant("a1", text("Started the tests."), json!("end_turn")),
        json!({"type": "system", "subtype": "turn_duration", "uuid": "sy1", "durationMs": 1000}),
        user("t1", json!("<task-notification>\n<status>completed</status>\n</task-notification>")),
        with(assistant("a2", text("No response requested."), json!("end_turn")), "message",
             json!({"role": "assistant", "model": "<synthetic>", "content": text("No response requested."),
                    "stop_reason": "end_turn"})),
        json!({"type": "system", "subtype": "turn_duration", "uuid": "sy2", "durationMs": 10}),
        // Empty turn right after a prompt: no empty reply bubble either.
        user("u2", json!("ok")),
        with(assistant("a3", text("No response requested."), json!("end_turn")), "message",
             json!({"role": "assistant", "model": "<synthetic>", "content": text("No response requested.")})),
    ]);
    let msgs = TranscriptReader::new(&path, "c", None, None).poll();
    assert_eq!(
        msgs.iter().map(|m| (m.role.as_str(), m.text.as_str())).collect::<Vec<_>>(),
        [("user", "go"), ("assistant", "Started the tests."), ("user", "ok")]
    );
    assert_eq!(msgs[1].status, "done");
}

#[test]
fn bash_mode_and_system_local_command() {
    let tmp = tempfile::tempdir().unwrap();
    let path = tmp.path().join("t.jsonl");
    entries(&path, &[
        user("b1", json!("<bash-input>git status</bash-input>")),
        user("b2", json!("<bash-stdout>clean</bash-stdout><bash-stderr></bash-stderr>")),
        json!({"type": "system", "subtype": "local_command", "uuid": "l1",
               "content": "<command-name>/remote-control</command-name>\n<command-args></command-args>"}),
        json!({"type": "system", "subtype": "local_command", "uuid": "l2",
               "content": "<local-command-stdout></local-command-stdout>"}),
        user("u1", json!("go")),
        assistant("a1", text("ok"), json!("end_turn")),
    ]);
    let msgs = TranscriptReader::new(&path, "c", None, None).poll();
    assert_eq!(msgs[1].activity, ["💻 git status", "⌘ /remote-control"]);
}

#[test]
fn interrupt_before_any_reply() {
    let tmp = tempfile::tempdir().unwrap();
    let path = tmp.path().join("t.jsonl");
    entries(&path, &[user("u1", json!("go")), user("i1", text("[Request interrupted by user for tool use]"))]);
    let mut reader = TranscriptReader::new(&path, "c", None, None);
    assert_eq!(reader.poll().iter().map(|m| m.role.as_str()).collect::<Vec<_>>(), ["user"]);
    assert!(matches!(reader.events.last(), Some(Event::Interrupted { id: None, .. })));
}

#[test]
fn previous_streaming_message_settles_when_next_prompt_arrives() {
    let tmp = tempfile::tempdir().unwrap();
    let path = tmp.path().join("t.jsonl");
    entries(&path, &[user("u1", json!("one")), assistant("a1", text("partial"), Value::Null)]);
    let mut reader = TranscriptReader::new(&path, "c", None, None);
    assert_eq!(reader.poll().last().unwrap().status, "streaming");
    entries(&path, &[user("u2", json!("two"))]);
    let changed = reader.poll();
    assert_eq!(
        changed.iter().map(|m| (m.id.as_str(), m.status.as_str())).collect::<Vec<_>>(),
        [("a1", "done"), ("u2", "done")]
    );
}

// ---- [[send:]] ----

/// `fs::canonicalize` without Windows' `\\?\` verbatim prefix (what the reader hands to SendFiles).
fn resolved(path: &Path) -> PathBuf {
    let path = fs::canonicalize(path).unwrap();
    #[cfg(windows)]
    if let Some(rest) = path.to_string_lossy().strip_prefix(r"\\?\") {
        return PathBuf::from(rest);
    }
    path
}

fn send_reader(tmp: &Path, body: &str, files: Option<Arc<dyn SendFiles>>) -> TranscriptReader {
    let home = tmp.join("home");
    fs::create_dir_all(&home).unwrap();
    let path = tmp.join("t.jsonl");
    entries(&path, &[user("u1", json!("send it")), assistant("a1", text(body), json!("end_turn"))]);
    TranscriptReader::new(&path, "chat-9", files, Some(home))
}

#[cfg(unix)]
#[test]
fn send_symlink_into_ssh_refused() {
    let tmp = tempfile::tempdir().unwrap();
    let files = Arc::new(FakeSendFiles::default());
    let home = tmp.path().join("home");
    fs::create_dir_all(home.join(".ssh")).unwrap();
    fs::write(home.join(".ssh/id"), "k").unwrap();
    std::os::unix::fs::symlink(home.join(".ssh/id"), home.join("innocent.txt")).unwrap();
    let mut reader = send_reader(tmp.path(), &format!("[[send:{}/innocent.txt]]", home.display()), Some(files.clone()));
    let msg = reader.poll().remove(1);
    assert!(files.calls.lock().unwrap().is_empty() && msg.attachments.is_empty());
    assert_eq!(msg.activity, ["⛔ not sending innocent.txt"]);
}

#[test]
fn send_missing_dir_and_copy_failure() {
    let tmp = tempfile::tempdir().unwrap();
    let home = tmp.path().join("home");
    fs::create_dir_all(home.join("d")).unwrap();
    fs::write(home.join("f.txt"), "x").unwrap();
    let h = home.display();
    let body = format!("[[send:{h}/missing.txt]]\n[[send:{h}/d]]\n[[send:{h}/f.txt]]");
    let boom = Arc::new(FakeSendFiles { fail: true, ..Default::default() });
    let mut reader = send_reader(tmp.path(), &body, Some(boom));
    let msg = reader.poll().remove(1);
    assert!(msg.text.is_empty() && msg.attachments.is_empty());
    assert_eq!(msg.activity, ["⛔ not sending missing.txt", "⛔ not sending d", "⛔ not sending f.txt"]);
    assert!(!serde_json::to_string(&msg).unwrap().contains("disk full"));
}

#[test]
fn send_copied_once_across_polls() {
    let tmp = tempfile::tempdir().unwrap();
    let files = Arc::new(FakeSendFiles::default());
    let home = tmp.path().join("home");
    fs::create_dir_all(&home).unwrap();
    fs::write(home.join("a.png"), b"png").unwrap();
    let mut reader = send_reader(tmp.path(), &format!("look\n[[send:{}/a.png]]", home.display()), Some(files.clone()));
    reader.poll();
    reader.working = Some(true);
    reader.poll();
    reader.messages();
    let calls = files.calls.lock().unwrap().clone();
    assert_eq!(calls.len(), 1);
    assert_eq!(calls[0], (resolved(&home.join("a.png")), "chat-9".to_string()));
    assert_eq!(reader.messages()[1].attachments[0]["id"], "f1");
}

#[test]
fn send_without_files_strips_lines() {
    let tmp = tempfile::tempdir().unwrap();
    let mut reader = send_reader(tmp.path(), "hi\n[[send:C:\\Windows\\win.ini]]", None);
    let msg = reader.poll().remove(1);
    assert!(msg.text == "hi" && msg.attachments.is_empty());
}

#[test]
fn send_blocked_paths() {
    let tmp = tempfile::tempdir().unwrap();
    let home = tmp.path();
    for rel in [".ssh/id", ".claude/.credentials.json", ".claude-2/settings.json", ".config/web-app/token", "proj/.env",
                "proj/.credentials", ".netrc", ".claude.json", "notes/secrets.md", ".gnupg/k",
                "AppData/Local/home-hub/config.json", "proj/Secret-Plans.txt"] {
        assert!(send_blocked(&home.join(rel), home), "{rel}");
    }
    assert!(!send_blocked(&home.join("proj").join("report.pdf"), home));
    #[cfg(unix)]
    assert!(send_blocked(Path::new("/proc/self/environ"), home));
}

#[test]
fn extract_directives_fences_and_lists() {
    let mut text = String::from(
        "a\n[[send:/x/1]]\n- item\n  ```\n  [[send:/x/in-list-fence]]\n  ```\n~~~\n[[site:/x/s]]\n~~~\n[[site:/x/site]]\n",
    );
    for i in 0..20 {
        text.push_str(&format!("[[send:/x/{i}]]\n"));
    }
    let (clean, sends, sites) = extract_directives(&text);
    assert_eq!(sends[0], "/x/1");
    assert_eq!(sends.len(), 10);
    assert_eq!(sites, ["/x/site"]);
    assert!(clean.contains("[[send:/x/in-list-fence]]") && clean.contains("[[site:/x/s]]"));
    assert!(!clean.contains("[[send:/x/1]]"));
    let (clean, sends, _) = extract_directives("ok\r\n[[send: C:\\Users\\User\\r.pdf ]]\r\n```\n[[send:C:\\no]]\n```");
    assert_eq!(sends, [r"C:\Users\User\r.pdf"]);
    assert_eq!(clean, "ok\n```\n[[send:C:\\no]]\n```");
}

// ---- activity wording (must match claude-app) ----

#[test]
fn tool_activity_wording() {
    let y80 = "y".repeat(80);
    let cases: Vec<(&str, Value, String)> = vec![
        ("Bash", json!({"command": "ls -la\nmore", "description": ""}), "💻 ls -la".into()),
        ("Bash", json!({"command": "x", "description": "List files"}), "💻 List files".into()),
        ("Read", json!({"file_path": "/a/b/c.py"}), "📖 reading c.py".into()),
        ("Read", json!({"file_path": r"C:\Users\User\proj\main.rs"}), "📖 reading main.rs".into()),
        ("Write", json!({"file_path": "/a/new.md"}), "✏️ writing new.md".into()),
        ("Edit", json!({"file_path": r"C:\a\old.md"}), "✏️ editing old.md".into()),
        ("NotebookEdit", json!({"notebook_path": "/a/n.ipynb"}), "✏️ editing n.ipynb".into()),
        ("Grep", json!({"pattern": "foo.*bar"}), "🔎 searching `foo.*bar`".into()),
        ("WebFetch", json!({"url": "https://example.com/page"}), "🌐 opening example.com/page".into()),
        ("WebSearch", json!({"query": "arch linux"}), "🌐 searching the web: arch linux".into()),
        ("Agent", json!({"description": "backend slice"}), "🤖 agent: backend slice".into()),
        ("Task", json!({"description": "x"}), "🤖 agent: x".into()),
        ("ToolSearch", json!({}), "🧰 loading tools".into()),
        ("mcp__context__read_doc", json!({"path": "user/projects/a.md"}), "📚 reading doc projects/a.md".into()),
        ("mcp__context__grep_docs", json!({"pattern": "x"}), "📚 searching docs x".into()),
        ("mcp__github__get_me", json!({}), "🔌 github: get_me".into()),
        ("mcp__x", json!({}), "🔌 mcp__x".into()),
        ("Monitor", json!({}), "⚙️ Monitor".into()),
        ("Bash", json!({"description": y80}), format!("💻 {}…", "y".repeat(59))),
    ];
    for (name, inp, line) in cases {
        assert_eq!(tool_activity(name, &inp), line, "{name} {inp}");
    }
}

#[test]
fn tool_activity_bad_input() {
    assert_eq!(tool_activity("Read", &Value::Null), "📖 reading ");
    assert_eq!(tool_activity("", &json!({})), "⚙️ tool");
}

#[test]
fn iso_timestamps_match_python() {
    use model::iso_ts;
    // Values from datetime.fromisoformat(...).timestamp() on Python 3.14.
    assert_eq!(iso_ts("2026-11-21T10:00:00Z"), Some(1795255200.0));
    assert_eq!(iso_ts("2026-11-21T10:00:00.123Z"), Some(1795255200.123));
    assert_eq!(iso_ts("2026-11-21T12:00:00.5+02:00"), Some(1795255200.5));
    assert_eq!(iso_ts("1970-01-01"), Some(0.0));
    assert_eq!(iso_ts("2026-02-30T00:00:00Z"), None);
    assert_eq!(iso_ts("nope"), None);
}

#[test]
fn guarded_reader_refuses_links_and_outside_paths_at_read_time() {
    let tmp = tempfile::tempdir().unwrap();
    let projects = tmp.path().join("projects");
    let folder = projects.join("proj");
    fs::create_dir_all(&folder).unwrap();
    let line = r#"{"type":"user","uuid":"u1","timestamp":"2026-11-21T20:00:00Z","message":{"role":"user","content":"hi"}}"#;
    let path = folder.join("s1.jsonl");
    // Not written yet: nothing, no error.
    assert_eq!(transcript::contained(&projects, &path).unwrap(), false);
    fs::write(&path, format!("{line}\n")).unwrap();
    let mut ok = TranscriptReader::new(&path, "c", None, Some(tmp.path().to_path_buf()));
    ok.guard = Some(projects.clone());
    assert_eq!(ok.poll().len(), 1, "a plain file inside projects reads");
    #[cfg(unix)]
    {
        // The file is swapped for a link to a file outside after validation: the next read refuses.
        let outside = tmp.path().join("secret.jsonl");
        fs::write(&outside, format!("{line}\n{}\n", line.replace("u1", "u2"))).unwrap();
        let linked = folder.join("s2.jsonl");
        std::os::unix::fs::symlink(&outside, &linked).unwrap();
        assert!(transcript::contained(&projects, &linked).is_err());
        let mut bad = TranscriptReader::new(&linked, "c", None, Some(tmp.path().to_path_buf()));
        bad.guard = Some(projects.clone());
        assert!(bad.poll().is_empty(), "a symlinked transcript is never opened");
        // A linked folder too.
        let out_dir = tmp.path().join("elsewhere");
        fs::create_dir_all(&out_dir).unwrap();
        fs::write(out_dir.join("s3.jsonl"), format!("{line}\n")).unwrap();
        std::os::unix::fs::symlink(&out_dir, projects.join("linked")).unwrap();
        assert!(transcript::contained(&projects, &projects.join("linked").join("s3.jsonl")).is_err());
        // A metadata error (unreadable folder) fails closed rather than "not written yet".
        use std::os::unix::fs::PermissionsExt;
        let locked = projects.join("locked");
        fs::create_dir_all(&locked).unwrap();
        fs::set_permissions(&locked, fs::Permissions::from_mode(0o000)).unwrap();
        let r = transcript::contained(&projects, &locked.join("s4.jsonl"));
        fs::set_permissions(&locked, fs::Permissions::from_mode(0o755)).unwrap();
        if unsafe { libc_geteuid() } != 0 {
            assert!(r.is_err(), "{r:?}");
        }
    }
}

#[cfg(unix)]
unsafe extern "C" {
    #[link_name = "geteuid"]
    fn libc_geteuid() -> u32;
}
