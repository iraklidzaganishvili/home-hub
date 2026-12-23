//! `GET /api/sysinfo`: a cheap, read-only snapshot of pc for the app's Machines tab.
//! Below: Windows, and the shared answer; Linux collects in `sysinfo/linux.rs`.
//!
//! User-mode Win32 queries only (no WMI, no admin, no new crates). CPU % comes from the
//! delta against the previous call, so a phone polling every few seconds gets a real
//! recent figure; the first call takes two samples 300 ms apart. Results are cached for
//! [`TTL`] so extra clients cost nothing. The GPU line is read from `nvidia-smi.exe` only
//! when the driver already installed it, at most every [`GPU_TTL`].

use std::{
    collections::HashMap,
    time::{Duration, Instant},
};

use serde_json::{Value, json};

#[cfg(not(windows))]
pub mod linux;

pub const TTL: Duration = Duration::from_secs(2);
pub const GPU_TTL: Duration = Duration::from_secs(15);
const TOP: usize = 6;

/// One process sample. `cpu` is kernel+user time in 100 ns units.
#[derive(Clone, Debug, PartialEq)]
pub struct Proc {
    pub pid: u32,
    pub name: String,
    pub created: u64,
    pub cpu: u64,
    pub rss: u64,
}

/// System-wide CPU times (100 ns units) at an instant.
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct CpuTimes {
    pub idle: u64,
    /// Includes idle time, as GetSystemTimes reports it.
    pub kernel: u64,
    pub user: u64,
}

#[derive(Clone, Debug, Default)]
pub struct Sample {
    pub cpu: CpuTimes,
    pub procs: Vec<Proc>,
}

#[derive(Clone, Debug, Default)]
pub struct Disk {
    pub mount: String,
    pub total: u64,
    pub free: u64,
}

#[derive(Clone, Debug, Default)]
pub struct Statics {
    pub uptime_s: u64,
    pub cores: u64,
    pub mem_total: u64,
    pub mem_avail: u64,
    pub commit_total: u64,
    pub commit_avail: u64,
    pub disks: Vec<Disk>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Gpu {
    pub name: String,
    pub temp_c: Option<f64>,
    pub util_pct: Option<f64>,
    pub mem_used: Option<u64>,
    pub mem_total: Option<u64>,
}

fn round1(value: f64) -> f64 {
    (value * 10.0).round() / 10.0
}

/// Busy share of all cores between two samples, 0..=100.
pub fn cpu_pct(before: CpuTimes, after: CpuTimes) -> Option<f64> {
    let total = (after.kernel + after.user).checked_sub(before.kernel + before.user)?;
    let idle = after.idle.checked_sub(before.idle)?;
    (total > 0).then(|| round1(100.0 * total.saturating_sub(idle) as f64 / total as f64))
}

/// Groups processes by executable name (Windows runs dozens of `chrome.exe`), with each
/// group's CPU % of the whole machine over `elapsed_100ns` of wall time per core.
pub fn grouped(before: &[Proc], after: &[Proc], elapsed_100ns: u64, cores: u64) -> Vec<Value> {
    let previous: HashMap<(u32, u64), u64> = before.iter().map(|p| ((p.pid, p.created), p.cpu)).collect();
    let budget = elapsed_100ns.max(1) as f64 * cores.max(1) as f64;
    let mut groups: HashMap<String, (u32, u64, f64, u32)> = HashMap::new();
    for proc in after {
        if proc.pid == 0 || proc.name.is_empty() {
            continue;
        }
        let used = previous
            .get(&(proc.pid, proc.created))
            .map_or(0, |cpu| proc.cpu.saturating_sub(*cpu));
        let entry = groups.entry(proc.name.clone()).or_insert((proc.pid, 0, 0.0, 0));
        entry.1 += proc.rss;
        entry.2 += used as f64;
        entry.3 += 1;
    }
    groups
        .into_iter()
        .map(|(name, (pid, rss, used, count))| {
            json!({
                "pid": pid,
                "user": "",
                "rss": rss,
                "name": name,
                "cpuPct": round1((100.0 * used / budget).min(100.0)),
                "count": count,
            })
        })
        .collect()
}

fn tops(mut procs: Vec<Value>) -> (Vec<Value>, Vec<Value>) {
    let num = |v: &Value, key: &str| v[key].as_f64().unwrap_or(0.0);
    procs.sort_by(|a, b| num(b, "cpuPct").total_cmp(&num(a, "cpuPct")));
    let cpu = procs.iter().filter(|p| num(p, "cpuPct") > 0.0).take(TOP).cloned().collect();
    procs.sort_by(|a, b| num(b, "rss").total_cmp(&num(a, "rss")));
    let mem = procs.into_iter().take(TOP).collect();
    (cpu, mem)
}

/// `name, temp, util, mem.used MiB, mem.total MiB` (`--format=csv,noheader,nounits`).
pub fn parse_nvidia(csv: &str) -> Option<Gpu> {
    let line = csv.lines().find(|line| !line.trim().is_empty())?;
    let fields: Vec<&str> = line.split(',').map(str::trim).collect();
    if fields.len() < 5 || fields[0].is_empty() {
        return None;
    }
    let num = |v: &str| v.parse::<f64>().ok();
    let mib = |v: &str| v.parse::<u64>().ok().map(|m| m * 1024 * 1024);
    Some(Gpu {
        name: fields[0].to_owned(),
        temp_c: num(fields[1]),
        util_pct: num(fields[2]),
        mem_used: mib(fields[3]),
        mem_total: mib(fields[4]),
    })
}

pub struct Services {
    pub agent_since: u64,
    pub viewing: bool,
    pub controlling: bool,
}

#[allow(clippy::too_many_arguments)]
pub fn render(
    host: &str,
    statics: &Statics,
    before: &Sample,
    after: &Sample,
    elapsed: Duration,
    gpu: Option<&Gpu>,
    services: &Services,
    tailnet_ip: &str,
) -> Value {
    let elapsed_100ns = (elapsed.as_nanos() / 100) as u64;
    let (top_cpu, top_mem) = tops(grouped(&before.procs, &after.procs, elapsed_100ns, statics.cores));
    let disks: Vec<Value> = statics
        .disks
        .iter()
        .filter(|d| d.total > 0)
        .map(|d| json!({"mount": d.mount, "total": d.total, "used": d.total.saturating_sub(d.free), "free": d.free}))
        .collect();
    let temps: Vec<Value> = gpu
        .and_then(|g| g.temp_c)
        .map(|c| json!({"label": "GPU", "c": c}))
        .into_iter()
        .collect();
    let gpu = gpu.map(|g| {
        json!({"name": g.name, "tempC": g.temp_c, "utilPct": g.util_pct, "memUsed": g.mem_used, "memTotal": g.mem_total})
    });
    let service = |id: &str, name: &str, active: bool, sub: &str, since: Option<u64>| {
        json!({"id": id, "name": name, "description": "", "active": active,
               "state": if active { "active" } else { "inactive" }, "sub": sub, "since": since})
    };
    json!({
        "id": "pc",
        "name": "pc",
        "host": host,
        "role": "Your PC",
        "online": true,
        "stats": {
            "uptimeS": statics.uptime_s,
            "load": [],
            "cores": statics.cores,
            "cpuPct": cpu_pct(before.cpu, after.cpu),
            "memory": {"total": statics.mem_total, "used": statics.mem_total.saturating_sub(statics.mem_avail)},
            "swap": (statics.commit_total > 0).then(|| json!({
                "total": statics.commit_total,
                "used": statics.commit_total.saturating_sub(statics.commit_avail),
            })),
            "swapLabel": "Commit",
            "disks": disks,
            "temps": temps,
            "gpu": gpu,
            "network": {"tailnetIp": tailnet_ip, "interfaces": []},
            "os": "Windows",
            "topCpu": top_cpu,
            "topMem": top_mem,
        },
        "services": [
            service("pc-agent", "pc-agent", true, "running", Some(services.agent_since)),
            service("view", "Remote view", services.viewing, if services.viewing { "streaming" } else { "idle" }, None),
            service("input", "Remote input", services.controlling, if services.controlling { "connected" } else { "idle" }, None),
        ],
        "containers": [],
    })
}

/// Keeps the previous sample (for CPU deltas), the last rendered answer and the GPU line.
#[derive(Default)]
pub struct State {
    previous: Option<(Instant, Sample)>,
    cached: Option<(Instant, Value)>,
    gpu: Option<(Instant, Option<Gpu>)>,
}

impl State {
    pub fn cached(&self) -> Option<Value> {
        self.cached.as_ref().filter(|(at, _)| at.elapsed() < TTL).map(|(_, v)| v.clone())
    }

    pub fn gpu_due(&self) -> bool {
        self.gpu.as_ref().is_none_or(|(at, _)| at.elapsed() >= GPU_TTL)
    }

    pub fn set_gpu(&mut self, gpu: Option<Gpu>) {
        self.gpu = Some((Instant::now(), gpu));
    }

    pub fn gpu(&self) -> Option<&Gpu> {
        self.gpu.as_ref().and_then(|(_, g)| g.as_ref())
    }

    /// The baseline for the next delta, if it is recent enough to mean "now".
    pub fn baseline(&self) -> Option<(Instant, Sample)> {
        self.previous.clone().filter(|(at, _)| at.elapsed() < Duration::from_secs(30))
    }

    pub fn store(&mut self, at: Instant, sample: Sample, value: Value) {
        self.previous = Some((at, sample));
        self.cached = Some((Instant::now(), value));
    }
}

#[cfg(windows)]
static STATE: std::sync::LazyLock<tokio::sync::Mutex<State>> = std::sync::LazyLock::new(Default::default);

/// The whole request: cached answer, else a fresh sample (blocking work off the runtime).
#[cfg(windows)]
pub async fn collect(host: &str, mut services: Services, tailnet_ip: &str) -> Value {
    let mut state = STATE.lock().await;
    if let Some(value) = state.cached() {
        return value;
    }
    if state.gpu_due() {
        let gpu = nvidia().await;
        state.set_gpu(gpu);
    }
    let baseline = state.baseline();
    let sampled = tokio::task::spawn_blocking(move || {
        let statics = win::statics();
        let (before_at, before) = baseline.unwrap_or_else(|| {
            let sample = win::sample();
            let at = Instant::now();
            std::thread::sleep(Duration::from_millis(300));
            (at, sample)
        });
        let after = win::sample();
        (statics, before_at, before, Instant::now(), after, win::process_started())
    })
    .await;
    let Ok((statics, before_at, before, after_at, after, started)) = sampled else {
        return json!({"id": "pc", "name": "pc", "online": true, "error": "sampling failed"});
    };
    services.agent_since = started;
    let value = render(
        host,
        &statics,
        &before,
        &after,
        after_at.saturating_duration_since(before_at),
        state.gpu(),
        &services,
        tailnet_ip,
    );
    state.store(after_at, after, value.clone());
    value
}

/// GPU line from the driver's own nvidia-smi, if present. Hidden window, below-normal priority.
#[cfg(windows)]
async fn nvidia() -> Option<Gpu> {
    let exe = std::path::PathBuf::from(std::env::var_os("SystemRoot")?).join("System32").join("nvidia-smi.exe");
    if !exe.is_file() {
        return None;
    }
    let mut command = tokio::process::Command::new(exe);
    command
        .args([
            "--query-gpu=name,temperature.gpu,utilization.gpu,memory.used,memory.total",
            "--format=csv,noheader,nounits",
        ])
        .stdin(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .creation_flags(0x0800_4000) // CREATE_NO_WINDOW | BELOW_NORMAL_PRIORITY_CLASS
        .kill_on_drop(true);
    let output = tokio::time::timeout(Duration::from_secs(3), command.output()).await.ok()?.ok()?;
    parse_nvidia(&String::from_utf8_lossy(&output.stdout))
}

#[cfg(windows)]
pub mod win {
    //! Win32 collection. Every handle is closed; failures just drop that item.
    use super::{CpuTimes, Disk, Proc, Sample, Statics};
    use windows::{
        Win32::{
            Foundation::{CloseHandle, FILETIME, HANDLE},
            Storage::FileSystem::{GetDiskFreeSpaceExW, GetDriveTypeW, GetLogicalDrives},
            System::{
                Diagnostics::ToolHelp::{
                    CreateToolhelp32Snapshot, PROCESSENTRY32W, Process32FirstW, Process32NextW,
                    TH32CS_SNAPPROCESS,
                },
                ProcessStatus::{GetProcessMemoryInfo, PROCESS_MEMORY_COUNTERS},
                SystemInformation::{GetTickCount64, GlobalMemoryStatusEx, MEMORYSTATUSEX},
                Threading::{GetProcessTimes, GetSystemTimes, OpenProcess, PROCESS_QUERY_LIMITED_INFORMATION},
            },
        },
        core::PCWSTR,
    };

    fn ft(value: FILETIME) -> u64 {
        (u64::from(value.dwHighDateTime) << 32) | u64::from(value.dwLowDateTime)
    }

    pub fn cpu_times() -> CpuTimes {
        let (mut idle, mut kernel, mut user) = (FILETIME::default(), FILETIME::default(), FILETIME::default());
        // SAFETY: valid out-pointers for the call's duration.
        if unsafe { GetSystemTimes(Some(&mut idle), Some(&mut kernel), Some(&mut user)) }.is_err() {
            return CpuTimes::default();
        }
        CpuTimes { idle: ft(idle), kernel: ft(kernel), user: ft(user) }
    }

    fn proc_details(pid: u32) -> Option<(u64, u64, u64)> {
        // SAFETY: the handle is checked and closed below; out-pointers live on this frame.
        unsafe {
            let handle: HANDLE = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid).ok()?;
            let (mut created, mut exited, mut kernel, mut user) =
                (FILETIME::default(), FILETIME::default(), FILETIME::default(), FILETIME::default());
            let times = GetProcessTimes(handle, &mut created, &mut exited, &mut kernel, &mut user);
            let mut counters = PROCESS_MEMORY_COUNTERS {
                cb: std::mem::size_of::<PROCESS_MEMORY_COUNTERS>() as u32,
                ..Default::default()
            };
            let memory = GetProcessMemoryInfo(handle, &mut counters, counters.cb);
            let _ = CloseHandle(handle);
            times.ok()?;
            let rss = if memory.is_ok() { counters.WorkingSetSize as u64 } else { 0 };
            Some((ft(created), ft(kernel) + ft(user), rss))
        }
    }

    pub fn processes() -> Vec<Proc> {
        let mut out = Vec::new();
        // SAFETY: the snapshot handle is closed at the end; the entry struct is sized via dwSize.
        unsafe {
            let Ok(snapshot) = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0) else {
                return out;
            };
            let mut entry = PROCESSENTRY32W { dwSize: std::mem::size_of::<PROCESSENTRY32W>() as u32, ..Default::default() };
            let mut more = Process32FirstW(snapshot, &mut entry).is_ok();
            while more {
                let pid = entry.th32ProcessID;
                let len = entry.szExeFile.iter().position(|c| *c == 0).unwrap_or(entry.szExeFile.len());
                let name = String::from_utf16_lossy(&entry.szExeFile[..len]);
                if pid != 0
                    && let Some((created, cpu, rss)) = proc_details(pid)
                {
                    out.push(Proc { pid, name, created, cpu, rss });
                }
                more = Process32NextW(snapshot, &mut entry).is_ok();
            }
            let _ = CloseHandle(snapshot);
        }
        out
    }

    /// When this agent process started, as unix seconds.
    pub fn process_started() -> u64 {
        use windows::Win32::System::Threading::GetCurrentProcess;
        let (mut created, mut exited, mut kernel, mut user) =
            (FILETIME::default(), FILETIME::default(), FILETIME::default(), FILETIME::default());
        // SAFETY: the pseudo-handle needs no closing; out-pointers live on this frame.
        if unsafe { GetProcessTimes(GetCurrentProcess(), &mut created, &mut exited, &mut kernel, &mut user) }.is_err() {
            return 0;
        }
        // FILETIME counts 100 ns since 1601-01-01.
        (ft(created) / 10_000_000).saturating_sub(11_644_473_600)
    }

    pub fn sample() -> Sample {
        Sample { cpu: cpu_times(), procs: processes() }
    }

    pub fn statics() -> Statics {
        let mut memory = MEMORYSTATUSEX { dwLength: std::mem::size_of::<MEMORYSTATUSEX>() as u32, ..Default::default() };
        // SAFETY: dwLength is set as the API requires.
        let have_memory = unsafe { GlobalMemoryStatusEx(&mut memory) }.is_ok();
        let mut disks = Vec::new();
        // SAFETY: plain queries with NUL-terminated wide strings that outlive each call.
        let mask = unsafe { GetLogicalDrives() };
        for index in 0..26u8 {
            if mask & (1 << index) == 0 {
                continue;
            }
            let root = format!("{}:\\", (b'A' + index) as char);
            let wide: Vec<u16> = root.encode_utf16().chain([0]).collect();
            if unsafe { GetDriveTypeW(PCWSTR(wide.as_ptr())) } != 3 {
                continue; // DRIVE_FIXED only
            }
            let (mut total, mut free) = (0u64, 0u64);
            if unsafe { GetDiskFreeSpaceExW(PCWSTR(wide.as_ptr()), None, Some(&mut total), Some(&mut free)) }.is_ok() {
                disks.push(Disk { mount: root[..2].to_owned(), total, free });
            }
        }
        Statics {
            // SAFETY: no arguments.
            uptime_s: unsafe { GetTickCount64() } / 1000,
            cores: std::thread::available_parallelism().map_or(1, |n| n.get() as u64),
            mem_total: if have_memory { memory.ullTotalPhys } else { 0 },
            mem_avail: if have_memory { memory.ullAvailPhys } else { 0 },
            commit_total: if have_memory { memory.ullTotalPageFile } else { 0 },
            commit_avail: if have_memory { memory.ullAvailPageFile } else { 0 },
            disks,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn proc(pid: u32, name: &str, created: u64, cpu: u64, rss: u64) -> Proc {
        Proc { pid, name: name.into(), created, cpu, rss }
    }

    #[test]
    fn cpu_pct_uses_kernel_including_idle() {
        let a = CpuTimes { idle: 1000, kernel: 1500, user: 500 };
        let b = CpuTimes { idle: 1600, kernel: 2300, user: 700 }; // total +1000, idle +600
        assert_eq!(cpu_pct(a, b), Some(40.0));
        assert_eq!(cpu_pct(a, a), None);
        assert_eq!(cpu_pct(b, a), None, "clock going backwards is ignored");
    }

    #[test]
    fn groups_by_name_and_ignores_reused_pids() {
        let before = vec![proc(10, "chrome.exe", 1, 0, 0), proc(11, "chrome.exe", 1, 0, 0), proc(20, "game.exe", 5, 0, 0)];
        let after = vec![
            proc(10, "chrome.exe", 1, 1_000_000, 100),
            proc(11, "chrome.exe", 1, 1_000_000, 300),
            // Same pid, different creation time: a new process, so no delta.
            proc(20, "game.exe", 6, 9_000_000, 50),
            proc(0, "Idle", 0, 99, 0),
        ];
        // 1 s wall (10^7) × 4 cores budget.
        let groups = grouped(&before, &after, 10_000_000, 4);
        let chrome = groups.iter().find(|g| g["name"] == "chrome.exe").unwrap();
        assert_eq!(chrome["count"], 2);
        assert_eq!(chrome["rss"], 400);
        assert_eq!(chrome["cpuPct"], 5.0);
        let game = groups.iter().find(|g| g["name"] == "game.exe").unwrap();
        assert_eq!(game["cpuPct"], 0.0);
        assert!(groups.iter().all(|g| g["name"] != "Idle"));
    }

    #[test]
    fn parses_nvidia_smi_csv() {
        let gpu = parse_nvidia("NVIDIA GeForce RTX 3080, 54, 12, 2048, 10240\n").unwrap();
        assert_eq!(gpu.name, "NVIDIA GeForce RTX 3080");
        assert_eq!(gpu.temp_c, Some(54.0));
        assert_eq!(gpu.util_pct, Some(12.0));
        assert_eq!(gpu.mem_used, Some(2048 * 1024 * 1024));
        assert_eq!(gpu.mem_total, Some(10240 * 1024 * 1024));
        assert_eq!(parse_nvidia("[N/A], [N/A], [N/A], [N/A], [N/A]").unwrap().temp_c, None);
        assert!(parse_nvidia("").is_none());
        assert!(parse_nvidia("garbage").is_none());
    }

    #[test]
    fn renders_machine_shape_the_app_reads() {
        let statics = Statics {
            uptime_s: 3600,
            cores: 2,
            mem_total: 32 << 30,
            mem_avail: 24 << 30,
            commit_total: 40 << 30,
            commit_avail: 30 << 30,
            disks: vec![Disk { mount: "C:".into(), total: 1000, free: 400 }, Disk { mount: "Z:".into(), total: 0, free: 0 }],
        };
        let before = Sample { cpu: CpuTimes { idle: 0, kernel: 0, user: 0 }, procs: vec![proc(5, "a.exe", 1, 0, 10)] };
        let after = Sample {
            cpu: CpuTimes { idle: 50, kernel: 75, user: 25 },
            procs: vec![proc(5, "a.exe", 1, 2_000_000, 10), proc(6, "b.exe", 1, 0, 99)],
        };
        let gpu = Gpu { name: "RTX".into(), temp_c: Some(50.0), util_pct: Some(3.0), mem_used: Some(1), mem_total: Some(2) };
        let services = Services { agent_since: 1700000000, viewing: true, controlling: false };
        let v = render("DESKTOP", &statics, &before, &after, Duration::from_secs(1), Some(&gpu), &services, "100.64.0.20");
        let s = &v["stats"];
        assert_eq!(v["id"], "pc");
        assert_eq!(v["online"], true);
        assert_eq!(s["cpuPct"], 50.0);
        assert_eq!(s["memory"]["used"], 8u64 << 30);
        assert_eq!(s["swap"]["used"], 10u64 << 30);
        assert_eq!(s["disks"].as_array().unwrap().len(), 1);
        assert_eq!(s["disks"][0]["used"], 600);
        assert_eq!(s["temps"][0], json!({"label": "GPU", "c": 50.0}));
        assert_eq!(s["topCpu"][0]["name"], "a.exe");
        assert_eq!(s["topCpu"][0]["cpuPct"], 10.0); // 0.2 s of 2 cores over 1 s
        assert_eq!(s["topMem"][0]["name"], "b.exe");
        assert_eq!(v["services"][1]["active"], true);
        assert_eq!(v["services"][2]["sub"], "idle");
    }

    #[test]
    fn state_caches_briefly_and_keeps_recent_baseline() {
        let mut state = State::default();
        assert!(state.cached().is_none());
        assert!(state.gpu_due());
        state.store(Instant::now(), Sample::default(), json!({"x": 1}));
        assert_eq!(state.cached(), Some(json!({"x": 1})));
        assert!(state.baseline().is_some());
        state.set_gpu(None);
        assert!(!state.gpu_due());
        assert!(state.gpu().is_none());
    }
}
