//! `GET /api/sysinfo` on the Linux PC (`--linux-pc`): the Windows answer (`render`), filled from
//! /proc, /sys and `nvidia-smi`, plus the fields only Linux has (load, temperatures, network, kernel).

use std::{
    fs,
    net::IpAddr,
    path::Path,
    sync::{LazyLock, Mutex},
    time::{Duration, Instant},
};

use axum::{Json, Router, routing::get};
use serde_json::{Value, json};

use super::{CpuTimes, Disk, GPU_TTL, Gpu, Proc, Sample, Services, State, Statics, parse_nvidia, render};

/// The kernel reports times in ticks of 1/100 s (USER_HZ, fixed on every Linux ABI we run on).
const TICK_100NS: u64 = 100_000;
const TICKS_PER_S: u64 = 100;
/// `comm` is cut at this many bytes.
const COMM_MAX: usize = 15;
const DISK_MIN: u64 = 1 << 30;

#[derive(Default)]
struct Kept {
    state: State,
    /// When the traffic counters were last read, and (received, sent) bytes.
    net: Option<(Instant, (u64, u64))>,
}

static KEPT: LazyLock<tokio::sync::Mutex<Kept>> = LazyLock::new(Default::default);
/// The last GPU line and when it was asked for: read in the background, never waited for.
static GPU: Mutex<(Option<Instant>, Option<Gpu>)> = Mutex::new((None, None));

fn read(path: impl AsRef<Path>) -> String {
    fs::read_to_string(path).unwrap_or_default()
}

fn cpu_times() -> CpuTimes {
    // cpu user nice system idle iowait irq softirq steal ...
    let stat = read("/proc/stat");
    let ticks: Vec<u64> =
        stat.lines().next().unwrap_or_default().split_whitespace().skip(1).map(|v| v.parse().unwrap_or(0)).collect();
    let at = |i: usize| ticks.get(i).copied().unwrap_or(0) * TICK_100NS;
    let idle = at(3) + at(4);
    CpuTimes { idle, kernel: idle + at(2) + at(5) + at(6) + at(7), user: at(0) + at(1) }
}

/// `pid (comm) state ppid ...`; comm may hold spaces and brackets, so fields count from the last `)`.
fn proc_of(pid: u32, page: u64) -> Option<Proc> {
    let stat = fs::read_to_string(format!("/proc/{pid}/stat")).ok()?;
    let (head, tail) = stat.rsplit_once(')')?;
    let mut name = head.split_once('(')?.1.to_owned();
    let fields: Vec<&str> = tail.split_whitespace().collect();
    let num = |i: usize| fields.get(i).and_then(|v| v.parse::<u64>().ok()).unwrap_or(0);
    if name.len() >= COMM_MAX {
        // Cut short, or a browser's content process ("Isolated Web Co"): the program's own name.
        let cmdline = fs::read(format!("/proc/{pid}/cmdline")).unwrap_or_default();
        let argv0 = String::from_utf8_lossy(cmdline.split(|b| *b == 0).next().unwrap_or_default()).into_owned();
        if let Some(full) = argv0.rsplit('/').next().filter(|full| full.starts_with(&name) || (argv0.starts_with('/') && !full.is_empty())) {
            name = full.to_owned();
        }
    }
    Some(Proc { pid, name, created: num(19), cpu: (num(11) + num(12)) * TICK_100NS, rss: num(21) * page })
}

fn sample() -> Sample {
    // SAFETY: a plain query without pointers.
    let page = u64::try_from(unsafe { libc::sysconf(libc::_SC_PAGESIZE) }).unwrap_or(4096);
    let procs = fs::read_dir("/proc")
        .into_iter()
        .flatten()
        .flatten()
        .filter_map(|item| item.file_name().to_str()?.parse().ok())
        .filter_map(|pid| proc_of(pid, page))
        .collect();
    Sample { cpu: cpu_times(), procs }
}

/// Local disks by mount point, each device once; boot partitions and removable media are left out.
fn disks() -> Vec<Disk> {
    let mut seen = Vec::new();
    let mut out = Vec::new();
    for line in read("/proc/self/mountinfo").lines() {
        let Some((mount, fs)) = line.split_once(" - ") else { continue };
        let (Some(point), Some(device)) = (mount.split(' ').nth(4), fs.split(' ').nth(1)) else { continue };
        let skipped = ["/boot", "/efi", "/run"].iter().any(|p| Path::new(point).starts_with(p));
        if !device.starts_with("/dev/") || device.starts_with("/dev/loop") || skipped || seen.contains(&device.to_owned()) {
            continue;
        }
        seen.push(device.to_owned());
        let point = point.replace("\\040", " ");
        if let (Some(free), Some(total)) = crate::browse::disk_space(Path::new(&point))
            && total >= DISK_MIN
        {
            out.push(Disk { mount: point, total, free });
        }
    }
    out
}

fn uptime_s() -> f64 {
    read("/proc/uptime").split_whitespace().next().and_then(|v| v.parse().ok()).unwrap_or(0.0)
}

fn statics() -> Statics {
    let meminfo = read("/proc/meminfo");
    let mem = |key: &str| {
        let line = meminfo.lines().find_map(|line| line.strip_prefix(key)?.strip_prefix(':'));
        line.and_then(|v| v.split_whitespace().next()?.parse::<u64>().ok()).unwrap_or(0) * 1024
    };
    Statics {
        uptime_s: uptime_s() as u64,
        cores: std::thread::available_parallelism().map_or(1, |n| n.get() as u64),
        mem_total: mem("MemTotal"),
        mem_avail: mem("MemAvailable"),
        commit_total: mem("SwapTotal"),
        commit_avail: mem("SwapFree"),
        disks: disks(),
    }
}

/// When this process started, as unix seconds.
fn process_started() -> u64 {
    let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap_or_default().as_secs_f64();
    let started = proc_of(std::process::id(), 1).map_or(0, |p| p.created) as f64 / TICKS_PER_S as f64;
    (now - uptime_s() + started) as u64
}

/// The chips the app names, first of each kind: the CPU's own sensor, the SSD.
fn temps() -> Vec<Value> {
    let mut out: Vec<(&str, f64)> = Vec::new();
    for item in fs::read_dir("/sys/class/hwmon").into_iter().flatten().flatten() {
        let label = match read(item.path().join("name")).trim() {
            "k10temp" | "coretemp" | "zenpower" => "CPU",
            "nvme" => "NVMe",
            _ => continue,
        };
        if let Ok(milli) = read(item.path().join("temp1_input")).trim().parse::<f64>()
            && !out.iter().any(|(seen, _)| *seen == label)
        {
            out.push((label, super::round1(milli / 1000.0)));
        }
    }
    out.sort_by_key(|(label, _)| *label);
    out.into_iter().map(|(label, c)| json!({"label": label, "c": c})).collect()
}

/// The interface of the default route.
fn uplink() -> Option<String> {
    let routes = read("/proc/net/route");
    let line = routes.lines().skip(1).find(|line| line.split_whitespace().nth(1) == Some("00000000"))?;
    line.split_whitespace().next().map(str::to_owned)
}

/// (received, sent) bytes of `interface` since boot.
fn traffic(interface: &str) -> Option<(u64, u64)> {
    let dev = read("/proc/net/dev");
    let line = dev.lines().find_map(|line| line.trim_start().strip_prefix(interface)?.strip_prefix(':'))?;
    let fields: Vec<&str> = line.split_whitespace().collect();
    Some((fields.first()?.parse().ok()?, fields.get(8)?.parse().ok()?))
}

/// Our address on the way out: the kernel picks it for a UDP socket, nothing is sent.
fn lan_ip() -> Option<IpAddr> {
    let socket = std::net::UdpSocket::bind("0.0.0.0:0").ok()?;
    socket.connect("192.0.2.1:9").ok()?;
    socket.local_addr().ok().map(|addr| addr.ip()).filter(|ip| !ip.is_unspecified())
}

/// Starts a GPU read when one is due. The answer is there for the next reply, or for this one if
/// the driver is quick.
fn refresh_gpu() {
    const EXE: &str = "/usr/bin/nvidia-smi";
    let Ok(mut gpu) = GPU.lock() else { return };
    if gpu.0.is_some_and(|at| at.elapsed() < GPU_TTL) {
        return;
    }
    gpu.0 = Some(Instant::now());
    drop(gpu);
    tokio::spawn(async {
        let mut command = tokio::process::Command::new(EXE);
        command
            .args([
                "--query-gpu=name,temperature.gpu,utilization.gpu,memory.used,memory.total",
                "--format=csv,noheader,nounits",
            ])
            .stdin(std::process::Stdio::null())
            .stderr(std::process::Stdio::null())
            .kill_on_drop(true);
        let output = tokio::time::timeout(Duration::from_secs(5), command.output()).await;
        let line = output.ok().and_then(Result::ok).and_then(|out| parse_nvidia(&String::from_utf8_lossy(&out.stdout)));
        if let Ok(mut gpu) = GPU.lock() {
            gpu.1 = line;
        }
    });
}

async fn collect(host: &str, tailnet_ip: &str) -> Value {
    let mut kept = KEPT.lock().await;
    if let Some(value) = kept.state.cached() {
        return value;
    }
    refresh_gpu();
    let (baseline, net_before) = (kept.state.baseline(), kept.net);
    let sampled = tokio::task::spawn_blocking(move || {
        let interface = uplink();
        let net = || interface.as_deref().and_then(traffic).map(|bytes| (Instant::now(), bytes));
        let (before_at, before, net_before) = match baseline {
            Some((at, sample)) => (at, sample, net_before),
            None => {
                let (sample, net) = (sample(), net());
                let at = Instant::now();
                std::thread::sleep(Duration::from_millis(300));
                (at, sample, net)
            }
        };
        let (after, after_at, net_after) = (sample(), Instant::now(), net());
        let rates = net_before.zip(net_after).and_then(|((from, old), (to, new))| {
            let seconds = to.saturating_duration_since(from).as_secs_f64();
            let rate = |old: u64, new: u64| Some((new.checked_sub(old)? as f64 / seconds) as u64);
            (seconds > 0.0).then_some((rate(old.0, new.0)?, rate(old.1, new.1)?))
        });
        let os = read("/etc/os-release");
        let os = os.lines().find_map(|line| line.strip_prefix("PRETTY_NAME=")).map(|v| v.trim_matches('"').to_owned());
        let load: Vec<f64> = read("/proc/loadavg").split_whitespace().take(3).filter_map(|v| v.parse().ok()).collect();
        let extra = json!({
            "load": load,
            "temps": temps(),
            "os": os.unwrap_or_else(|| "Linux".into()),
            "kernel": read("/proc/sys/kernel/osrelease").trim(),
            "lanIp": lan_ip(),
            "rxBps": rates.map(|r| r.0),
            "txBps": rates.map(|r| r.1),
        });
        (statics(), before_at, before, after_at, after, net_after, process_started(), extra)
    })
    .await;
    let Ok((statics, before_at, before, after_at, after, net, agent_since, mut extra)) = sampled else {
        return json!({"id": "pc", "name": "pc", "online": true, "error": "sampling failed"});
    };
    let gpu = GPU.lock().ok().and_then(|gpu| gpu.1.clone());
    let services = Services { agent_since, viewing: crate::linux::screen::viewing(), controlling: crate::linux::input::controlling() };
    let elapsed = after_at.saturating_duration_since(before_at);
    let mut value = render(host, &statics, &before, &after, elapsed, gpu.as_ref(), &services, tailnet_ip);
    let stats = &mut value["stats"];
    stats["swapLabel"] = "Swap".into();
    for key in ["lanIp", "rxBps", "txBps"] {
        stats["network"][key] = extra[key].take();
    }
    for key in ["load", "os", "kernel"] {
        stats[key] = extra[key].take();
    }
    if let (Some(all), Some(own)) = (stats["temps"].as_array_mut(), extra["temps"].as_array_mut()) {
        all.splice(0..0, own.drain(..));
    }
    kept.net = net;
    kept.state.store(after_at, after, value.clone());
    value
}

pub fn router<S: Clone + Send + Sync + 'static>(host: &str, tailnet_ip: IpAddr) -> Router<S> {
    let (host, ip) = (host.to_owned(), tailnet_ip.to_string());
    Router::new().route(
        "/api/sysinfo",
        get(move || async move { Json(collect(&host, &ip).await) }),
    )
}
