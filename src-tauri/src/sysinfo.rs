//! Real system readings (no fake numbers): LAN addresses, battery,
//! disk, CPU/RAM/GPU for Task Manager, clipboard, Finder reveal.
//! Anything that cannot be measured on this machine is reported as
//! `None` / `-1` so the UI shows a dash instead of a made-up value.
//! The macOS paths mirror mydesk-rebuild/server.js exactly
//! (`top -l 2`, `vm_stat`, `ioreg`, `pmset`, `ps`).

use serde_json::{json, Value};
use std::io::Write;
use std::net::{Ipv4Addr, UdpSocket};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::Duration;

pub fn home_dir() -> PathBuf {
    std::env::var_os("HOME")
        .map(PathBuf::from)
        .or_else(|| std::env::var_os("USERPROFILE").map(PathBuf::from))
        .unwrap_or_else(|| PathBuf::from("."))
}

pub fn downloads_dir() -> PathBuf {
    if let Ok(d) = std::env::var("MYDESK_SAVE_DIR") {
        if !d.is_empty() {
            return PathBuf::from(d);
        }
    }
    home_dir().join("Downloads")
}

/// App data folder. On macOS this is the Tauri identifier folder, so
/// the prototype never touches the current app's data.
pub fn app_data_dir() -> PathBuf {
    for var in ["MYDESK_DATA_DIR", "MYDESK_APP_HOME"] {
        if let Ok(d) = std::env::var(var) {
            if !d.is_empty() {
                return PathBuf::from(d);
            }
        }
    }
    #[cfg(target_os = "macos")]
    {
        home_dir().join("Library/Application Support/com.rn.twindesk.tauri")
    }
    #[cfg(target_os = "windows")]
    {
        std::env::var_os("APPDATA")
            .map(PathBuf::from)
            .unwrap_or_else(home_dir)
            .join("com.rn.twindesk.tauri")
    }
    #[cfg(not(any(target_os = "macos", target_os = "windows")))]
    {
        home_dir().join(".local/share/com.rn.twindesk.tauri")
    }
}

pub fn cache_dir() -> PathBuf {
    app_data_dir().join("cache")
}

pub fn hostname() -> String {
    // Cached: state polling calls this several times a second and
    // scutil/hostname are subprocesses.
    static CACHE: std::sync::OnceLock<String> = std::sync::OnceLock::new();
    CACHE.get_or_init(hostname_uncached).clone()
}

fn hostname_uncached() -> String {
    if let Ok(h) = std::env::var("MYDESK_DEVICE_NAME") {
        if !h.trim().is_empty() {
            return h.trim().to_string();
        }
    }
    #[cfg(target_os = "macos")]
    {
        if let Some(out) = run_capture("scutil", &["--get", "ComputerName"], 3000) {
            let name = out.trim().to_string();
            if !name.is_empty() {
                return name;
            }
        }
    }
    run_capture("hostname", &[], 3000)
        .map(|s| s.trim().trim_end_matches(".local").to_string())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| "MyDesk Plus".to_string())
}

/// Run a command, capture stdout, kill it after `timeout_ms`.
/// UTF-8 locale is forced so Hindi clipboard text survives pbcopy.
pub fn run_capture(file: &str, args: &[&str], timeout_ms: u64) -> Option<String> {
    run_capture_input(file, args, None, timeout_ms).map(|(out, _)| out)
}

pub fn run_capture_input(
    file: &str,
    args: &[&str],
    input: Option<&str>,
    timeout_ms: u64,
) -> Option<(String, bool)> {
    let mut cmd = Command::new(file);
    // rn (28 Dec 2026): PC par PowerShell window kabhi
    // saamne nahi aayegi — har PowerShell call hidden.
    if file.to_ascii_lowercase().contains("powershell") {
        cmd.args(["-WindowStyle", "Hidden"]);
    }
    cmd.args(args)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .env("LANG", "en_US.UTF-8")
        .env("LC_ALL", "en_US.UTF-8");
    #[cfg(target_os = "windows")]
    {
        use std::os::windows::process::CommandExt;
        cmd.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
    }
    let mut child = cmd.spawn().ok()?;
    if let Some(text) = input {
        if let Some(mut stdin) = child.stdin.take() {
            let _ = stdin.write_all(text.as_bytes());
        }
    } else {
        drop(child.stdin.take());
    }
    let (tx, rx) = std::sync::mpsc::channel();
    std::thread::spawn(move || {
        let _ = tx.send(child.wait_with_output());
    });
    match rx.recv_timeout(Duration::from_millis(timeout_ms)) {
        Ok(Ok(out)) => Some((
            String::from_utf8_lossy(&out.stdout).to_string(),
            out.status.success(),
        )),
        _ => None, // timed out / failed to wait: caller reports honestly
    }
}

pub fn spawn_detached(file: &str, args: &[&str]) -> Result<(), String> {
    let mut cmd = Command::new(file);
    // rn (28 Dec 2026): PC par PowerShell window kabhi
    // saamne nahi aayegi — har PowerShell call hidden.
    if file.to_ascii_lowercase().contains("powershell") {
        cmd.args(["-WindowStyle", "Hidden"]);
    }
    cmd.args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    #[cfg(target_os = "windows")]
    {
        use std::os::windows::process::CommandExt;
        // Explorer ko window chahiye (search Find);
        // baaki sab hidden (koi console nahi).
        if !file.to_ascii_lowercase().contains("explorer") {
            cmd.creation_flags(0x0800_0000);
        }
    }
    cmd.spawn()
        .map(|_| ())
        .map_err(|e| format!("{file} could not start: {e}"))
}

// ------------------------------------------------------------ network

#[derive(Clone, Debug)]
pub struct Iface {
    pub name: String,
    pub ip: Ipv4Addr,
    pub netmask: Option<Ipv4Addr>,
    pub mac: String,
}

fn usable_ipv4(ip: Ipv4Addr) -> bool {
    let o = ip.octets();
    if ip.is_loopback() || ip.is_unspecified() {
        return false;
    }
    if o[0] == 169 && o[1] == 254 {
        return false; // link-local
    }
    if o[0] == 100 && (64..=127).contains(&o[1]) {
        return false; // CGNAT / Tailscale
    }
    if o[0] == 198 && (o[1] == 18 || o[1] == 19) {
        return false; // benchmarking / VPN fake-IP range
    }
    true
}

fn iface_score(name: &str, ip: Ipv4Addr) -> i32 {
    let o = ip.octets();
    let mut score = if o[0] == 192 && o[1] == 168 {
        0
    } else if o[0] == 172 && (16..=31).contains(&o[1]) {
        1
    } else if o[0] == 10 {
        2
    } else {
        3
    };
    let lower = name.to_ascii_lowercase();
    if lower == "en0" || lower == "en1" {
        score -= 20;
    } else if lower.starts_with("en")
        || lower.starts_with("eth")
        || lower.starts_with("wlan")
        || lower.contains("wi-fi")
        || lower.contains("wifi")
    {
        score -= 8;
    }
    if ["utun", "vmnet", "docker", "bridge", "awdl", "llw", "vnic", "tun", "tap", "ppp"]
        .iter()
        .any(|p| lower.starts_with(p))
    {
        score += 1000;
    }
    score
}

/// All real LAN IPv4 interfaces, best (Wi-Fi/Ethernet) first.
pub fn lan_ifaces() -> Vec<Iface> {
    let mut out: Vec<Iface> = Vec::new();
    #[cfg(target_os = "macos")]
    {
        if let Some(text) = run_capture("/sbin/ifconfig", &[], 4000) {
            let mut name = String::new();
            let mut mac = String::new();
            for line in text.lines() {
                if !line.starts_with(|c: char| c.is_whitespace()) {
                    name = line.split(':').next().unwrap_or("").to_string();
                    mac = String::new();
                }
                let t = line.trim();
                if let Some(rest) = t.strip_prefix("ether ") {
                    mac = rest.trim().to_string();
                }
                if let Some(rest) = t.strip_prefix("inet ") {
                    let parts: Vec<&str> = rest.split_whitespace().collect();
                    if let Some(ip) = parts.first().and_then(|s| s.parse::<Ipv4Addr>().ok()) {
                        if usable_ipv4(ip) {
                            let netmask = parts
                                .windows(2)
                                .find(|w| w[0] == "netmask")
                                .and_then(|w| parse_netmask(w[1]));
                            out.push(Iface {
                                name: name.clone(),
                                ip,
                                netmask,
                                mac: mac.clone(),
                            });
                        }
                    }
                }
            }
        }
    }
    #[cfg(target_os = "linux")]
    {
        if let Some(text) = run_capture("ip", &["-o", "-4", "addr", "show"], 4000) {
            for line in text.lines() {
                // 2: eth0    inet 192.168.1.5/24 brd ... scope global eth0
                let parts: Vec<&str> = line.split_whitespace().collect();
                if parts.len() < 4 {
                    continue;
                }
                let name = parts[1].trim_end_matches(':').to_string();
                if let Some(cidr) = parts.get(3) {
                    if let Some((ip_s, prefix_s)) = cidr.split_once('/') {
                        if let Ok(ip) = ip_s.parse::<Ipv4Addr>() {
                            if usable_ipv4(ip) {
                                let prefix: u32 = prefix_s.parse().unwrap_or(24);
                                let mask = if prefix == 0 {
                                    0
                                } else {
                                    u32::MAX << (32 - prefix.min(32))
                                };
                                out.push(Iface {
                                    name,
                                    ip,
                                    netmask: Some(Ipv4Addr::from(mask)),
                                    mac: String::new(),
                                });
                            }
                        }
                    }
                }
            }
        }
    }
    #[cfg(target_os = "windows")]
    {
        if let Some(text) = run_capture("ipconfig", &[], 6000) {
            let mut name = String::new();
            let mut pending_ip: Option<Ipv4Addr> = None;
            for line in text.lines() {
                if !line.starts_with(|c: char| c.is_whitespace()) && line.contains(':') {
                    name = line.trim_end_matches(':').trim().to_string();
                }
                let t = line.trim();
                if t.starts_with("IPv4") {
                    if let Some(v) = t.split(':').nth(1) {
                        pending_ip = v.trim().parse::<Ipv4Addr>().ok().filter(|ip| usable_ipv4(*ip));
                    }
                } else if t.starts_with("Subnet Mask") {
                    if let (Some(ip), Some(v)) = (pending_ip.take(), t.split(':').nth(1)) {
                        out.push(Iface {
                            name: name.clone(),
                            ip,
                            netmask: v.trim().parse::<Ipv4Addr>().ok(),
                            mac: String::new(),
                        });
                    }
                }
            }
        }
    }
    if out.is_empty() {
        // UDP connect trick: the kernel picks the real outbound IP.
        if let Ok(sock) = UdpSocket::bind("0.0.0.0:0") {
            if sock.connect("8.8.8.8:80").is_ok() {
                if let Ok(addr) = sock.local_addr() {
                    if let std::net::IpAddr::V4(ip) = addr.ip() {
                        if usable_ipv4(ip) {
                            out.push(Iface {
                                name: String::new(),
                                ip,
                                netmask: Some(Ipv4Addr::new(255, 255, 255, 0)),
                                mac: String::new(),
                            });
                        }
                    }
                }
            }
        }
    }
    out.sort_by_key(|i| iface_score(&i.name, i.ip));
    out.dedup_by(|a, b| a.ip == b.ip);
    out
}

#[cfg_attr(not(target_os = "macos"), allow(dead_code))]
fn parse_netmask(s: &str) -> Option<Ipv4Addr> {
    if let Ok(ip) = s.parse::<Ipv4Addr>() {
        return Some(ip);
    }
    // macOS ifconfig prints hex: netmask 0xffffff00
    let hex = s.strip_prefix("0x")?;
    let v = u32::from_str_radix(hex, 16).ok()?;
    Some(Ipv4Addr::from(v))
}

pub fn lan_ips() -> Vec<String> {
    lan_ifaces().iter().map(|i| i.ip.to_string()).collect()
}

pub fn lan_ip() -> String {
    lan_ips()
        .into_iter()
        .next()
        .unwrap_or_else(|| "127.0.0.1".to_string())
}

pub fn mac_address() -> String {
    for iface in lan_ifaces() {
        if !iface.mac.is_empty() && iface.mac != "00:00:00:00:00:00" {
            return iface.mac;
        }
    }
    String::new()
}

/// Subnet broadcast addresses for UDP discovery.
pub fn broadcast_targets() -> Vec<String> {
    let mut out = vec!["255.255.255.255".to_string()];
    for iface in lan_ifaces() {
        if let Some(mask) = iface.netmask {
            let b = Ipv4Addr::from(u32::from(iface.ip) | !u32::from(mask));
            let s = b.to_string();
            if !out.contains(&s) {
                out.push(s);
            }
        }
    }
    out
}

/// Gateway `.1` of every local subnet (phone-hotspot case: the phone
/// is the gateway, so Connect must try `.1` when discovery is stale).
pub fn gateway_candidates() -> Vec<String> {
    let mut out = Vec::new();
    for iface in lan_ifaces() {
        if let Some(mask) = iface.netmask {
            let net = u32::from(iface.ip) & u32::from(mask);
            let gw = Ipv4Addr::from((net & 0xffff_ff00) | 1);
            let s = gw.to_string();
            if gw != iface.ip && !out.contains(&s) {
                out.push(s);
            }
        }
    }
    out
}

// ------------------------------------------------------------- system

pub fn format_bytes(n: u64) -> String {
    if n == 0 {
        return String::new();
    }
    let units = ["B", "KB", "MB", "GB", "TB"];
    let mut v = n as f64;
    let mut i = 0;
    while v >= 1024.0 && i < units.len() - 1 {
        v /= 1024.0;
        i += 1;
    }
    if v >= 100.0 {
        format!("{} {}", v.round() as u64, units[i])
    } else {
        format!("{v:.1} {}", units[i])
    }
}


// ------------------------------------------------- Windows stats (ek call)
// rn (28 Dec 2026): PC bar-bar disconnect ho raha tha aur
// latency 2021 ms dikhi. Jad: har stats poll par 5-6 alag
// PowerShell process (CPU/GPU/RAM/disk/battery) chalte the,
// PC slow pad jaata tha, lite ping bhi der se jawab deta
// tha aur phone ek fail par disconnected maan leta tha.
// Ab Windows ke saare stats EK hidden PowerShell call se
// aate hain aur 8 second cache rehte hain.
#[cfg(target_os = "windows")]
#[derive(Clone, Default)]
struct WinStats {
    cpu: Option<f64>,
    gpu: Option<f64>,
    ram: Option<f64>,
    disk_used: u64,
    disk_free: u64,
    battery: Option<i64>,
    charging: bool,
}

#[cfg(target_os = "windows")]
fn windows_stats() -> WinStats {
    use std::sync::Mutex;
    static CACHE: Mutex<Option<(std::time::Instant, WinStats)>> =
        Mutex::new(None);
    if let Ok(g) = CACHE.lock() {
        if let Some((at, v)) = &*g {
            if at.elapsed() < Duration::from_secs(8) {
                return v.clone();
            }
        }
    }
    let script = concat!(
        "$cpu=(Get-CimInstance Win32_Processor | Measure-Object ",
        "-Property LoadPercentage -Average).Average; ",
        "$os=Get-CimInstance Win32_OperatingSystem; ",
        "$ram=if($os.TotalVisibleMemorySize -gt 0)",
        "{100*(1-$os.FreePhysicalMemory/$os.TotalVisibleMemorySize)}else{-1}; ",
        "$d=Get-PSDrive -Name $env:SystemDrive.TrimEnd(':'); ",
        "$b=Get-CimInstance Win32_Battery | Select-Object -First 1; ",
        "$gpu=-1; try { $s=(Get-Counter ",
        "'\\GPU Engine(*engtype_3D)\\Utilization Percentage' ",
        "-ErrorAction Stop).CounterSamples | Measure-Object ",
        "-Property CookedValue -Sum; if($null -ne $s.Sum){$gpu=$s.Sum} } catch {}; ",
        "\"$cpu|$gpu|$ram|$($d.Used)|$($d.Free)|",
        "$($b.EstimatedChargeRemaining)|$($b.BatteryStatus)\""
    );
    let mut out = WinStats::default();
    if let Some(text) = run_capture(
        "powershell",
        &["-NoProfile", "-Command", script],
        12000,
    ) {
        let line = text.lines().rev()
            .find(|l| l.contains('|')).unwrap_or("");
        let f: Vec<&str> = line.split('|').collect();
        let num = |i: usize| f.get(i)
            .and_then(|v| v.trim().parse::<f64>().ok());
        out.cpu = num(0).filter(|v| *v >= 0.0);
        out.gpu = num(1).filter(|v| *v >= 0.0)
            .map(|v| v.clamp(0.0, 100.0));
        out.ram = num(2).filter(|v| *v >= 0.0);
        out.disk_used = num(3).unwrap_or(0.0) as u64;
        out.disk_free = num(4).unwrap_or(0.0) as u64;
        out.battery = num(5).map(|v| v as i64)
            .filter(|v| (0..=100).contains(v));
        let status = num(6).unwrap_or(0.0) as i64;
        out.charging = [2, 3, 6, 7, 8, 9].contains(&status);
    }
    if let Ok(mut g) = CACHE.lock() {
        *g = Some((std::time::Instant::now(), out.clone()));
    }
    out
}

/// Battery/storage ke liye cache wala rasta (30s): state
/// poll / mac_status har baar subprocess na chalaye.
pub fn battery_info_cached() -> (Option<i64>, bool) {
    use std::sync::Mutex;
    static CACHE: Mutex<Option<(std::time::Instant, (Option<i64>, bool))>> =
        Mutex::new(None);
    if let Ok(g) = CACHE.lock() {
        if let Some((at, v)) = &*g {
            if at.elapsed() < Duration::from_secs(30) {
                return *v;
            }
        }
    }
    let v = battery_info();
    if let Ok(mut g) = CACHE.lock() {
        *g = Some((std::time::Instant::now(), v));
    }
    v
}

pub fn disk_info_cached() -> (u64, u64, u64) {
    use std::sync::Mutex;
    static CACHE: Mutex<Option<(std::time::Instant, (u64, u64, u64))>> =
        Mutex::new(None);
    if let Ok(g) = CACHE.lock() {
        if let Some((at, v)) = &*g {
            if at.elapsed() < Duration::from_secs(30) {
                return *v;
            }
        }
    }
    let v = disk_info();
    if let Ok(mut g) = CACHE.lock() {
        *g = Some((std::time::Instant::now(), v));
    }
    v
}

/// (used, total, free) bytes of the home volume; zeros if unmeasurable.
pub fn disk_info() -> (u64, u64, u64) {
    #[cfg(target_os = "windows")]
    {
        let s = windows_stats();
        if s.disk_used + s.disk_free > 0 {
            return (s.disk_used, s.disk_used + s.disk_free, s.disk_free);
        }
        return (0, 0, 0);
    }
    #[cfg(not(target_os = "windows"))]
    {
        let home = home_dir();
        if let Some(text) = run_capture("df", &["-k", &home.to_string_lossy()], 4000) {
            for line in text.lines().skip(1) {
                let f: Vec<&str> = line.split_whitespace().collect();
                // Filesystem 1024-blocks Used Available Capacity Mounted
                if f.len() >= 4 {
                    if let (Ok(total_k), Ok(avail_k)) =
                        (f[1].parse::<u64>(), f[3].parse::<u64>())
                    {
                        let total = total_k * 1024;
                        let free = avail_k * 1024;
                        return (total.saturating_sub(free), total, free);
                    }
                }
            }
        }
    }
    #[cfg(target_os = "windows")]
    {
        if let Some(text) = run_capture(
            "powershell",
            &[
                "-NoProfile",
                "-Command",
                "$d=Get-PSDrive -Name $env:SystemDrive.TrimEnd(':'); \"$($d.Used) $($d.Free)\"",
            ],
            8000,
        ) {
            let f: Vec<&str> = text.split_whitespace().collect();
            if f.len() >= 2 {
                if let (Ok(used), Ok(free)) = (f[0].parse::<u64>(), f[1].parse::<u64>()) {
                    return (used, used + free, free);
                }
            }
        }
    }
    (0, 0, 0)
}

pub fn battery_info() -> (Option<i64>, bool) {
    #[cfg(target_os = "windows")]
    {
        // Desktop PC par battery na ho to None = dash,
        // storage phir bhi dikhega (rn: dono gayab the).
        let s = windows_stats();
        return (s.battery, s.charging);
    }
    #[cfg(target_os = "macos")]
    {
        if let Some(text) = run_capture("pmset", &["-g", "batt"], 4000) {
            for token in text.split(|c: char| !(c.is_ascii_digit() || c == '%')) {
                if let Some(num) = token.strip_suffix('%') {
                    if let Ok(pct) = num.parse::<i64>() {
                        let charging = text.contains("charging")
                            || text.contains("charged")
                            || text.contains("AC Power");
                        return (Some(pct), charging);
                    }
                }
            }
        }
    }
    #[cfg(target_os = "linux")]
    {
        let base = Path::new("/sys/class/power_supply");
        if let Ok(entries) = std::fs::read_dir(base) {
            for entry in entries.flatten() {
                let cap = entry.path().join("capacity");
                if let Ok(text) = std::fs::read_to_string(&cap) {
                    if let Ok(pct) = text.trim().parse::<i64>() {
                        let status = std::fs::read_to_string(entry.path().join("status"))
                            .unwrap_or_default()
                            .to_ascii_lowercase();
                        return (Some(pct), status.contains("charging") || status.contains("full"));
                    }
                }
            }
        }
    }
    #[cfg(target_os = "windows")]
    {
        if let Some(text) = run_capture(
            "powershell",
            &[
                "-NoProfile",
                "-Command",
                "Get-CimInstance Win32_Battery | Select-Object -First 1 EstimatedChargeRemaining,BatteryStatus | ConvertTo-Json -Compress",
            ],
            8000,
        ) {
            if let Ok(v) = serde_json::from_str::<Value>(&text) {
                if let Some(pct) = v.get("EstimatedChargeRemaining").and_then(|x| x.as_i64()) {
                    let status = v.get("BatteryStatus").and_then(|x| x.as_i64()).unwrap_or(0);
                    return (Some(pct), [2, 3, 6, 7, 8, 9].contains(&status));
                }
            }
        }
    }
    (None, false)
}

fn pct_or_minus1(v: Option<f64>) -> i64 {
    match v {
        Some(x) if x.is_finite() => x.round().clamp(0.0, 100.0) as i64,
        _ => -1,
    }
}

fn cpu_percent() -> Option<f64> {
    #[cfg(target_os = "windows")]
    {
        return windows_stats().cpu;
    }
    #[cfg(target_os = "macos")]
    {
        // Two samples: the first is a since-boot average, the second
        // is the real current load (same as server.js).
        if let Some(text) = run_capture("top", &["-l", "2", "-n", "0", "-s", "1"], 9000) {
            let line = text.lines().filter(|l| l.starts_with("CPU usage:")).last()?;
            let mut user = None;
            let mut sys = None;
            for part in line.split(',') {
                let p = part.trim();
                if let Some(v) = p.strip_suffix("% user") {
                    user = v.trim().trim_start_matches("CPU usage:").trim().parse::<f64>().ok();
                } else if let Some(v) = p.strip_suffix("% sys") {
                    sys = v.trim().parse::<f64>().ok();
                }
            }
            if let (Some(u), Some(s)) = (user, sys) {
                return Some(u + s);
            }
        }
    }
    #[cfg(target_os = "linux")]
    {
        fn sample() -> Option<(u64, u64)> {
            let text = std::fs::read_to_string("/proc/stat").ok()?;
            let line = text.lines().next()?;
            let nums: Vec<u64> = line
                .split_whitespace()
                .skip(1)
                .filter_map(|s| s.parse().ok())
                .collect();
            if nums.len() < 5 {
                return None;
            }
            let idle = nums[3] + nums[4];
            let total: u64 = nums.iter().sum();
            Some((idle, total))
        }
        let (idle1, total1) = sample()?;
        std::thread::sleep(Duration::from_millis(250));
        let (idle2, total2) = sample()?;
        let dt = total2.saturating_sub(total1);
        if dt == 0 {
            return None;
        }
        let di = idle2.saturating_sub(idle1);
        return Some(100.0 * (1.0 - di as f64 / dt as f64));
    }
    #[cfg(target_os = "windows")]
    {
        if let Some(text) = run_capture(
            "powershell",
            &[
                "-NoProfile",
                "-Command",
                "(Get-CimInstance Win32_Processor | Measure-Object -Property LoadPercentage -Average).Average",
            ],
            9000,
        ) {
            return text.trim().parse::<f64>().ok();
        }
    }
    #[allow(unreachable_code)]
    None
}

fn gpu_percent() -> Option<f64> {
    #[cfg(target_os = "windows")]
    {
        return windows_stats().gpu;
    }
    #[cfg(target_os = "macos")]
    {
        // rn (27 Dec 2026): GPU "-" dikh raha tha. Apple
        // Silicon par class AGXAccelerator hai aur key
        // PerformanceStatistics ke andar hoti hai; purana
        // sirf-IOAccelerator rasta wahan khaali laut-ta tha.
        // Teeno class + dono key naam try karo.
        for class in ["IOAccelerator", "AGXAccelerator",
                      "IOGPUDevice"] {
            let Some(text) = run_capture(
                "ioreg",
                &["-r", "-d", "1", "-w", "0", "-c", class],
                8000,
            ) else { continue };
            // rn (28 Dec 2026): GPU phir "-" dikha.
            // PerformanceStatistics ek hi line me poora
            // dict hota hai: {"Device Utilization %"=12,
            // "Renderer Utilization %"=...} — line ke
            // aakhri '=' ka number GPU ka nahi hota tha,
            // parse fail = dash. Ab key ke theek baad
            // wala number padho.
            for key in ["Device Utilization %",
                        "GPU Activity(%)",
                        "\"Utilization %\"",
                        "Renderer Utilization %"] {
                if let Some(at) = text.find(key) {
                    let rest = &text[at + key.len()..];
                    if let Some(eq) = rest.find('=') {
                        let digits: String = rest[eq + 1..]
                            .trim_start()
                            .chars()
                            .take_while(|c| {
                                c.is_ascii_digit() || *c == '.'
                            })
                            .collect();
                        if let Ok(n) = digits.parse::<f64>() {
                            return Some(n.clamp(0.0, 100.0));
                        }
                    }
                }
            }
        }
        None
    }
    #[cfg(target_os = "windows")]
    {
        // rn (27 Dec 2026, 1.0.9): PC GPU usage Android par
        // nahi dikh raha tha kyunki Windows par gpu hamesha
        // None (-1) jaata tha. Windows GPU Engine 3D counter
        // ka asal sum; counter na mile (purana Windows /
        // localized naam) to None = dash, fake number nahi.
        if let Some(text) = run_capture(
            "powershell",
            &[
                "-NoProfile",
                "-Command",
                "(Get-Counter '\\GPU Engine(*engtype_3D)\\Utilization Percentage' -ErrorAction SilentlyContinue).CounterSamples | Measure-Object -Property CookedValue -Sum | Select-Object -ExpandProperty Sum",
            ],
            9000,
        ) {
            if let Ok(v) = text.trim().parse::<f64>() {
                return Some(v.clamp(0.0, 100.0));
            }
        }
        None
    }
    #[cfg(not(any(target_os = "macos", target_os = "windows")))]
    {
        None
    }
}

fn ram_percent() -> Option<f64> {
    #[cfg(target_os = "windows")]
    {
        return windows_stats().ram;
    }
    #[cfg(target_os = "macos")]
    {
        if let Some(text) = run_capture("vm_stat", &[], 5000) {
            let page_size = text
                .lines()
                .next()
                .and_then(|l| {
                    l.split("page size of ")
                        .nth(1)
                        .and_then(|r| r.split_whitespace().next())
                        .and_then(|n| n.parse::<u64>().ok())
                })
                .unwrap_or(16384);
            let pages = |label: &str| -> u64 {
                text.lines()
                    .find(|l| l.starts_with(label))
                    .and_then(|l| l.rsplit(':').next())
                    .map(|v| v.trim().trim_end_matches('.').parse::<u64>().unwrap_or(0))
                    .unwrap_or(0)
            };
            let free = (pages("Pages free")
                + pages("Pages inactive")
                + pages("Pages speculative"))
                * page_size;
            if let Some(total) = total_mem() {
                if total > 0 && free > 0 {
                    return Some((total.saturating_sub(free)) as f64 / total as f64 * 100.0);
                }
            }
        }
    }
    #[cfg(target_os = "linux")]
    {
        let text = std::fs::read_to_string("/proc/meminfo").ok()?;
        let get = |label: &str| -> Option<u64> {
            text.lines()
                .find(|l| l.starts_with(label))
                .and_then(|l| l.split_whitespace().nth(1))
                .and_then(|n| n.parse::<u64>().ok())
        };
        let total = get("MemTotal:")?;
        let avail = get("MemAvailable:")?;
        if total > 0 {
            return Some((total.saturating_sub(avail)) as f64 / total as f64 * 100.0);
        }
        return None;
    }
    #[cfg(target_os = "windows")]
    {
        if let Some(text) = run_capture(
            "powershell",
            &[
                "-NoProfile",
                "-Command",
                "$o=Get-CimInstance Win32_OperatingSystem; \"$($o.TotalVisibleMemorySize) $($o.FreePhysicalMemory)\"",
            ],
            9000,
        ) {
            let f: Vec<&str> = text.split_whitespace().collect();
            if f.len() >= 2 {
                if let (Ok(total), Ok(free)) = (f[0].parse::<f64>(), f[1].parse::<f64>()) {
                    if total > 0.0 {
                        return Some((total - free) / total * 100.0);
                    }
                }
            }
        }
    }
    #[allow(unreachable_code)]
    None
}

#[cfg_attr(not(target_os = "macos"), allow(dead_code))]
fn total_mem() -> Option<u64> {
    #[cfg(target_os = "macos")]
    {
        run_capture("/usr/sbin/sysctl", &["-n", "hw.memsize"], 4000)
            .and_then(|s| s.trim().parse::<u64>().ok())
    }
    #[cfg(not(target_os = "macos"))]
    {
        None
    }
}

fn running_apps() -> Vec<Value> {
    let mut by_app: std::collections::HashMap<String, (f64, u64)> =
        std::collections::HashMap::new();
    #[cfg(not(target_os = "windows"))]
    {
        if let Some(text) = run_capture("ps", &["-axo", "pid=,%cpu=,rss=,comm="], 8000) {
            for line in text.lines() {
                let mut it = line.split_whitespace();
                let (Some(_pid), Some(cpu_s), Some(rss_s)) = (it.next(), it.next(), it.next())
                else {
                    continue;
                };
                let comm: Vec<&str> = it.collect();
                if comm.is_empty() {
                    continue;
                }
                let comm = comm.join(" ");
                let name = app_name_from_comm(&comm);
                if name.is_empty() || ["kernel_task", "launchd", "ps"].contains(&name.as_str()) {
                    continue;
                }
                let cpu: f64 = cpu_s.parse().unwrap_or(0.0);
                let rss: u64 = rss_s.parse().unwrap_or(0);
                let entry = by_app.entry(name).or_insert((0.0, 0));
                entry.0 += cpu;
                entry.1 += rss;
            }
        }
    }
    #[cfg(target_os = "windows")]
    {
        if let Some(text) = run_capture(
            "powershell",
            &[
                "-NoProfile",
                "-Command",
                "Get-Process | Group-Object ProcessName | ForEach-Object { $cpu=($_.Group | Measure-Object CPU -Sum).Sum; $ws=($_.Group | Measure-Object WorkingSet64 -Sum).Sum; \"$($_.Name)|$cpu|$ws\" }",
            ],
            9000,
        ) {
            for line in text.lines() {
                let f: Vec<&str> = line.split('|').collect();
                if f.len() == 3 {
                    let cpu: f64 = f[1].trim().parse().unwrap_or(0.0);
                    let ws: u64 = f[2].trim().parse().unwrap_or(0);
                    by_app.insert(f[0].trim().to_string(), (cpu, ws / 1024));
                }
            }
        }
    }
    let mut apps: Vec<(String, f64, u64)> =
        by_app.into_iter().map(|(n, (c, r))| (n, c, r)).collect();
    apps.sort_by(|a, b| {
        b.1.partial_cmp(&a.1)
            .unwrap_or(std::cmp::Ordering::Equal)
            .then(b.2.cmp(&a.2))
    });
    apps.truncate(15);
    apps.into_iter()
        .map(|(name, cpu, rss_kb)| {
            json!({
                "name": name,
                "cpu": format!("{}%", cpu.round() as i64),
                "ram": if rss_kb >= 1024 * 1024 {
                    format!("{:.1} GB", rss_kb as f64 / (1024.0 * 1024.0))
                } else {
                    format!("{} MB", (rss_kb / 1024).max(1))
                },
            })
        })
        .collect()
}

fn app_name_from_comm(comm: &str) -> String {
    if let Some(start) = comm.rfind('/') {
        let _ = start;
    }
    // /Applications/Foo.app/Contents/MacOS/Foo -> Foo
    if let Some(idx) = comm.find(".app/") {
        let before = &comm[..idx];
        if let Some(slash) = before.rfind('/') {
            return before[slash + 1..].to_string();
        }
        return before.to_string();
    }
    comm.rsplit('/').next().unwrap_or(comm).trim().to_string()
}

/// Task Manager payload: real CPU/GPU/RAM/disk %, `-1` when a value
/// cannot be measured on this machine (UI shows a dash).
pub fn task_manager(now_ms: u64) -> Value {
    let (used, total, _free) = disk_info_cached();
    let (battery, charging) = battery_info_cached();
    let disk = if total > 0 {
        Some(used as f64 / total as f64 * 100.0)
    } else {
        None
    };
    json!({
        "cpu": pct_or_minus1(cpu_percent()),
        "gpu": pct_or_minus1(gpu_percent()),
        "ram": pct_or_minus1(ram_percent()),
        "disk": pct_or_minus1(disk),
        // v1.0.9 (rn): peer device card ke battery/storage
        // ke liye asal value; na mile to null/0 = dash.
        "battery": battery,
        "charging": charging,
        // rn (28 Dec 2026): phone card storage string
        // padhta hai; sirf used/total bhejne se storage
        // gayab rehta tha. Dono roop bhejo.
        "storage": if total > 0 {
            format!("{} of {}", format_bytes(used),
                    format_bytes(total))
        } else { String::new() },
        "storage_used": used,
        "storage_total": total,
        "processes": running_apps(),
        "at": now_ms,
    })
}

/// Desktop Widget stats: wahi asal CPU/GPU/RAM/Disk % jo
/// Task Manager deta hai, lekin running-apps list ke bina
/// (halka). `-1` = is machine par value nahi mili, UI dash
/// dikhayega — fake number kabhi nahi.
pub fn local_stats(now_ms: u64) -> Value {
    let (used, total, _free) = disk_info_cached();
    let (battery, charging) = battery_info_cached();
    let disk = if total > 0 {
        Some(used as f64 / total as f64 * 100.0)
    } else {
        None
    };
    json!({
        "cpu": pct_or_minus1(cpu_percent()),
        "gpu": pct_or_minus1(gpu_percent()),
        "ram": pct_or_minus1(ram_percent()),
        "disk": pct_or_minus1(disk),
        "battery": battery,
        "charging": charging,
        "storage": if total > 0 {
            format!("{} of {}", format_bytes(used),
                    format_bytes(total))
        } else { String::new() },
        "storage_used": used,
        "storage_total": total,
        "at": now_ms,
    })
}

pub fn mac_model_and_os() -> (String, String) {
    #[cfg(target_os = "macos")]
    {
        let mut model = run_capture("/usr/sbin/sysctl", &["-n", "hw.model"], 4000)
            .map(|s| s.trim().to_string())
            .unwrap_or_default();
        if let Some(text) = run_capture(
            "/usr/sbin/system_profiler",
            &["SPHardwareDataType"],
            8000,
        ) {
            for line in text.lines() {
                if let Some(v) = line.trim().strip_prefix("Model Name:") {
                    let name = v.trim().to_string();
                    model = if model.is_empty() {
                        name
                    } else {
                        format!("{name} ({model})")
                    };
                    break;
                }
            }
        }
        let mut os = String::new();
        if let Some(v) = run_capture("/usr/bin/sw_vers", &["-productVersion"], 4000) {
            os = format!("macOS {}", v.trim());
            if let Some(b) = run_capture("/usr/bin/sw_vers", &["-buildVersion"], 4000) {
                let b = b.trim();
                if !b.is_empty() {
                    os = format!("{os} ({b})");
                }
            }
        }
        (model, os)
    }
    #[cfg(not(target_os = "macos"))]
    {
        (
            String::new(),
            format!("{} {}", std::env::consts::OS, std::env::consts::ARCH),
        )
    }
}

// ---------------------------------------------------------- clipboard

pub fn clip_get() -> Option<String> {
    #[cfg(target_os = "macos")]
    {
        return run_capture("pbpaste", &[], 3000);
    }
    #[cfg(target_os = "windows")]
    {
        return run_capture(
            "powershell",
            &[
                "-NoProfile",
                "-Command",
                "[Console]::OutputEncoding=[Text.Encoding]::UTF8; Get-Clipboard -Raw",
            ],
            5000,
        )
        .map(|s| s.trim_end_matches("\r\n").to_string());
    }
    #[cfg(target_os = "linux")]
    {
        for (file, args) in [
            ("wl-paste", vec!["--no-newline"]),
            ("xclip", vec!["-selection", "clipboard", "-o"]),
            ("xsel", vec!["--clipboard", "--output"]),
        ] {
            if let Some(s) = run_capture(file, &args, 3000) {
                return Some(s);
            }
        }
        None
    }
}

pub fn clip_set(text: &str) -> bool {
    #[cfg(target_os = "macos")]
    {
        return run_capture_input("pbcopy", &[], Some(text), 3000)
            .map(|(_, ok)| ok)
            .unwrap_or(false);
    }
    #[cfg(target_os = "windows")]
    {
        return run_capture_input(
            "powershell",
            &[
                "-NoProfile",
                "-Command",
                "[Console]::InputEncoding=[Text.Encoding]::UTF8; Set-Clipboard -Value ([Console]::In.ReadToEnd())",
            ],
            Some(text),
            5000,
        )
        .map(|(_, ok)| ok)
        .unwrap_or(false);
    }
    #[cfg(target_os = "linux")]
    {
        for (file, args) in [
            ("wl-copy", vec![]),
            ("xclip", vec!["-selection", "clipboard"]),
            ("xsel", vec!["--clipboard", "--input"]),
        ] {
            if let Some((_, ok)) = run_capture_input(file, &args, Some(text), 3000) {
                if ok {
                    return true;
                }
            }
        }
        false
    }
}

/// Reveal a file in Finder/Explorer. Caller has already proven the
/// path is inside Downloads.
pub fn reveal_file(path: &Path) -> Result<(), String> {
    #[cfg(target_os = "macos")]
    {
        spawn_detached("open", &["-R", &path.to_string_lossy()])
    }
    #[cfg(target_os = "windows")]
    {
        spawn_detached(
            "explorer.exe",
            &[&format!("/select,\"{}\"",
                       path.to_string_lossy())],
        )
    }
    #[cfg(target_os = "linux")]
    {
        let dir = path.parent().unwrap_or(path);
        spawn_detached("xdg-open", &[&dir.to_string_lossy()])
    }
}

pub fn dir_size(path: &Path) -> u64 {
    let mut total = 0u64;
    let Ok(meta) = std::fs::symlink_metadata(path) else {
        return 0;
    };
    if meta.file_type().is_symlink() {
        return meta.len();
    }
    if !meta.is_dir() {
        return meta.len();
    }
    if let Ok(entries) = std::fs::read_dir(path) {
        for entry in entries.flatten() {
            total += dir_size(&entry.path());
        }
    }
    total
}

/// rn (27 Dec 2026, 1.0.9): Mac menu bar me live stats —
/// CPU/GPU/RAM/Disk % + internet download/upload speed.
/// Compact format (notch/jagah kam): "C12% G- R70% D53%
/// v1.2M ^340K" jahan v=download, ^ = upload, M=MB/s,
/// K=KB/s. Speed asal interface bytes ke delta se; value
/// na mile to dash, fake number kabhi nahi.
#[cfg(target_os = "macos")]
pub fn menu_bar_title() -> String {
    fn pct(v: Option<f64>) -> String {
        match v {
            Some(x) if x.is_finite() => {
                format!("{}%", x.round().clamp(0.0, 100.0) as i64)
            }
            _ => "-".to_string(),
        }
    }
    fn speed(bps: Option<f64>) -> String {
        match bps {
            Some(v) if v >= 1_000_000.0 => {
                format!("{:.1}M", v / 1_000_000.0)
            }
            Some(v) if v >= 1_000.0 => {
                format!("{}K", (v / 1_000.0).round() as i64)
            }
            Some(_) => "0K".to_string(),
            None => "-".to_string(),
        }
    }
    // Interface bytes (en* = Wi-Fi/Ethernet), netstat se.
    fn net_bytes() -> Option<(u64, u64)> {
        let text = run_capture("netstat", &["-ibn"], 4000)?;
        let mut seen: Vec<String> = Vec::new();
        let (mut rx, mut tx) = (0u64, 0u64);
        for line in text.lines().skip(1) {
            let f: Vec<&str> = line.split_whitespace().collect();
            if f.len() < 10 || !f[0].starts_with("en") {
                continue;
            }
            if seen.iter().any(|n| n == f[0]) {
                continue;
            }
            // <Link#..> wali row me Ibytes/Obytes hote hain.
            if let (Ok(i), Ok(o)) =
                (f[6].parse::<u64>(), f[9].parse::<u64>())
            {
                seen.push(f[0].to_string());
                rx += i;
                tx += o;
            }
        }
        if seen.is_empty() { None } else { Some((rx, tx)) }
    }
    static PREV: std::sync::Mutex<Option<(u64, u64, std::time::Instant)>> =
        std::sync::Mutex::new(None);
    let (down, up) = match net_bytes() {
        Some((rx, tx)) => {
            let now = std::time::Instant::now();
            let mut prev = PREV.lock().unwrap();
            let out = match *prev {
                Some((prx, ptx, at)) => {
                    let secs = now.duration_since(at).as_secs_f64();
                    if secs > 0.2 {
                        (
                            Some(rx.saturating_sub(prx) as f64 / secs),
                            Some(tx.saturating_sub(ptx) as f64 / secs),
                        )
                    } else {
                        (None, None)
                    }
                }
                None => (None, None),
            };
            *prev = Some((rx, tx, now));
            out
        }
        None => (None, None),
    };
    let (used, total, _free) = disk_info();
    let disk = if total > 0 {
        Some(used as f64 / total as f64 * 100.0)
    } else {
        None
    };
    // rn (27 Dec 2026): full label CPU/GPU/RAM/SSD +
    // network up red dot, down blue dot (reference photo
    // jaisa). Tauri tray title ek hi line ka plain text
    // hai — label-ke-neeche-% wali do-line design is
    // raste se nahi banti, isliye full label + % ek line
    // me, rang wale dot emoji se.
    format!(
        "CPU {}  GPU {}  RAM {}  SSD {}  \u{1F534}\u{2191}{}  \u{1F535}\u{2193}{}",
        pct(cpu_percent()),
        pct(gpu_percent()),
        pct(ram_percent()),
        pct(disk),
        speed(up),
        speed(down)
    )
}
