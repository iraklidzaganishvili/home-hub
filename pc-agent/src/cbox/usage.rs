//! `GET /api/cbox/usage`: the user's Claude weekly usage (account files) and per-chat diagnostics
//! (context, prompt cache, spend) for the phone, read from what the user's status line already writes:
//!
//! - `<home>\.claude\state\line\<claude session id>.json`: one file per session (statusline.js).
//! - `<home>\<profile>\rate-limits.json` (newest reading), `rate-limits.jsonl` (history, one row
//!   per change of the weekly %), `usage-cache.json` (USD per weekly point, machine split), for
//!   the profiles `.claude-2` (the live account) and `.claude` (the old one).
//!
//! Read-only (apart from the 7-day GC of line files), cheap file reads per request; the account
//! files are parsed once per change (mtime + length). A missing or garbled file is a null field,
//! never an error. Nothing here touches `live`, status events, delivery or the state engine.

use serde_json::{Map, Value, json};
use std::collections::{BTreeMap, HashMap};
use std::path::{Path, PathBuf};
use std::sync::{LazyLock, Mutex};
use std::time::{Duration, SystemTime};

/// The profile dirs under the Claude home, the live account first.
pub const PROFILES: [&str; 2] = [".claude-2", ".claude"];
/// `history` is thinned evenly past this many rows.
pub const MAX_HISTORY: usize = 300;
/// `prev_weeks` keeps this many earlier weeks.
pub const MAX_PREV_WEEKS: usize = 4;
/// Line files untouched this long are deleted when serving.
pub const LINE_TTL: Duration = Duration::from_secs(7 * 24 * 3600);
/// No account or line file is read past this size (they are a few hundred bytes; the history
/// ~60 KB).
const MAX_FILE: u64 = 8 * 1024 * 1024;
const MAX_LINE_FILE: u64 = 64 * 1024;
/// usage-cache.json's `since` is the week start; the week resets this much later.
const WEEK_SECS: f64 = 7.0 * 24.0 * 3600.0;

/// The dir holding `.claude` / `.claude-2`: `HOME_HUB_CLAUDE_HOME`, else `%USERPROFILE%` (`$HOME`).
pub fn claude_home() -> Option<PathBuf> {
    ["HOME_HUB_CLAUDE_HOME", "USERPROFILE", "HOME"]
        .iter()
        .filter_map(|k| std::env::var_os(k))
        .find(|v| !v.is_empty())
        .map(PathBuf::from)
}

/// Where the status line writes one file per session.
pub fn line_dir(home: &Path) -> PathBuf {
    home.join(".claude").join("state").join("line")
}

// ------------------------------------------------------------------ cached account files

type Stamp = (Option<SystemTime>, u64);

static CACHE: LazyLock<Mutex<HashMap<PathBuf, (Stamp, Option<Value>)>>> = LazyLock::new(Default::default);

/// `path` parsed by `parse`, re-parsed only when its mtime or length changes. None = missing,
/// too big, unreadable or garbled.
fn cached(path: &Path, parse: fn(&[u8]) -> Option<Value>) -> Option<Value> {
    let meta = std::fs::metadata(path).ok().filter(|m| m.is_file() && m.len() <= MAX_FILE)?;
    let stamp = (meta.modified().ok(), meta.len());
    let mut cache = CACHE.lock().unwrap_or_else(|e| e.into_inner());
    if let Some((s, v)) = cache.get(path)
        && *s == stamp
    {
        return v.clone();
    }
    let value = std::fs::read(path).ok().and_then(|bytes| parse(&bytes));
    if cache.len() > 64 {
        cache.clear();
    }
    cache.insert(path.to_path_buf(), (stamp, value.clone()));
    value
}

fn parse_object(bytes: &[u8]) -> Option<Value> {
    serde_json::from_slice::<Value>(bytes).ok().filter(Value::is_object)
}

/// `rate-limits.jsonl` as `[[at, pct, resets_at], …]` (numbers as written) sorted by `at`, a
/// repeated row once, garbled rows skipped.
fn parse_history(bytes: &[u8]) -> Option<Value> {
    let text = String::from_utf8_lossy(bytes);
    let mut rows: Vec<(f64, Value, Value)> = text
        .lines()
        .filter_map(|line| serde_json::from_str::<Value>(line.trim()).ok())
        .filter_map(|row| {
            let at = row["at"].as_f64()?;
            let week = &row["seven_day"];
            let (pct, resets) = (week["used_percentage"].clone(), week["resets_at"].clone());
            (pct.is_number() && resets.is_number()).then_some((at, pct, resets))
        })
        .collect();
    rows.sort_by(|a, b| a.0.total_cmp(&b.0));
    rows.dedup_by(|b, a| a.0 == b.0 && a.2 == b.2);
    Some(Value::Array(rows.into_iter().map(|(at, pct, resets)| json!([at, pct, resets])).collect()))
}

// ------------------------------------------------------------------ helpers

fn num(v: &Value) -> Value {
    if v.is_number() { v.clone() } else { Value::Null }
}

fn bool_or_null(v: &Value) -> Value {
    if v.is_boolean() { v.clone() } else { Value::Null }
}

/// A rate-limit window as the API shows it: `{pct, resets_at}`, null if absent or unreadable.
fn window(v: &Value) -> Value {
    let (pct, resets) = (&v["used_percentage"], &v["resets_at"]);
    if pct.is_number() && resets.is_number() { json!({"pct": pct, "resets_at": resets}) } else { Value::Null }
}

/// Same week: resets_at equal to the hour (a reading's reset time never jitters more than that;
/// two weeks are 7 days apart).
fn week_key(resets_at: f64) -> i64 {
    (resets_at / 3600.0).round() as i64
}

/// At most `max` rows, evenly spread, first and last kept.
pub fn thin<T: Clone>(rows: &[T], max: usize) -> Vec<T> {
    if rows.len() <= max || max < 2 {
        return rows.iter().take(max).cloned().collect();
    }
    let n = rows.len();
    (0..max).map(|i| rows[i * (n - 1) / (max - 1)].clone()).collect()
}

/// A profile name from a line file, kept only if it is one plain `.claude…` dir name.
fn safe_profile(p: &str) -> bool {
    p.starts_with(".claude") && p.len() <= 40 && p.chars().all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_'))
}

/// A Claude session id usable as a file name.
fn safe_sid(sid: &str) -> bool {
    !sid.is_empty() && sid.len() <= 100 && sid.chars().all(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '_'))
}

/// USD per weekly point from the profile's usage-cache.json (positive, finite), and the file.
fn usage_cache(home: &Path, profile: &str) -> Option<Value> {
    cached(&home.join(profile).join("usage-cache.json"), parse_object)
}

fn rate_of(cache: Option<&Value>) -> Option<f64> {
    cache.and_then(|c| c["rate"].as_f64()).filter(|r| r.is_finite() && *r > 0.0)
}

// ------------------------------------------------------------------ account

/// The account block: the profile whose `rate-limits.json` has the newest `at`; null if none.
pub fn account(home: &Path, now: f64) -> Value {
    let newest = PROFILES
        .iter()
        .filter_map(|p| {
            let reading = cached(&home.join(p).join("rate-limits.json"), parse_object)?;
            let at = reading["at"].as_f64()?;
            Some((*p, at, reading))
        })
        .max_by(|a, b| a.1.total_cmp(&b.1));
    let Some((profile, reading_at, reading)) = newest else { return Value::Null };
    let cache = usage_cache(home, profile);
    let mut seven_day = window(&reading["seven_day"]);
    let mut at = num(&reading["at"]);
    // The status line's reading only moves when a session on pc makes a request; the usage
    // watcher refreshes usage-cache.json from the API every few minutes. When that one is newer
    // and for the same week or a later one, its whole % is the weekly figure (the same total
    // the machine shares are split from).
    let fresher = cache.as_ref().and_then(|c| {
        let (c_at, pct, since) = (c["at"].as_f64()?, &c["pct"], c["since"].as_f64()?);
        // `since` is written a second past the reset (1796079601 for 1796079600); resets are on the hour.
        let resets = (since / 3600.0).round() * 3600.0 + WEEK_SECS;
        let reading_week = seven_day["resets_at"].as_f64().map(week_key);
        (c_at > reading_at && pct.is_number() && reading_week.is_none_or(|w| week_key(resets) >= w)).then(|| (c_at, pct.clone(), resets))
    });
    if let Some((c_at, pct, resets)) = &fresher {
        seven_day = json!({"pct": pct, "resets_at": resets});
        at = json!(c_at);
    }
    let current = seven_day["resets_at"].as_f64().map(week_key);
    let rows = cached(&home.join(profile).join("rate-limits.jsonl"), parse_history).unwrap_or_else(|| json!([]));
    // (at, pct, resets_at as written, resets_at)
    let rows: Vec<(f64, &Value, &Value, f64)> =
        rows.as_array().into_iter().flatten().filter_map(|r| Some((r[0].as_f64()?, &r[1], &r[2], r[2].as_f64()?))).collect();
    let mut history: Vec<Value> = rows.iter().filter(|r| Some(week_key(r.3)) == current).map(|r| json!([r.0, r.1])).collect();
    if let Some((c_at, pct, _)) = &fresher
        && history.last().is_none_or(|last| last[1].as_f64() != pct.as_f64())
    {
        history.push(json!([c_at, pct]));
    }
    // Earlier weeks: before the current one (or, with no current reading, already over).
    let earlier = |resets: f64| match current {
        Some(cur) => week_key(resets) < cur,
        None => resets < now,
    };
    let mut weeks: BTreeMap<i64, (&Value, &Value)> = BTreeMap::new();
    for (_, pct, resets, key) in rows.iter().filter(|r| earlier(r.3)) {
        // Rows are sorted by `at`: the last one of each week wins.
        weeks.insert(week_key(*key), (*pct, *resets));
    }
    let prev_weeks: Vec<Value> =
        weeks.values().rev().take(MAX_PREV_WEEKS).map(|(pct, resets)| json!({"resets_at": resets, "pct": pct})).collect();
    let field = |k: &str| cache.as_ref().map(|c| c[k].clone()).unwrap_or(Value::Null);
    json!({
        "profile": profile,
        "at": at,
        "seven_day": seven_day,
        "five_hour": window(&reading["five_hour"]),
        "history": thin(&history, MAX_HISTORY),
        "prev_weeks": prev_weeks,
        "rate": rate_of(cache.as_ref()),
        "shares": Some(field("shares")).filter(Value::is_object).unwrap_or(Value::Null),
        "shares_at": num(&field("at")),
        "reliable": bool_or_null(&field("reliable")),
    })
}

// ------------------------------------------------------------------ sessions

/// One session's line file as the API shows it; None if missing, too big or garbled.
pub fn session(home: &Path, sid: &str, account_profile: Option<&str>) -> Option<Value> {
    if !safe_sid(sid) {
        return None;
    }
    let path = line_dir(home).join(format!("{sid}.json"));
    std::fs::metadata(&path).ok().filter(|m| m.is_file() && m.len() <= MAX_LINE_FILE)?;
    let line = parse_object(&std::fs::read(&path).ok()?)?;
    let profile = line["profile"].as_str().filter(|p| safe_profile(p));
    let rate = profile.or(account_profile).and_then(|p| rate_of(usage_cache(home, p).as_ref()));
    let pts = |usd: &Value| match (usd.as_f64(), rate) {
        (Some(usd), Some(rate)) => json!(usd / rate),
        _ => Value::Null,
    };
    let ctx = &line["ctx"];
    let ctx = if ctx.is_object() { json!({"used": num(&ctx["used"]), "window": num(&ctx["window"]), "target": num(&ctx["target"])}) } else { Value::Null };
    let cache = &line["cache"];
    let cache = if cache.is_object() {
        let expires = match (cache["last_request_at"].as_f64(), cache["ttl"].as_f64()) {
            (Some(at), Some(ttl)) => json!(at + ttl),
            _ => Value::Null,
        };
        json!({"last_request_at": num(&cache["last_request_at"]), "ttl": num(&cache["ttl"]), "expires_at": expires})
    } else {
        Value::Null
    };
    let cost = &line["cost"];
    let cost = if cost.is_object() {
        let (usd, agent, past) = (num(&cost["usd"]), num(&cost["agent_usd"]), num(&cost["reset_past_usd"]));
        json!({"usd": usd, "pts": pts(&usd), "main_usd": num(&cost["main_usd"]), "agent_usd": agent, "agent_pts": pts(&agent),
               "reset_now": bool_or_null(&cost["reset_now"]), "reset_past_usd": past, "reset_past_pts": pts(&past)})
    } else {
        Value::Null
    };
    Some(json!({
        "at": num(&line["at"]),
        "model": line["model"].as_str().map_or(Value::Null, |m| json!(m)),
        "profile": profile.map_or(Value::Null, |p| json!(p)),
        "ctx": ctx,
        "cache": cache,
        "cost": cost,
    }))
}

/// The whole `/api/cbox/usage` reply. `chats` = (chat id the app uses, its Claude session id)
/// for every listed chat; chats without a line file are left out.
pub fn report(home: Option<&Path>, now: f64, chats: &[(String, String)]) -> Value {
    let Some(home) = home else { return json!({"v": 1, "now": now, "account": null, "sessions": {}}) };
    let account = account(home, now);
    let profile = account["profile"].as_str().map(str::to_owned);
    let mut sessions = Map::new();
    for (id, sid) in chats {
        if let Some(diag) = session(home, sid, profile.as_deref()) {
            sessions.insert(id.clone(), diag);
        }
    }
    json!({"v": 1, "now": now, "account": account, "sessions": sessions})
}

// ------------------------------------------------------------------ GC

static LAST_GC: Mutex<Option<SystemTime>> = Mutex::new(None);

/// Delete line files untouched for [`LINE_TTL`] (best effort, errors ignored); returns how many
/// went. Only `*.json` directly in the dir.
pub fn gc_lines(dir: &Path, now: SystemTime) -> usize {
    let Ok(entries) = std::fs::read_dir(dir) else { return 0 };
    let mut gone = 0;
    for entry in entries.flatten() {
        let path = entry.path();
        if path.extension().and_then(|e| e.to_str()) != Some("json") {
            continue;
        }
        // Not following links (DirEntry metadata on Windows): a symlink/junction/other reparse point is never deleted.
        let Ok(meta) = std::fs::symlink_metadata(&path) else { continue };
        #[cfg(windows)]
        {
            use std::os::windows::fs::MetadataExt;
            const FILE_ATTRIBUTE_REPARSE_POINT: u32 = 0x400;
            if meta.file_attributes() & FILE_ATTRIBUTE_REPARSE_POINT != 0 {
                continue;
            }
        }
        let old = meta.is_file() && meta.modified().ok().and_then(|m| now.duration_since(m).ok()).is_some_and(|age| age > LINE_TTL);
        if old && std::fs::remove_file(&path).is_ok() {
            gone += 1;
        }
    }
    gone
}

/// [`gc_lines`] at most once an hour per process (the phone polls every 20 s).
pub fn gc_when_due(home: Option<&Path>) {
    let Some(home) = home else { return };
    let now = SystemTime::now();
    {
        let mut last = LAST_GC.lock().unwrap_or_else(|e| e.into_inner());
        if last.and_then(|t| now.duration_since(t).ok()).is_some_and(|age| age < Duration::from_secs(3600)) {
            return;
        }
        *last = Some(now);
    }
    gc_lines(&line_dir(home), now);
}

/// `pc-agent usage-dump`: the reply for every line file present (keyed by Claude session id, no
/// chat registry here), printed as JSON. Read-only: no GC. A manual check of the real files.
#[cfg_attr(not(windows), allow(dead_code))]
pub fn dump() -> String {
    let home = claude_home();
    let mut chats: Vec<(String, String)> = home
        .as_deref()
        .and_then(|h| std::fs::read_dir(line_dir(h)).ok())
        .into_iter()
        .flatten()
        .flatten()
        .filter_map(|e| e.path().file_stem().and_then(|s| s.to_str()).map(str::to_owned))
        .map(|sid| (sid.clone(), sid))
        .collect();
    chats.sort();
    let now = super::pty::now();
    serde_json::to_string_pretty(&report(home.as_deref(), now, &chats)).unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::*;

    const RESETS: f64 = 1796079600.0;
    const WEEK: f64 = 7.0 * 24.0 * 3600.0;

    fn write(path: &Path, text: &str) {
        std::fs::create_dir_all(path.parent().unwrap()).unwrap();
        std::fs::write(path, text).unwrap();
    }

    fn line(sid: &str) -> String {
        json!({"at": 1796071553.438, "v": 1, "sid": sid, "profile": ".claude-2", "model": "Opus 5.5",
               "ctx": {"used": 113429, "window": 1000000, "target": 200000},
               "cache": {"last_request_at": 1796071550.5, "ttl": 3600},
               "cost": {"usd": 2.0, "main_usd": 1.5, "agent_usd": 0.5, "reset_now": true, "reset_past_usd": 0.25},
               "rate_limits": {"seven_day": {"used_percentage": 88, "resets_at": RESETS}}, "rate_at": 1796071550.9})
        .to_string()
    }

    /// A Claude home: the live profile with a reading, history over three weeks (repeats and a
    /// garbled row included), a usage cache; the old profile with an older reading.
    fn home() -> tempfile::TempDir {
        let dir = tempfile::tempdir().unwrap();
        let h = dir.path();
        write(&h.join(".claude-2/rate-limits.json"), &json!({"at": 1796071486.1, "seven_day": {"used_percentage": 88, "resets_at": RESETS}}).to_string());
        let rows = [
            json!({"at": RESETS - 2.0 * WEEK - 100.0, "seven_day": {"used_percentage": 90, "resets_at": RESETS - 2.0 * WEEK}}),
            json!({"at": RESETS - WEEK - 500.0, "seven_day": {"used_percentage": 96, "resets_at": RESETS - WEEK}}),
            json!({"at": RESETS - WEEK - 100.0, "seven_day": {"used_percentage": 97, "resets_at": RESETS - WEEK}}),
            json!({"at": 1796056888.5, "seven_day": {"used_percentage": 82, "resets_at": RESETS}}),
            json!({"at": 1796056888.5, "seven_day": {"used_percentage": 82, "resets_at": RESETS}}),
            json!({"at": 1796059741.8, "five_hour": {"used_percentage": 3, "resets_at": 1}, "seven_day": {"used_percentage": 83, "resets_at": RESETS}}),
        ];
        let mut text: String = rows.iter().map(|r| format!("{r}\n")).collect();
        text.push_str("{garbled\n\n");
        write(&h.join(".claude-2/rate-limits.jsonl"), &text);
        write(&h.join(".claude-2/usage-cache.json"), &json!({"at": 1796071320.1, "pct": 88, "rate": 20.0,
            "shares": {"pc": 34.9, "lap": 29.2, "guest": 23.9}, "reliable": true, "stale": ["guest"]}).to_string());
        write(&h.join(".claude/rate-limits.json"), &json!({"at": 1795000000.0, "seven_day": {"used_percentage": 5, "resets_at": 1795474800}}).to_string());
        dir
    }

    #[test]
    fn report_shape_from_fixture_files() {
        let dir = home();
        write(&line_dir(dir.path()).join("s1.json"), &line("s1"));
        let chats = vec![("cb-57d151a8".to_owned(), "s1".to_owned()), ("pc-s2".to_owned(), "s2".to_owned())];
        let v = report(Some(dir.path()), 1796071553.4, &chats);
        assert_eq!(v["v"], 1);
        assert_eq!(v["now"], 1796071553.4);
        let a = &v["account"];
        assert_eq!(a["profile"], ".claude-2", "the newest reading wins");
        assert_eq!(a["at"], 1796071486.1);
        assert_eq!(a["seven_day"], json!({"pct": 88, "resets_at": RESETS}));
        assert_eq!(a["five_hour"], Value::Null);
        assert_eq!(a["history"], json!([[1796056888.5, 82], [1796059741.8, 83]]), "this week only, repeats once, oldest first");
        assert_eq!(a["prev_weeks"], json!([{"resets_at": RESETS - WEEK, "pct": 97}, {"resets_at": RESETS - 2.0 * WEEK, "pct": 90}]));
        assert_eq!((a["rate"].as_f64(), a["shares_at"].as_f64(), a["reliable"].as_bool()), (Some(20.0), Some(1796071320.1), Some(true)));
        assert_eq!(a["shares"]["lap"], 29.2);
        let keys: Vec<&String> = v["sessions"].as_object().unwrap().keys().collect();
        assert_eq!(keys, ["cb-57d151a8"], "a chat without a line file is absent");
        let s = &v["sessions"]["cb-57d151a8"];
        assert_eq!((s["model"].as_str(), s["profile"].as_str(), s["at"].as_f64()), (Some("Opus 5.5"), Some(".claude-2"), Some(1796071553.438)));
        assert_eq!(s["ctx"], json!({"used": 113429, "window": 1000000, "target": 200000}));
        assert_eq!(s["cache"], json!({"last_request_at": 1796071550.5, "ttl": 3600, "expires_at": 1796075150.5}));
        assert_eq!(
            s["cost"],
            json!({"usd": 2.0, "pts": 0.1, "main_usd": 1.5, "agent_usd": 0.5, "agent_pts": 0.025,
                   "reset_now": true, "reset_past_usd": 0.25, "reset_past_pts": 0.0125})
        );
    }

    #[test]
    fn five_hour_and_older_profile_when_newer() {
        let dir = home();
        write(&dir.path().join(".claude/rate-limits.json"),
              &json!({"at": 1796080000.0, "five_hour": {"used_percentage": 19, "resets_at": 1796081000}, "seven_day": {"used_percentage": 6, "resets_at": 1796600000}}).to_string());
        let a = account(dir.path(), 1796080001.0);
        assert_eq!(a["profile"], ".claude");
        assert_eq!(a["five_hour"], json!({"pct": 19, "resets_at": 1796081000}));
        assert_eq!((a["history"].as_array().map(Vec::len), a["rate"].clone(), a["shares"].clone()), (Some(0), Value::Null, Value::Null));
    }

    #[test]
    fn newer_usage_cache_pct_wins_over_a_stale_reading() {
        let dir = home();
        let cache = |at: f64, pct: i64, since: f64| {
            json!({"at": at, "pct": pct, "since": since + 1.0, "rate": 20.0, "shares": {"pc": 1.0}, "reliable": true}).to_string()
        };
        let p = dir.path().join(".claude-2/usage-cache.json");
        // Same week, newer than the reading (1796071486.1, 88%): its % and time win, history gets the step.
        write(&p, &cache(1796075000.0, 90, RESETS - WEEK));
        let a = account(dir.path(), 1796075001.0);
        assert_eq!(a["seven_day"], json!({"pct": 90, "resets_at": RESETS}));
        assert_eq!(a["at"], 1796075000.0);
        assert_eq!(a["history"], json!([[1796056888.5, 82], [1796059741.8, 83], [1796075000.0, 90]]));
        // Same % as the last history row: no extra row.
        write(&p, &cache(1796075000.0, 83, RESETS - WEEK));
        assert_eq!(account(dir.path(), 1796075001.0)["history"].as_array().map(Vec::len), Some(2));
        // Older than the reading: the reading stays.
        write(&p, &cache(1796070000.0, 95, RESETS - WEEK));
        let a = account(dir.path(), 1796075001.0);
        assert_eq!((a["seven_day"]["pct"].as_i64(), a["at"].as_f64()), (Some(88), Some(1796071486.1)));
        // The next week started and no session has read it yet: the cache's week, last week moves to prev_weeks.
        write(&p, &cache(RESETS + 3600.0, 2, RESETS));
        let a = account(dir.path(), RESETS + 3601.0);
        assert_eq!(a["seven_day"], json!({"pct": 2, "resets_at": RESETS + WEEK}));
        assert_eq!(a["history"], json!([[RESETS + 3600.0, 2]]));
        assert_eq!(a["prev_weeks"][0], json!({"resets_at": RESETS, "pct": 83}));
        // A cache for an older week than the reading never wins.
        write(&p, &cache(1796075000.0, 40, RESETS - 2.0 * WEEK));
        assert_eq!(account(dir.path(), 1796075001.0)["seven_day"]["pct"], 88);
    }

    #[test]
    fn history_is_thinned_evenly_and_prev_weeks_capped() {
        let dir = home();
        let mut text = String::new();
        for w in 1..=6 {
            let r = RESETS - w as f64 * WEEK;
            text.push_str(&format!("{}\n", json!({"at": r - 10.0, "seven_day": {"used_percentage": 50 + w, "resets_at": r}})));
        }
        for i in 0..1000 {
            text.push_str(&format!("{}\n", json!({"at": 1796000000.0 + i as f64, "seven_day": {"used_percentage": i % 100, "resets_at": RESETS}})));
        }
        write(&dir.path().join(".claude-2/rate-limits.jsonl"), &text);
        let a = account(dir.path(), 1796071553.4);
        let h = a["history"].as_array().unwrap();
        assert_eq!(h.len(), MAX_HISTORY);
        assert_eq!((h[0][0].as_f64(), h[MAX_HISTORY - 1][0].as_f64()), (Some(1796000000.0), Some(1796000999.0)), "first and last kept");
        assert!(h.windows(2).all(|w| w[0][0].as_f64() < w[1][0].as_f64()), "oldest first");
        let weeks: Vec<i64> = a["prev_weeks"].as_array().unwrap().iter().map(|w| w["pct"].as_i64().unwrap()).collect();
        assert_eq!(weeks, [51, 52, 53, 54], "newest first, ≤ 4");
        assert_eq!(thin(&[1, 2, 3], 300), [1, 2, 3]);
        assert_eq!(thin(&(0..10).collect::<Vec<_>>(), 4), [0, 3, 6, 9]);
    }

    #[test]
    fn points_math_and_unknown_rate() {
        let dir = home();
        write(&line_dir(dir.path()).join("s1.json"), &line("s1"));
        let s = session(dir.path(), "s1", Some(".claude-2")).unwrap();
        assert!((s["cost"]["pts"].as_f64().unwrap() - 2.0 / 20.0).abs() < 1e-12);
        // No usage-cache.json for the line's profile: $ stays, points are null.
        std::fs::remove_file(dir.path().join(".claude-2/usage-cache.json")).unwrap();
        let s = session(dir.path(), "s1", Some(".claude-2")).unwrap();
        assert_eq!((s["cost"]["usd"].as_f64(), s["cost"]["pts"].clone(), s["cost"]["agent_pts"].clone()), (Some(2.0), Value::Null, Value::Null));
        let a = account(dir.path(), 1796071553.4);
        assert_eq!((a["rate"].clone(), a["shares"].clone(), a["reliable"].clone()), (Value::Null, Value::Null, Value::Null));
    }

    #[test]
    fn missing_and_garbled_files_are_nulls() {
        assert_eq!(report(None, 1.0, &[]), json!({"v": 1, "now": 1.0, "account": null, "sessions": {}}));
        let empty = tempfile::tempdir().unwrap();
        let v = report(Some(empty.path()), 1.0, &[("cb-1".into(), "s1".into())]);
        assert_eq!((v["account"].clone(), v["sessions"].clone()), (Value::Null, json!({})));
        let dir = home();
        let h = dir.path();
        write(&h.join(".claude-2/rate-limits.jsonl"), "not json at all\n");
        write(&h.join(".claude-2/usage-cache.json"), "{\"rate\": \"x\", \"shares\": 3");
        write(&h.join(".claude-2/rate-limits.json"), &json!({"at": 1796071486.1, "seven_day": "?"}).to_string());
        write(&line_dir(h).join("s1.json"), "{\"at\": 1, \"ctx\":");
        write(&line_dir(h).join("s2.json"), &json!({"at": 2, "ctx": null, "cache": null, "cost": {"usd": null}, "model": 5}).to_string());
        let v = report(Some(h), 1796071553.4, &[("cb-1".into(), "s1".into()), ("cb-2".into(), "s2".into()), ("cb-3".into(), "../x".into())]);
        let a = &v["account"];
        assert_eq!((a["profile"].as_str(), a["seven_day"].clone(), a["rate"].clone()), (Some(".claude-2"), Value::Null, Value::Null));
        assert_eq!(a["history"], json!([]));
        let keys: Vec<&String> = v["sessions"].as_object().unwrap().keys().collect();
        assert_eq!(keys, ["cb-2"], "a garbled line file is absent, a bad sid never read");
        let s = &v["sessions"]["cb-2"];
        assert_eq!((s["ctx"].clone(), s["cache"].clone(), s["model"].clone()), (Value::Null, Value::Null, Value::Null));
        assert_eq!((s["cost"]["usd"].clone(), s["cost"]["pts"].clone()), (Value::Null, Value::Null));
    }

    #[test]
    fn gc_deletes_only_old_line_files() {
        let dir = tempfile::tempdir().unwrap();
        let lines = line_dir(dir.path());
        write(&lines.join("old.json"), "{}");
        write(&lines.join("new.json"), "{}");
        write(&lines.join("old.txt"), "x");
        let eight_days = SystemTime::now() - Duration::from_secs(8 * 24 * 3600);
        for name in ["old.json", "old.txt"] {
            std::fs::File::options().write(true).open(lines.join(name)).unwrap().set_modified(eight_days).unwrap();
        }
        assert_eq!(gc_lines(&lines, SystemTime::now()), 1);
        assert!(!lines.join("old.json").exists());
        assert!(lines.join("new.json").exists() && lines.join("old.txt").exists());
        assert_eq!(gc_lines(&dir.path().join("nope"), SystemTime::now()), 0);
    }
}
