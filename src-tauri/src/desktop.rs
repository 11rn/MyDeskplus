//! Desktop Mode (Edakes-like): adb + `scrcpy --new-display`.
//! Port of mydesk-rebuild/desktop_mode.js — same honest errors:
//! missing bundled tools, no phone, unauthorized, Android < 15, or
//! scrcpy closing right away all report the real reason.

use serde_json::{json, Value};
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::sync::Mutex;
use std::time::Duration;

pub struct DesktopMode {
    child: Mutex<Option<Child>>,
    serial: Mutex<String>,
    error: Mutex<String>,
}

impl Default for DesktopMode {
    fn default() -> Self {
        Self::new()
    }
}

fn exe_name(name: &str) -> String {
    if cfg!(target_os = "windows") {
        format!("{name}.exe")
    } else {
        name.to_string()
    }
}

/// Bundled tools first (shipped with the app), then env, then PATH
/// and the usual install locations.
fn tool_candidates(name: &str) -> Vec<PathBuf> {
    let file = exe_name(name);
    let mut out: Vec<PathBuf> = Vec::new();
    let mut roots: Vec<PathBuf> = Vec::new();
    if let Ok(d) = std::env::var("MYDESK_TOOLS_DIR") {
        if !d.is_empty() {
            roots.push(PathBuf::from(d));
        }
    }
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            roots.push(dir.to_path_buf());
            roots.push(dir.join(".."));
            roots.push(dir.join("../Resources"));
            roots.push(dir.join("../.."));
        }
    }
    roots.push(crate::sysinfo::app_data_dir());
    if let Ok(cwd) = std::env::current_dir() {
        roots.push(cwd);
    }
    for root in &roots {
        let tools = root.join("tools");
        if let Ok(entries) = std::fs::read_dir(&tools) {
            for entry in entries.flatten() {
                if entry.file_name().to_string_lossy().starts_with("scrcpy") {
                    out.push(entry.path().join(&file));
                }
            }
        }
        out.push(tools.join(&file));
        out.push(root.join(&file));
    }
    let env_var = if name == "adb" {
        "MYDESK_ADB"
    } else {
        "MYDESK_SCRCPY"
    };
    if let Ok(p) = std::env::var(env_var) {
        if !p.is_empty() {
            out.push(PathBuf::from(p));
        }
    }
    if let Ok(path) = std::env::var("PATH") {
        for dir in std::env::split_paths(&path) {
            out.push(dir.join(&file));
        }
    }
    #[cfg(target_os = "macos")]
    {
        out.push(PathBuf::from(format!("/opt/homebrew/bin/{file}")));
        out.push(PathBuf::from(format!("/usr/local/bin/{file}")));
        out.push(
            crate::sysinfo::home_dir()
                .join("Library/Android/sdk/platform-tools")
                .join(&file),
        );
    }
    #[cfg(target_os = "windows")]
    {
        if let Ok(local) = std::env::var("LOCALAPPDATA") {
            out.push(
                PathBuf::from(local)
                    .join("Android/Sdk/platform-tools")
                    .join(&file),
            );
        }
        out.push(PathBuf::from(format!("C:\\scrcpy\\{file}")));
    }
    out
}

pub fn find_tool(name: &str) -> Option<PathBuf> {
    tool_candidates(name)
        .into_iter()
        .find(|p| p.is_file())
}

fn valid_address(value: &str) -> Option<String> {
    let (ip, port) = value.trim().rsplit_once(':')?;
    let port: u32 = port.parse().ok()?;
    if !(1..=65535).contains(&port) {
        return None;
    }
    let octets: Vec<&str> = ip.split('.').collect();
    if octets.len() != 4
        || octets
            .iter()
            .any(|o| o.parse::<u32>().map(|v| v > 255).unwrap_or(true))
    {
        return None;
    }
    Some(format!("{ip}:{port}"))
}

fn run(file: &PathBuf, args: &[&str], timeout_ms: u64) -> (bool, String) {
    match crate::sysinfo::run_capture_input(&file.to_string_lossy(), args, None, timeout_ms) {
        Some((out, ok)) => (ok, out.trim().to_string()),
        None => (false, String::new()),
    }
}

fn parse_devices(text: &str) -> Vec<(String, String)> {
    text.lines()
        .skip(1)
        .filter_map(|line| {
            let mut parts = line.split_whitespace();
            let serial = parts.next()?.to_string();
            let state = parts.next().unwrap_or("").to_string();
            Some((serial, state))
        })
        .collect()
}

impl DesktopMode {
    pub fn new() -> Self {
        Self {
            child: Mutex::new(None),
            serial: Mutex::new(String::new()),
            error: Mutex::new(String::new()),
        }
    }

    fn running(&self) -> bool {
        let mut guard = self.child.lock().unwrap();
        if let Some(child) = guard.as_mut() {
            match child.try_wait() {
                Ok(Some(_)) => {
                    *guard = None;
                    *self.serial.lock().unwrap() = String::new();
                    false
                }
                Ok(None) => true,
                Err(_) => false,
            }
        } else {
            false
        }
    }

    pub fn status(&self) -> Value {
        let adb = find_tool("adb");
        let scrcpy = find_tool("scrcpy");
        let mut devices: Vec<Value> = Vec::new();
        if let Some(adb_path) = &adb {
            let (ok, out) = run(adb_path, &["devices"], 8000);
            if ok {
                devices = parse_devices(&out)
                    .into_iter()
                    .map(|(serial, state)| json!({"serial": serial, "state": state}))
                    .collect();
            }
        }
        let bundled = adb
            .as_ref()
            .map(|p| p.to_string_lossy().contains("tools"))
            .unwrap_or(false);
        json!({
            "ok": true,
            "platform": std::env::consts::OS,
            "adbFound": adb.is_some(),
            "scrcpyFound": scrcpy.is_some(),
            "adbPath": adb.as_ref().map(|p| p.display().to_string()).unwrap_or_default(),
            "scrcpyPath": scrcpy.as_ref().map(|p| p.display().to_string()).unwrap_or_default(),
            "bundled": bundled,
            "running": self.running(),
            "serial": self.serial.lock().unwrap().clone(),
            "error": self.error.lock().unwrap().clone(),
            "devices": devices,
        })
    }

    pub fn start(&self, body: &Value) -> Value {
        if self.running() {
            return json!({
                "ok": true, "running": true,
                "serial": self.serial.lock().unwrap().clone(),
                "message": "Desktop Mode is already open.",
            });
        }
        let adb = find_tool("adb");
        let scrcpy = find_tool("scrcpy");
        if adb.is_none() || scrcpy.is_none() {
            let missing = [
                if adb.is_none() { Some("adb") } else { None },
                if scrcpy.is_none() { Some("scrcpy") } else { None },
            ]
            .into_iter()
            .flatten()
            .collect::<Vec<_>>()
            .join(" and ");
            let error = format!(
                "{missing} not found on this computer. Desktop Mode needs \
                 the bundled tools — reinstall MyDesk Plus, or install \
                 scrcpy and try again."
            );
            *self.error.lock().unwrap() = error.clone();
            return json!({"ok": false, "error": error});
        }
        let adb = adb.unwrap();
        let scrcpy = scrcpy.unwrap();
        let mode = body.get("mode").and_then(|m| m.as_str()).unwrap_or("usb");
        let serial: String;
        if mode == "wifi" {
            let pair_address = body
                .get("pairAddress")
                .and_then(|v| v.as_str())
                .and_then(valid_address);
            let pair_code = body
                .get("pairCode")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .trim()
                .to_string();
            if let (Some(addr), true) = (pair_address, !pair_code.is_empty()) {
                if pair_code.len() != 6 || !pair_code.chars().all(|c| c.is_ascii_digit()) {
                    return json!({"ok": false, "error":
                        "The pairing code must be the 6 digits shown on the phone."});
                }
                let (ok, out) = run(&adb, &["pair", &addr, &pair_code], 30_000);
                if !ok || !out.to_ascii_lowercase().contains("successfully paired") {
                    return json!({"ok": false, "error": format!(
                        "Pairing failed: {}. Check the pairing address and \
                         code on the phone (they change every time).",
                        if out.is_empty() { "no answer".to_string() } else { out })});
                }
            }
            let Some(address) = body
                .get("address")
                .and_then(|v| v.as_str())
                .and_then(valid_address)
            else {
                return json!({"ok": false, "error":
                    "Enter the phone address as IP:port from Wireless \
                     debugging (for example 192.168.1.5:37123)."});
            };
            let (ok, out) = run(&adb, &["connect", &address], 20_000);
            let lower = out.to_ascii_lowercase();
            if !ok || lower.contains("failed") || lower.contains("unable") {
                return json!({"ok": false, "error": format!(
                    "Could not connect to {address}: {}. Keep Wireless \
                     debugging on and both devices on the same Wi-Fi.",
                    if out.is_empty() { "no answer from the phone".to_string() } else { out })});
            }
            serial = address;
        } else {
            let (_, out) = run(&adb, &["devices"], 8000);
            let devices = parse_devices(&out);
            match devices.iter().find(|(_, state)| state == "device") {
                Some((s, _)) => serial = s.clone(),
                None => {
                    let unauthorized =
                        devices.iter().any(|(_, state)| state == "unauthorized");
                    return json!({"ok": false, "error": if unauthorized {
                        "The phone is asking to allow USB debugging — tap \
                         Allow on the phone, then try again."
                    } else {
                        "No phone found on USB. Connect the phone with a \
                         cable and turn on USB debugging in Developer options."
                    }});
                }
            }
        }
        // Desktop Mode needs Android 15+ desktop windowing.
        let (_, version) = run(
            &adb,
            &["-s", &serial, "shell", "getprop", "ro.build.version.release"],
            10_000,
        );
        if let Ok(major) = version.trim().parse::<u32>() {
            if major < 15 {
                return json!({"ok": false, "error": format!(
                    "This phone is on Android {}. Desktop Mode needs \
                     Android 15 or newer.",
                    version.trim())});
            }
        }
        self.launch(&adb, &scrcpy, &serial)
    }

    fn launch(&self, adb: &PathBuf, scrcpy: &PathBuf, serial: &str) -> Value {
        let mut cmd = Command::new(scrcpy);
        cmd.args([
            "--serial",
            serial,
            "--new-display=1920x1080",
            "--window-title=MyDesk Plus — Desktop Mode",
            "--stay-awake",
        ])
        .env("ADB", adb)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
        if let Some(dir) = scrcpy.parent() {
            cmd.current_dir(dir);
            cmd.env("SCRCPY_SERVER_PATH", dir.join("scrcpy-server"));
        }
        #[cfg(target_os = "windows")]
        {
            use std::os::windows::process::CommandExt;
            cmd.creation_flags(0x0800_0000);
        }
        match cmd.spawn() {
            Ok(mut child) => {
                // Alive after 2.5 s = the window opened. Exiting
                // sooner is reported with scrcpy's own last lines.
                std::thread::sleep(Duration::from_millis(2500));
                match child.try_wait() {
                    Ok(Some(status)) => {
                        let mut tail = String::new();
                        if let Some(mut stderr) = child.stderr.take() {
                            use std::io::Read;
                            let _ = stderr.read_to_string(&mut tail);
                        }
                        let detail: String = tail
                            .lines()
                            .map(|l| l.trim())
                            .filter(|l| !l.is_empty())
                            .rev()
                            .take(2)
                            .collect::<Vec<_>>()
                            .join(" ");
                        let error = format!(
                            "Desktop Mode closed right away (code {}). {} \
                             Check Android 15+, Developer options > Force \
                             desktop mode / desktop experience features \
                             on, then try again.",
                            status.code().map(|c| c.to_string()).unwrap_or_else(|| "?".into()),
                            if detail.is_empty() {
                                String::new()
                            } else {
                                format!("{detail}.")
                            }
                        );
                        *self.error.lock().unwrap() = error.clone();
                        json!({"ok": false, "error": error})
                    }
                    _ => {
                        *self.child.lock().unwrap() = Some(child);
                        *self.serial.lock().unwrap() = serial.to_string();
                        *self.error.lock().unwrap() = String::new();
                        json!({
                            "ok": true, "running": true, "serial": serial,
                            "message": "Desktop Mode is open — phone apps \
                                        run in resizable windows there.",
                        })
                    }
                }
            }
            Err(e) => {
                let error = format!("Desktop Mode could not start: {e}");
                *self.error.lock().unwrap() = error.clone();
                json!({"ok": false, "error": error})
            }
        }
    }

    pub fn stop(&self) -> Value {
        if let Some(mut child) = self.child.lock().unwrap().take() {
            let _ = child.kill();
            let _ = child.wait();
        }
        *self.serial.lock().unwrap() = String::new();
        json!({"ok": true, "running": false, "message": "Desktop Mode is off."})
    }
}
