//! Computer-session discovery (pid files → alive filter → WezTerm pane mapping).
//! Fixtures under `tests/fixtures/discover/` are built from pc's probe logs (p1-p4, 2026-11-22),
//! scrubbed: pipe names replaced, transcript bodies synthetic, the `.key` file holds no token.
//! Fixture dirs are named `dot-claude*` / `dot-local` (git ignores `.claude/`) and copied into a
//! temp home with the leading `dot-` turned into `.`.
#![allow(dead_code)]

#[path = "../src/cbox/pidfile.rs"]
mod pidfile;
#[path = "../src/cbox/wezpane.rs"]
mod wezpane;
#[path = "../src/cbox/discover.rs"]
mod discover;

use std::cell::RefCell;
use std::collections::{HashMap, HashSet};
use std::fs;
use std::path::{Path, PathBuf};

use discover::{Attach, TitleCache, TitleInfo};
use pidfile::{ProcInfo, ProcTable};
use wezpane::{CliRunner, Pane, Wez};

const FIX: &str = concat!(env!("CARGO_MANIFEST_DIR"), "/tests/fixtures/discover");
const S30852: &str = "92fbf4a6-4538-45f2-8b0f-23d031b0ea06";
const S81152: &str = "c0120708-77f6-4377-b7f0-2e6db999126f";
const S24120: &str = "b1b26dd4-be6f-48bc-81e0-74a4d5624102";

// ------------------------------------------------------------------ fakes

fn copy_tree(from: &Path, to: &Path) {
    fs::create_dir_all(to).unwrap();
    for e in fs::read_dir(from).unwrap().flatten() {
        let name = e.file_name().to_string_lossy().into_owned();
        let name = name.strip_prefix("dot-").map(|n| format!(".{n}")).unwrap_or(name);
        if e.file_type().unwrap().is_dir() {
            copy_tree(&e.path(), &to.join(name));
        } else {
            fs::copy(e.path(), to.join(name)).unwrap();
        }
    }
}

fn home() -> tempfile::TempDir {
    let d = tempfile::tempdir().unwrap();
    copy_tree(&Path::new(FIX).join("home"), d.path());
    d
}

#[derive(Clone, Default)]
struct FakeProcs {
    rows: Vec<ProcInfo>,
    created: HashMap<u32, u64>,
}

impl FakeProcs {
    fn add(&mut self, pid: u32, ppid: u32, name: &str, created: u64) -> &mut Self {
        self.rows.push(ProcInfo { pid, ppid, name: name.into() });
        self.created.insert(pid, created);
        self
    }
    fn remove(&mut self, pid: u32) -> &mut Self {
        self.rows.retain(|r| r.pid != pid);
        self.created.remove(&pid);
        self
    }
}

impl ProcTable for FakeProcs {
    fn processes(&self) -> Vec<ProcInfo> {
        self.rows.clone()
    }
    fn created(&self, pid: u32) -> Option<u64> {
        self.created.get(&pid).copied()
    }
}

/// pc's process tree from p2.log: claude ← pwsh ← wezterm-mux-server:11488 (parent gone).
fn comp_procs() -> FakeProcs {
    let mut p = FakeProcs::default();
    p.add(11488, 10072, "wezterm-mux-server.exe", 134390000000000000)
        .add(50084, 900, "wezterm-gui.exe", 134398700000000000)
        .add(13404, 11488, "pwsh.exe", 134398788100000000)
        .add(30852, 13404, "claude.exe", 134398788166442276)
        .add(80648, 11488, "pwsh.exe", 134398659200000000)
        .add(81152, 80648, "claude.exe", 134398659234885838)
        .add(69284, 11488, "pwsh.exe", 134396999990000000)
        .add(24120, 69284, "claude.exe", 134397000000000000)
        // bg daemons + sdk-cli children: alive, but not computer sessions
        .add(30632, 11488, "claude.exe", 134390000000000000)
        .add(57728, 5052, "claude.exe", 134398600000000000)
        .add(54684, 57728, "claude.exe", 134398650000000000)
        .add(66648, 54684, "claude.exe", 134398700000000000)
        .add(16644, 17268, "node.exe", 134398400000000000)
        .add(59132, 16644, "claude.exe", 134398500000000000)
        .add(78768, 16644, "claude.exe", 134398510000000000)
        // 22222 is running, but it is a newer process than the pid file's procStart (pid reused)
        .add(22222, 13404, "claude.exe", 134398800000000000);
    p
}

/// Answers `wezterm cli` like the user's WezTerm; only `live` sockets answer. Records every call.
struct FakeCli {
    live: RefCell<HashSet<PathBuf>>,
    list: String,
    texts: HashMap<u64, String>,
    calls: RefCell<Vec<(PathBuf, Vec<String>)>>,
}

impl FakeCli {
    fn new(live: &[PathBuf], list: String) -> Self {
        let pane8 = fs::read_to_string(Path::new(FIX).join("pane-8.txt")).unwrap();
        FakeCli {
            live: RefCell::new(live.iter().cloned().collect()),
            list,
            texts: HashMap::from([(8, pane8)]),
            calls: RefCell::default(),
        }
    }
    fn pc(home: &Path) -> Self {
        Self::new(&[sock(home, "gui-sock-50084"), sock(home, "sock")], fixture_list())
    }
    fn calls_of(&self, verb: &str) -> usize {
        self.calls.borrow().iter().filter(|(_, a)| a.get(2).map(String::as_str) == Some(verb)).count()
    }
}

impl CliRunner for FakeCli {
    fn run(&self, socket: &Path, args: &[&str]) -> Result<String, String> {
        assert_eq!(&args[..2], &["cli", "--no-auto-start"], "every call must carry --no-auto-start");
        for banned in ["send-text", "activate-pane", "activate-tab", "spawn", "kill-pane", "set-tab-title"] {
            assert!(!args.contains(&banned), "discovery must only read: {banned}");
        }
        self.calls.borrow_mut().push((socket.to_path_buf(), args.iter().map(|s| s.to_string()).collect()));
        if !self.live.borrow().contains(socket) {
            return Err("failed to connect".into());
        }
        match args[2] {
            "list" => Ok(self.list.clone()),
            "get-text" => {
                let id: u64 = args[4].parse().unwrap();
                Ok(self.texts.get(&id).cloned().unwrap_or_else(|| format!("PS C:\\Users\\User> pane {id}\n")))
            }
            v => Err(format!("unexpected verb {v}")),
        }
    }
}

fn sock(home: &Path, name: &str) -> PathBuf {
    wezpane::wez_dir(home).join(name)
}

fn fixture_list() -> String {
    fs::read_to_string(Path::new(FIX).join("wez-list.json")).unwrap()
}

fn list_with_titles(titles: &[(u64, &str)]) -> String {
    let panes: Vec<serde_json::Value> = titles
        .iter()
        .map(|(id, t)| serde_json::json!({"window_id": 0, "tab_id": id, "pane_id": id, "workspace": "default", "title": t, "tty_name": null}))
        .collect();
    serde_json::to_string(&panes).unwrap()
}

fn run(home: &Path, own: &[u32], procs: &FakeProcs, cli: &FakeCli) -> Vec<discover::ComputerSession> {
    let own: HashSet<u32> = own.iter().copied().collect();
    discover::discover(home, &own, procs, cli, &mut TitleCache::new())
}

fn sids(v: &[discover::ComputerSession]) -> Vec<&str> {
    let mut s: Vec<&str> = v.iter().map(|c| c.session_id.as_str()).collect();
    s.sort();
    s
}

// ------------------------------------------------------------------ pid files

#[test]
fn pid_files_parse_both_dirs_and_never_the_key_file() {
    let h = home();
    let all = pidfile::read_all(h.path());
    assert_eq!(all.len(), 10, "9 in .claude-2 + 1 in .claude");
    assert!(all.iter().all(|e| e.file.extension().and_then(|x| x.to_str()) == Some("json")));
    assert!(!all.iter().any(|e| e.session_id.as_deref() == Some("keyfile0-0000-4000-8000-000000000000")));
    let e = all.iter().find(|e| e.pid == Some(30852)).unwrap();
    assert_eq!(e.session_id.as_deref(), Some(S30852));
    assert_eq!(e.proc_start, Some(134398788166442276), "procStart is a string in the file");
    assert_eq!(e.kind.as_deref(), Some("interactive"));
    assert_eq!(e.entrypoint.as_deref(), Some("cli"));
    assert_eq!(e.status.as_deref(), Some("idle"));
    assert_eq!(e.updated_at, Some(1795405409405));
    assert_eq!(e.config_dir, h.path().join(".claude-2"));
    assert!(!pidfile::is_pidfile_name("30852.0f1e2d3c.key"));
    assert!(!pidfile::is_pidfile_name("30852.key.json"));
    assert!(pidfile::is_pidfile_name("30852.json"));
}

#[test]
fn missing_and_mistyped_fields_read_as_absent() {
    let p = Path::new("x.json");
    let e = pidfile::parse(r#"{"pid":7}"#, p, p).unwrap();
    assert_eq!(e.pid, Some(7));
    assert!(e.session_id.is_none() && e.cwd.is_none() && e.kind.is_none() && e.proc_start.is_none());
    assert!(e.waiting_for.is_none() && e.status_updated_at.is_none() && e.name.is_none());
    let e = pidfile::parse(r#"{"pid":"9","procStart":134,"kind":5,"waitingFor":"input needed","updatedAt":"x"}"#, p, p).unwrap();
    assert_eq!((e.pid, e.proc_start, e.kind, e.updated_at), (Some(9), Some(134), None, None));
    assert_eq!(e.waiting_for.as_deref(), Some("input needed"));
    assert!(pidfile::parse("[1,2]", p, p).is_none());
    assert!(pidfile::parse("{broken", p, p).is_none());
    // A no-procStart file of a running claude.exe under WezTerm still shows up, named by fallback.
    let h = home();
    let mut procs = comp_procs();
    procs.add(44444, 13404, "claude.exe", 134398790000000000);
    let cli = FakeCli::pc(h.path());
    let got = run(h.path(), &[], &procs, &cli);
    let old = got.iter().find(|c| c.pid == 44444).expect("old-format file found");
    assert_eq!(old.name, "Claude chat");
    assert_eq!(old.attach, Attach::ReadOnly);
    assert_eq!((old.started_at, old.status.as_deref()), (None, None));
}

#[test]
fn dead_and_reused_pid_files_are_filtered() {
    let h = home();
    let procs = comp_procs();
    let got = run(h.path(), &[], &procs, &FakeCli::pc(h.path()));
    assert!(!got.iter().any(|c| c.pid == 11111), "pid not running");
    assert!(!got.iter().any(|c| c.pid == 22222), "pid running but created at another time");
    let mut gone = comp_procs();
    gone.remove(81152);
    let got = run(h.path(), &[], &gone, &FakeCli::pc(h.path()));
    assert_eq!(sids(&got), vec![S30852, S24120], "sorted: 92fb… < b1b2…");
}

#[test]
fn sdk_cli_and_bg_sessions_are_excluded() {
    let h = home();
    let got = run(h.path(), &[], &comp_procs(), &FakeCli::pc(h.path()));
    for pid in [30632, 66648, 59132, 78768] {
        assert!(!got.iter().any(|c| c.pid == pid), "pid {pid} must be excluded");
    }
    let mut want = vec![S30852, S81152, S24120];
    want.sort();
    assert_eq!(sids(&got), want);
}

#[test]
fn the_boxs_own_pids_are_excluded() {
    let h = home();
    let got = run(h.path(), &[81152], &comp_procs(), &FakeCli::pc(h.path()));
    assert_eq!(got.len(), 2);
    assert!(!got.iter().any(|c| c.pid == 81152));
}

#[test]
fn a_claude_not_under_the_wezterm_mux_is_excluded() {
    let h = home();
    let mut procs = comp_procs();
    procs.remove(69284).add(69284, 4000, "pwsh.exe", 134396999990000000).add(4000, 1, "explorer.exe", 134300000000000000);
    let got = run(h.path(), &[], &procs, &FakeCli::pc(h.path()));
    assert!(!got.iter().any(|c| c.pid == 24120));
    // A "parent" newer than its child is a reused pid: the walk stops there.
    let mut reused = comp_procs();
    reused.remove(11488).add(11488, 10072, "wezterm-mux-server.exe", 134399999999999999);
    let got = run(h.path(), &[], &reused, &FakeCli::pc(h.path()));
    assert!(got.is_empty(), "{got:?}");
}

#[test]
fn transcript_path_uses_claudes_folder_mangling() {
    let h = home();
    assert_eq!(pidfile::cwd_slug(r"C:\Users\User\Desktop"), "C--Users-User-Desktop");
    assert_eq!(pidfile::cwd_slug(r"C:\Users\User\my app.v2"), "C--Users-User-my-app-v2");
    let all = pidfile::read_all(h.path());
    let e = all.iter().find(|e| e.pid == Some(30852)).unwrap();
    let p = pidfile::transcript_path(h.path(), e).unwrap();
    assert_eq!(p, h.path().join(".claude/projects/C--Users-User-Desktop").join(format!("{S30852}.jsonl")));
    assert!(p.is_file());
    let mut bad = e.clone();
    bad.session_id = Some("../../etc/passwd".into());
    assert!(pidfile::transcript_path(h.path(), &bad).is_none());
    bad.session_id = Some(S30852.into());
    bad.cwd = None;
    assert!(pidfile::transcript_path(h.path(), &bad).is_none());
}

// ------------------------------------------------------------------ mapping

#[test]
fn titles_map_three_of_three_like_on_pc() {
    let h = home();
    let cli = FakeCli::pc(h.path());
    let got = run(h.path(), &[], &comp_procs(), &cli);
    assert_eq!(got.len(), 3);
    let by: HashMap<&str, &discover::ComputerSession> = got.iter().map(|c| (c.session_id.as_str(), c)).collect();
    assert_eq!(by[S24120].pane_id, Some(1));
    assert_eq!(by[S81152].pane_id, Some(2));
    assert_eq!(by[S30852].pane_id, Some(8));
    assert_eq!(by[S30852].name, "Home Hub manual finish queue", "the LATEST ai-title");
    assert_eq!(by[S30852].id, format!("pc-{S30852}"));
    assert_eq!(by[S30852].cwd, r"C:\Users\User\Desktop");
    assert_eq!(by[S30852].started_at, Some(1795405217356));
    assert_eq!(by[S30852].status.as_deref(), Some("idle"));
    assert!(by[S30852].transcript.ends_with(format!("{S30852}.jsonl")));
    assert!(got.iter().all(|c| c.attach == Attach::Ok));
    assert_eq!(cli.calls_of("get-text"), 0, "unique titles need no screen reads");
    assert!(cli.calls.borrow().iter().all(|(s, _)| *s == sock(h.path(), "gui-sock-50084")));
    let j = serde_json::to_value(&got[0]).unwrap();
    assert_eq!(j["attach"], "ok");
}

#[test]
fn spinner_glyph_titles_also_map() {
    assert_eq!(wezpane::strip_glyph("✳ Foo bar"), "Foo bar");
    assert_eq!(wezpane::strip_glyph("⠐ Foo bar"), "Foo bar");
    assert_eq!(wezpane::strip_glyph("✻ Foo"), "Foo");
    assert_eq!(wezpane::strip_glyph("· Foo"), "Foo");
    assert_eq!(wezpane::strip_glyph("Foo bar"), "Foo bar");
    assert_eq!(wezpane::strip_glyph("Ä bc"), "Ä bc", "a letter is not a glyph");
    assert_eq!(wezpane::strip_glyph("- Foo"), "- Foo", "ASCII is not a glyph");
    let h = home();
    let list = list_with_titles(&[(1, "⠂ Sam outfit recommendations"), (2, "✶ PHASE3-PACKAGE.md sync with v2"), (8, "Home Hub manual finish queue")]);
    let cli = FakeCli::new(&[sock(h.path(), "gui-sock-50084")], list);
    let got = run(h.path(), &[], &comp_procs(), &cli);
    assert!(got.iter().all(|c| c.attach == Attach::Ok), "{got:?}");
}

#[test]
fn duplicate_titles_fall_back_to_the_last_prompt_on_screen() {
    // Two panes with the same title; only pane 8 shows 30852's last prompt.
    let titles = vec![
        TitleInfo { ai_title: Some("Same".into()), last_prompt: Some("yes deploy it and push".into()), ..Default::default() },
        TitleInfo { ai_title: Some("Same".into()), last_prompt: Some("something never typed here".into()), ..Default::default() },
    ];
    let panes: Vec<Pane> = wezpane::parse_list(&list_with_titles(&[(3, "✳ Same"), (8, "✳ Same")])).unwrap();
    let pane8 = fs::read_to_string(Path::new(FIX).join("pane-8.txt")).unwrap();
    let mut reads = Vec::new();
    let mut text = |id: u64| {
        reads.push(id);
        Some(if id == 8 { pane8.clone() } else { "PS C:\\> ".into() })
    };
    let got = discover::map_panes(&titles, &panes, &mut text);
    assert_eq!(got, vec![Some(8), None]);
    assert_eq!(reads.len(), 2, "each pane read once");
    // Same through discover(): two chats share a title in their transcripts.
    let h = home();
    let t81 = h.path().join(".claude/projects/C--Users-User-Desktop").join(format!("{S81152}.jsonl"));
    let mut body = fs::read_to_string(&t81).unwrap();
    body.push_str(&format!("{{\"type\":\"ai-title\",\"aiTitle\":\"Home Hub manual finish queue\",\"sessionId\":\"{S81152}\"}}\n"));
    fs::write(&t81, body).unwrap();
    let list = list_with_titles(&[(1, "✳ Sam outfit recommendations"), (5, "✳ Home Hub manual finish queue"), (8, "✳ Home Hub manual finish queue")]);
    let cli = FakeCli::new(&[sock(h.path(), "gui-sock-50084")], list);
    let got = run(h.path(), &[], &comp_procs(), &cli);
    let by: HashMap<&str, &discover::ComputerSession> = got.iter().map(|c| (c.session_id.as_str(), c)).collect();
    assert_eq!(by[S30852].pane_id, Some(8));
    assert_eq!(by[S81152].pane_id, None, "its prompt is on no screen");
    assert_eq!(by[S81152].attach, Attach::ReadOnly);
    assert_eq!(by[S24120].pane_id, Some(1));
}

#[test]
fn fallback_reads_share_one_deadline_per_pass() {
    // Ten panes with the same title, each read slow: the pass stops reading at the budget
    // instead of stacking every read's own timeout.
    let titles = vec![TitleInfo { ai_title: Some("Same".into()), last_prompt: Some("never on screen".into()), ..Default::default() }];
    let ids: Vec<(u64, &str)> = (1..=10).map(|i| (i, "✳ Same")).collect();
    let panes = wezpane::parse_list(&list_with_titles(&ids)).unwrap();
    let mut reads = 0usize;
    let mut text = |_id: u64| {
        reads += 1;
        std::thread::sleep(std::time::Duration::from_millis(40));
        Some("PS C:\\> ".to_string())
    };
    let started = std::time::Instant::now();
    let got = discover::map_panes_within(&titles, &panes, &mut text, std::time::Duration::from_millis(100));
    assert_eq!(got, vec![None]);
    assert!((1..=4).contains(&reads), "reads stop at the deadline: {reads}");
    assert!(started.elapsed() < std::time::Duration::from_millis(300), "{:?}", started.elapsed());
    // The default budget is one bound for the whole pass, below 16 × the 4 s CLI timeout.
    assert!(discover::READ_BUDGET <= std::time::Duration::from_secs(5));
}

#[test]
fn a_match_with_unread_or_failed_candidates_stays_read_only() {
    let titles = vec![TitleInfo { ai_title: Some("Same".into()), last_prompt: Some("deploy it now".into()), ..Default::default() }];
    let panes = wezpane::parse_list(&list_with_titles(&[(3, "✳ Same"), (4, "✳ Same"), (5, "✳ Same")])).unwrap();
    // Pane 3 shows the prompt, pane 4 can't be read (it may show it too): not unique.
    let mut failed = |id: u64| match id {
        3 => Some("❯ deploy it now".to_string()),
        4 => None,
        _ => Some("PS C:\\> ".to_string()),
    };
    assert_eq!(discover::map_panes(&titles, &panes, &mut failed), vec![None], "a failed read");
    // The deadline runs out after pane 3: panes 4 and 5 are never read.
    let mut slow = |id: u64| {
        std::thread::sleep(std::time::Duration::from_millis(60));
        Some(if id == 3 { "❯ deploy it now".to_string() } else { "PS C:\\> ".to_string() })
    };
    let got = discover::map_panes_within(&titles, &panes, &mut slow, std::time::Duration::from_millis(30));
    assert_eq!(got, vec![None], "unread candidates");
    // Every candidate read: the one match maps.
    let mut all = |id: u64| Some(if id == 3 { "❯ deploy it now".to_string() } else { "PS C:\\> ".to_string() });
    assert_eq!(discover::map_panes(&titles, &panes, &mut all), vec![Some(3)]);
}

#[test]
fn a_prompt_seen_in_two_panes_maps_neither() {
    let titles = vec![TitleInfo { ai_title: Some("Same".into()), last_prompt: Some("hello there".into()), ..Default::default() }];
    let panes = wezpane::parse_list(&list_with_titles(&[(3, "✳ Same"), (4, "✳ Same")])).unwrap();
    let mut text = |_id: u64| Some("❯ hello there".to_string());
    assert_eq!(discover::map_panes(&titles, &panes, &mut text), vec![None]);
}

#[test]
fn unmatched_chats_are_read_only() {
    let h = home();
    let list = list_with_titles(&[(1, "✳ Sam outfit recommendations"), (9, "pwsh")]);
    let cli = FakeCli::new(&[sock(h.path(), "gui-sock-50084")], list);
    let got = run(h.path(), &[], &comp_procs(), &cli);
    assert_eq!(got.len(), 3);
    let ro: Vec<_> = got.iter().filter(|c| c.attach == Attach::ReadOnly).collect();
    assert_eq!(ro.len(), 2);
    assert!(ro.iter().all(|c| c.pane_id.is_none()));
    assert_eq!(serde_json::to_value(ro[0]).unwrap()["attach"], "read_only");
    assert_eq!(Attach::ReadOnly.as_str(), "read_only");
}

#[test]
fn wezterm_down_means_read_only_and_no_calls() {
    let h = home();
    fs::remove_file(sock(h.path(), "sock")).unwrap();
    let mut procs = comp_procs();
    procs.remove(50084);
    let cli = FakeCli::pc(h.path());
    let got = run(h.path(), &[], &procs, &cli);
    assert_eq!(got.len(), 3);
    assert!(got.iter().all(|c| c.attach == Attach::ReadOnly));
    assert!(cli.calls.borrow().is_empty(), "no socket → nothing run, nothing started");
}

#[test]
fn socket_is_re_resolved_after_a_gui_restart() {
    let h = home();
    let mut procs = comp_procs();
    procs.remove(50084).add(36172, 900, "wezterm-gui.exe", 134398600000000000);
    assert_eq!(wezpane::resolve_socket(h.path(), &procs), Some(sock(h.path(), "gui-sock-36172")));
    // GUI restarted: new pid, new socket; the old socket file lingers.
    procs.remove(36172).add(50084, 900, "wezterm-gui.exe", 134398700000000000);
    assert_eq!(wezpane::resolve_socket(h.path(), &procs), Some(sock(h.path(), "gui-sock-50084")));
    let cli = FakeCli::new(&[sock(h.path(), "gui-sock-50084")], fixture_list());
    assert!(run(h.path(), &[], &procs, &cli).iter().all(|c| c.attach == Attach::Ok));
    // A GUI whose socket is not there yet → the mux sock.
    procs.remove(50084).add(61000, 900, "wezterm-gui.exe", 134398800000000000);
    assert_eq!(wezpane::resolve_socket(h.path(), &procs), Some(sock(h.path(), "sock")));
    // Two GUIs with sockets → the newest.
    procs.add(36172, 900, "WEZTERM-GUI.EXE", 134398600000000000).add(50084, 900, "wezterm-gui.exe", 134398700000000000);
    assert_eq!(wezpane::resolve_socket(h.path(), &procs), Some(sock(h.path(), "gui-sock-50084")));
    // No GUI at all → mux sock; neither → None.
    let mut none = comp_procs();
    none.remove(50084);
    assert_eq!(wezpane::resolve_socket(h.path(), &none), Some(sock(h.path(), "sock")));
    fs::remove_file(sock(h.path(), "sock")).unwrap();
    assert_eq!(wezpane::resolve_socket(h.path(), &none), None);
}

#[test]
fn get_text_returns_the_bottom_lines_and_write_side_refuses() {
    let h = home();
    let procs = comp_procs();
    let cli = FakeCli::pc(h.path());
    let wez = Wez::connect(h.path(), &procs, &cli).unwrap();
    let lines = wez.get_text(8, 3).unwrap();
    assert_eq!(lines.len(), 3);
    assert_eq!(lines[2], "  ⏵⏵ bypass permissions on (shift+tab to cycle)", "trailing blank lines dropped");
    assert_eq!(wez.list().unwrap().len(), 3);
    assert!(wez.send_text(8, "hi").is_err());
    assert!(wez.send_keys(8, "\r").is_err());
    let args = &cli.calls.borrow()[0].1;
    assert_eq!(args, &["cli", "--no-auto-start", "get-text", "--pane-id", "8"]);
}

#[test]
fn the_real_runner_refuses_calls_without_no_auto_start() {
    let cli = wezpane::RealCli { exe: "/nonexistent/wezterm".into(), timeout: wezpane::CLI_TIMEOUT };
    let err = cli.run(Path::new("/x"), &["cli", "list"]).unwrap_err();
    assert!(err.contains("--no-auto-start"), "{err}");
    // Wave 3 writes with send-text (behind the verb guard). Since the user 11-23 (mux hosting) pc-agent
    // also spawns, kills, moves and activates its own panes; never retitles, splits, zooms or starts.
    for verb in ["activate-tab", "set-tab-title", "split-pane", "zoom-pane", "start", "send-texts"] {
        assert!(wezpane::check_args(&["cli", "--no-auto-start", verb]).is_err(), "{verb}");
    }
}

#[test]
fn title_cache_reads_appends_and_survives_a_rewrite() {
    let d = tempfile::tempdir().unwrap();
    let p = d.path().join("t.jsonl");
    fs::write(&p, "{\"type\":\"ai-title\",\"aiTitle\":\"One\"}\n{\"type\":\"last-prompt\",\"lastPrompt\":\"hi\"}\n{\"type\":\"ai-ti").unwrap();
    let mut c = TitleCache::new();
    let i = c.get(&p);
    assert_eq!((i.ai_title.as_deref(), i.last_prompt.as_deref()), (Some("One"), Some("hi")));
    let mut f = fs::OpenOptions::new().append(true).open(&p).unwrap();
    use std::io::Write;
    f.write_all(b"tle\",\"aiTitle\":\"Two\"}\n{\"type\":\"custom-title\",\"customTitle\":\"Mine\"}\n").unwrap();
    let i = c.get(&p);
    assert_eq!(i.ai_title.as_deref(), Some("Two"), "a line split across reads");
    assert_eq!(i.title(), Some("Mine"), "custom title wins");
    fs::write(&p, "{\"type\":\"ai-title\",\"aiTitle\":\"Fresh\"}\n").unwrap();
    assert_eq!(c.get(&p).title(), Some("Fresh"), "shrunk file re-read from the start");
    assert_eq!(c.get(&d.path().join("missing.jsonl")), TitleInfo::default());
}

// ------------------------------------------------------------------ live (pc only, read-only)

/// `cargo test --test cbox_discover -- --ignored --nocapture live_pc`: real pid files, real
/// process table, `wezterm cli --no-auto-start list/get-text` only. Prints names only.
#[test]
#[ignore]
fn live_comp_discover() {
    let home = PathBuf::from(std::env::var_os(if cfg!(windows) { "USERPROFILE" } else { "HOME" }).unwrap());
    let procs = pidfile::SystemProcs;
    let cli = wezpane::RealCli::default();
    let all = pidfile::read_all(&home);
    println!("LIVE pid files: {}", all.len());
    println!("LIVE socket: {:?}", wezpane::resolve_socket(&home, &procs).map(|p| p.file_name().map(|f| f.to_string_lossy().into_owned())));
    if let Some(w) = Wez::connect(&home, &procs, &cli) {
        match w.list() {
            Ok(p) => println!("LIVE panes: {}", p.len()),
            Err(e) => println!("LIVE list error: {e}"),
        }
    }
    let got = discover::discover(&home, &HashSet::new(), &procs, &cli, &mut TitleCache::new());
    let mapped = got.iter().filter(|c| c.attach == Attach::Ok).count();
    for c in &got {
        println!("LIVE session pid={} pane={:?} attach={} status={:?} name={}", c.pid, c.pane_id, c.attach.as_str(), c.status, c.name);
    }
    println!("LIVE RESULT found={} mapped={}", got.len(), mapped);
}
