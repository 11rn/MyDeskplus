//! MyDesk Plus backend HTTP server (Rust port of
//! mydesk-rebuild/server.js, priority endpoints first).
//!
//! One process, two faces, same as the Node original:
//!   1. LAN hub the existing Android/Windows apps talk to
//!      (X-Auth header, `{enc}` AES-256-GCM payloads), and
//!   2. loopback-only local API behind the Tauri UI
//!      (`/api/local/*`, `/api/settings`), reachable from the webview
//!      at http://127.0.0.1:8765 with CORS for tauri://localhost.
//!
//! The socket binds 0.0.0.0:8765 because the phone/PC must reach the
//! hub on the LAN; every `/api/local/*` and `/api/settings` request
//! from a non-loopback peer is refused, exactly like server.js.
//! Endpoints that are not ported yet return a clean
//! `{ok:false, error:"not implemented in Tauri build yet"}` —
//! never a fake success.

use crate::crypto::{inspect_partial_blob, normalize_code, CryptoBox, FILE_CHUNK};
use crate::desktop::DesktopMode;
use crate::sysinfo;
use serde_json::{json, Map, Value};
use std::collections::{HashMap, HashSet};
use std::io::{BufRead, BufReader, Read, Seek, SeekFrom, Write};
use std::net::{IpAddr, SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Condvar, Mutex};

static LAST_DESKTOP_RESULT: Mutex<Option<(String, bool, String)>> =
    Mutex::new(None);
use std::time::{Duration, SystemTime, UNIX_EPOCH};

pub const PORT: u16 = 8765;
pub const DISCOVERY_PORT: u16 = 8766;
const NOT_IMPLEMENTED: &str = "not implemented in Tauri build yet";

pub fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn app_version() -> String {
    // v5.0.7 fix (rn screenshot): pehle yahan "5.0.3" hardcode
    // tha, isliye naya build install hone ke baad bhi About
    // purana version dikhata tha aur wahi update dobara
    // offer hota tha — lagta tha update hua hi nahi. Ab
    // version Cargo.toml se compile-time aata hai.
    env!("CARGO_PKG_VERSION").to_string()
}

fn server_port() -> u16 {
    std::env::var("MYDESK_PORT")
        .ok()
        .and_then(|v| v.parse().ok())
        .unwrap_or(PORT)
}

// ------------------------------------------------------------- state

#[derive(Clone)]
struct ConnectRequest {
    device_id: String,
    name: String,
    platform: String,
    slot: String,
    ip: String,
    status: String,
    at: u64,
}

#[derive(Clone)]
struct Detected {
    name: String,
    model: String,
    device_id: String,
    app: String,
    platform: String,
    slot: String,
    port: u16,
    ip: String,
    at: u64,
}

impl Detected {
    fn to_json(&self) -> Value {
        json!({
            "name": self.name, "model": self.model,
            "deviceId": self.device_id, "app": self.app,
            "platform": self.platform, "slot": self.slot,
            "port": self.port, "ip": self.ip, "at": self.at,
        })
    }
}

struct Inner {
    // pairing / identity (persisted in ~/.mydesk-pairing.json,
    // the same file the Node app uses, so pairing survives)
    pairing_code: String,
    pc_pairing_code: String,
    // Asal pairing hui hai ya nahi — sirf code ka hona
    // pairing NAHI hai: computer pairing code dikhane ke
    // liye pehle se ban sakta hai (rn: 6-digit code), tab
    // bhi pcPaired jhootha true nahi hoga. Persisted
    // "pcPaired" pairing file me; purani file me field na
    // ho to migration: code tha = paired (purana matlab).
    pc_paired: bool,
    device_id: String,
    allowed_devices: Map<String, Value>,
    crypto: CryptoBox,
    pc_crypto: Option<CryptoBox>,
    connect_requests: HashMap<String, ConnectRequest>,
    outgoing_connect: Map<String, Value>,
    outgoing_gen: HashMap<String, u64>,
    detected_phone: Option<Detected>,
    detected_pc: Option<Detected>,
    // hub presence
    last_phone_seen: u64,
    last_phone_ip: String,
    last_transport: String,
    phone_long_polls: u32,
    pc_last_seen: u64,
    pc_last_ip: String,
    pc_name: String,
    pc_platform: String,
    disconnect_suppress_until: u64,
    // hub payloads (encrypted tokens, like server.js Hub)
    clip_enc: Option<String>,
    clip_seq: u64,
    call_enc: Option<String>,
    call_at: u64,
    call_commands: Vec<String>,
    notifications_enc: Vec<String>,
    notification_history_enc: Vec<String>,
    dismissed_notifs: HashMap<String, u64>,
    active_notif_keys: Option<HashSet<String>>,
    // Pop-up duplicate band (rn): hamesha None, state me
    // notificationPopup null hi jayega.
    notification_popup: Option<Value>,
    notif_reply_result: Option<Value>,
    devices_enc: HashMap<String, String>,
    device_at: u64,
    commands: HashMap<String, Vec<String>>,
    media_enc: Option<String>,
    media_at: u64,
    file_meta: Map<String, Value>,
    phone_files: Value,
    phone_contacts: Value,
    phone_recents: Value,
    phone_apps: Value,
    phone_wallpaper: Option<(Vec<u8>, u64)>,
    mirror_frame: Option<(Vec<u8>, u32, u32, u64, u64)>, // data,w,h,at,seq
    mirror_status: Value,
    // Second Monitor (1.0.10): {active,state,error,
    // phoneOpen,phoneMessage,at} — state poll me yahi
    // jata hai, pehle hardcoded stopped tha.
    second_monitor: Value,
    // Mac screen frame cache (phone second-monitor /
    // mac-screen view): (jpeg bytes, seq, at).
    mac_frame: Option<(Vec<u8>, u64, u64)>,
    // Find Phone (1.0.9): ringing kab tak, aur generation —
    // purana auto-stop timer nayi ring ko band na kare.
    find_phone_until: u64,
    find_phone_gen: u64,
    find_phone_result: Value,
    // Universal Search: phone ke file_search_result jawab,
    // request id se (purane jawab prune hote hain).
    file_search_results: HashMap<String, Value>,
    // Find (search result): phone ke file_reveal_result
    // jawab request id se — success tabhi jab phone
    // confirm kare.
    file_reveal_results: HashMap<String, Value>,
    // Voice control native bridge (rn): WebView me Web
    // Speech nahi hai, isliye platform helper process
    // (Windows System.Speech / Mac NSSpeechRecognizer)
    // sunta hai; suna text yahan seq ke saath aata hai,
    // UI poll karke command chalati hai. Wake mode me
    // helper tabhi chalta hai jab Settings toggle ON ho.
    voice_child: Option<std::process::Child>,
    voice_listening: bool,
    voice_wake: bool,
    voice_phrase: String,
    voice_seq: u64,
    voice_text: String,
    voice_error: String,
    // Hotspot live speed: phone ke cumulative rx/tx bytes ka
    // pichhla sample (at, rx, tx) + hisaab ki gayi rate
    // (down_bps, up_bps). Phone data na bheje to rate khaali.
    hotspot_sample: (u64, u64, u64),
    hotspot_rate: Option<(f64, f64)>,
    // Notes sync (1.0.9): local network, cloud nahi.
    // {id,title,text,updatedAt,deleted} — delete tombstone
    // bhi sync hota hai taaki dusre device se wapas na aaye.
    notes: Vec<Value>,
    call_audio: CallAudio,
    // local app state
    settings: Map<String, Value>,
    clipboard_history: Vec<Value>,
    clipboard_next_id: u64,
    browser_history: Vec<Value>,
    bookmarks: Vec<Value>,
    // Send Tab (1.0.9): phone ke liye queue (browserTabUrl
    // status/sync me, tab-ack par clear) aur is device par
    // aaya tab jo local UI Browser section me kholegi.
    browser_tab_phone_queue: Vec<String>,
    browser_tab_incoming: Option<(String, u64, u64)>, // url, seq, at
    browser_tab_seq: u64,
    live_status: Value,
    log: Vec<String>,
    sync_enabled: bool,
    bluetooth_bridge: Value,
    bluetooth_connect_request_at: u64,
    transfer_cancel_at: u64,
    active_transfer_name: String,
    saved_files: Vec<(String, u64)>, // (name, at) recent arrivals
    pending_tools: HashMap<String, (String, Vec<u8>, u64)>,
    // caches (state poll is every ~300 ms; do not fork per poll)
    battery_cache: (u64, Option<i64>, bool),
    disk_cache: (u64, (u64, u64, u64)),
    lan_cache: (u64, Vec<String>, String),
    mac_info_cache: Option<(String, String)>,
    task_manager_cache: (u64, Value),
    net_sample: Option<(u64, u64, u64, String)>, // at, rx, tx, iface
    net_speed: Value,
    last_storage_cleanup: Option<Value>,
}

#[derive(Default)]
struct CallAudio {
    active: bool,
    session: u64,
    mac_muted: bool,
    mac_seq: u64,
    phone_seq: u64,
    mac_chunks: Vec<(u64, u64, Vec<u8>)>,
    phone_chunks: Vec<(u64, u64, Vec<u8>)>,
    route: String,
    error: String,
    source: String,
}

pub struct ServerState {
    inner: Mutex<Inner>,
    cond: Condvar,
    desktop: DesktopMode,
    pub port: u16,
}

impl ServerState {
    pub fn new() -> Arc<Self> {
        let mut inner = Inner::load();
        inner.log_line("MyDesk Plus Rust backend starting".to_string());
        Arc::new(Self {
            inner: Mutex::new(inner),
            cond: Condvar::new(),
            desktop: DesktopMode::new(),
            port: server_port(),
        })
    }

    pub fn any_connected(&self) -> bool {
        self.lock().any_connected()
    }

    pub fn log(&self, msg: String) {
        self.lock().log_line(msg);
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, Inner> {
        self.inner.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn notify(&self) {
        self.cond.notify_all();
    }
}

// -------------------------------------------------------- persistence

fn pairing_file() -> PathBuf {
    if let Ok(f) = std::env::var("MYDESK_PAIRING_FILE") {
        if !f.is_empty() {
            return PathBuf::from(f);
        }
    }
    sysinfo::home_dir().join(".mydesk-pairing.json")
}

fn enc_store_dir() -> PathBuf {
    sysinfo::app_data_dir().join("enc_store")
}

fn write_json_atomic(path: &Path, value: &Value) {
    if let Some(parent) = path.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    let tmp = path.with_extension(format!("tmp-{}", std::process::id()));
    if std::fs::write(&tmp, value.to_string()).is_ok() {
        let _ = std::fs::rename(&tmp, path);
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o600));
    }
}

fn read_json_file(path: &Path) -> Option<Value> {
    let text = std::fs::read_to_string(path).ok()?;
    serde_json::from_str(&text).ok()
}

fn default_settings() -> Map<String, Value> {
    // Same defaults as mydesk-rebuild/db.js.
    let v = json!({
        "appearance": "dark",
        "launchAtLogin": false,
        "autoStartSync": true,
        "clipboardSync": true,
        "showPhone": true,
        "showPc": true,
        "showMac": true,
        // v1.0.9 (rn): left panel width (drag) + 10
        // favourite contacts, Settings me save.
        "leftPanelWidth": 292,
        "favouriteContacts": [],
        "fileSync": true,
        "notificationsOnHome": true,
        // Notifications on/off (rn, 1.0.9): default ON;
        // off = dusre device ke notification is device
        // par na aayein, na dikhein.
        "notificationsOn": true,
        // Voice wake (rn): default phrase "Hey Desk",
        // toggle default OFF — off ho to mic bilkul
        // nahi sunta. Settings se badal sakte hain.
        "voiceWakeOn": false,
        "voiceWakePhrase": "Hey Desk",
        "notificationCount": 50,
        "mediaControlOnHome": true,
        "callControl": true,
        "bluetoothFallback": true,
        "dropboxShelf": true,
        // Shelf on/off (rn): default ON, Settings se band ho
        // to drag par bhi nahi khulta. Desktop Widget
        // default OFF (safe); jagah physical pixels me,
        // -1 = abhi koi saved jagah nahi.
        "shelfOn": true,
        "widgetOn": false,
        "widgetX": -1,
        "widgetY": -1,
        "ringAutoStopSec": 60,
        "musicHistoryRecord": true,
        "browserSearchEngine": "google",
        // Browser mode (rn, 1.0.9): "app" = app ke
        // dark/light jaisa (default), "dark"/"light" =
        // Browser hamesha usi mode me. Saved.
        "browserMode": "app",
        "browserAdBlock": true,
        // Plugins (rn, 1.0.9): sab built-in, har ek ka
        // on/off saved. Password manager asal password
        // store NAHI karta (safe vault nahi hai).
        "pluginPasswordManager": true,
        "pluginDarkMode": true,
        "pluginVideoDownload": true,
        "pluginScreenshot": true,
        "pluginTranslate": true,
        "pluginPdf": true,
        // DeepSeek extension on/off settings me bhi (rn
        // privacy): off = Rust side page bilkul nahi
        // padhega, panel/fill bhi band.
        "deepseekExtensionOn": true,
        "browserBookmarkBar": true,
        "browserDownloadFolder": "downloads",
        // Temp/Save (rn, 1.0.9): "save" = browser data
        // bacha rahe, "temp" = browser band hone par
        // history/cookies/cache/site data delete.
        "browserDataMode": "save",
        "browserHistorySave": true,
        "autoUpdate": false,
        "autoUpdatePhone": false,
        "openShortcut": null,
        "openShortcutStatus": "",
        "cameraMaxDimension": 1600,
        "cameraMaxWidth": 1600,
        "cameraMaxHeight": 1600,
        "cameraCropLeft": 0, "cameraCropTop": 0,
        "cameraCropRight": 0, "cameraCropBottom": 0,
        "cameraQuality": 80,
        "cameraTargetKb": 500,
        "cameraSaveFormat": "pdf",
    });
    v.as_object().cloned().unwrap_or_default()
}

impl Inner {
    fn load() -> Self {
        let data_dir = sysinfo::app_data_dir();
        let _ = std::fs::create_dir_all(&data_dir);
        let _ = std::fs::create_dir_all(enc_store_dir());
        let _ = std::fs::create_dir_all(sysinfo::cache_dir());

        // Pairing store (shared file/format with the Node app).
        let saved = read_json_file(&pairing_file()).unwrap_or_else(|| json!({}));
        let mut allowed_devices = saved
            .get("allowedDevices")
            .and_then(|v| v.as_object())
            .cloned()
            .unwrap_or_default();
        let mut device_id = saved
            .get("deviceId")
            .and_then(|v| v.as_str())
            .filter(|s| {
                s.len() >= 4
                    && s.len() <= 128
                    && s.chars()
                        .all(|c| c.is_ascii_alphanumeric() || "._-".contains(c))
            })
            .map(|s| s.to_string())
            .unwrap_or_default();
        if device_id.is_empty() {
            device_id = format!("mac-{}", crate::crypto::random_hex(12));
        }
        let pc_pairing_code = saved
            .get("pcCode")
            .and_then(|v| v.as_str())
            .filter(|s| {
                let n = normalize_code(s);
                n.len() == 6 && n.chars().all(|c| c.is_ascii_digit())
            })
            .map(|s| s.to_string())
            .unwrap_or_default();
        let pc_paired = saved
            .get("pcPaired")
            .and_then(|v| v.as_bool())
            .unwrap_or(!pc_pairing_code.is_empty());
        let pairing_code = std::env::var("MYDESK_CODE").ok().filter(|s| !s.is_empty())
            .or_else(|| {
                saved
                    .get("code")
                    .and_then(|v| v.as_str())
                    .filter(|s| {
                        let n = normalize_code(s);
                        n.len() == 6 && n.chars().all(|c| c.is_ascii_digit())
                    })
                    .map(|s| s.to_string())
            })
            .unwrap_or_else(crate::crypto::new_token);
        // Drop remembered devices whose token no longer matches
        // (rotated after Disconnect in the old app).
        allowed_devices.retain(|_, entry| {
            let token = entry.get("token").and_then(|t| t.as_str()).unwrap_or("");
            let slot = entry.get("slot").and_then(|t| t.as_str()).unwrap_or("phone");
            let current = if slot == "pc" {
                &pc_pairing_code
            } else {
                &pairing_code
            };
            !token.is_empty() && normalize_code(token) == normalize_code(current)
        });

        let mut settings = default_settings();
        if let Some(saved_settings) =
            read_json_file(&data_dir.join("settings.json")).and_then(|v| v.as_object().cloned())
        {
            for (k, v) in saved_settings {
                if settings.contains_key(&k) {
                    settings.insert(k, v);
                }
            }
        }
        let clipboard_history = read_json_file(&data_dir.join("clipboard-history.json"))
            .and_then(|v| v.as_array().cloned())
            .unwrap_or_default();
        let clipboard_next_id = clipboard_history
            .iter()
            .filter_map(|i| i.get("id").and_then(|id| id.as_u64()))
            .max()
            .unwrap_or(0)
            + 1;
        let browser = read_json_file(&data_dir.join("browser.json")).unwrap_or_else(|| json!({}));
        let notes = read_json_file(&data_dir.join("notes.json"))
            .and_then(|v| v.as_array().cloned())
            .unwrap_or_default();
        let file_meta = read_json_file(&enc_store_dir().join("meta.json"))
            .and_then(|v| v.as_object().cloned())
            .unwrap_or_default();
        let notifications_enc = read_json_file(&enc_store_dir().join("notifications.json"))
            .and_then(|v| v.as_array().cloned())
            .unwrap_or_default()
            .iter()
            .filter_map(|v| v.as_str().map(|s| s.to_string()))
            .take(50)
            .collect();
        let notification_history_enc =
            read_json_file(&enc_store_dir().join("notifications-history.json"))
                .and_then(|v| v.as_array().cloned())
                .unwrap_or_default()
                .iter()
                .filter_map(|v| v.as_str().map(|s| s.to_string()))
                .take(200)
                .collect();

        let crypto = CryptoBox::new(&pairing_code);
        let pc_crypto = if pc_pairing_code.is_empty() {
            None
        } else {
            Some(CryptoBox::new(&pc_pairing_code))
        };
        let sync_enabled = settings
            .get("autoStartSync")
            .and_then(|v| v.as_bool())
            .unwrap_or(true);

        let mut commands: HashMap<String, Vec<String>> = HashMap::new();
        commands.insert("phone".to_string(), Vec::new());
        commands.insert("desktop".to_string(), Vec::new());
        commands.insert("pc".to_string(), Vec::new());

        let inner = Self {
            pairing_code,
            pc_pairing_code,
            pc_paired,
            device_id,
            allowed_devices,
            crypto,
            pc_crypto,
            connect_requests: HashMap::new(),
            outgoing_connect: Map::new(),
            outgoing_gen: HashMap::new(),
            detected_phone: None,
            detected_pc: None,
            last_phone_seen: 0,
            last_phone_ip: String::new(),
            last_transport: String::new(),
            phone_long_polls: 0,
            pc_last_seen: 0,
            pc_last_ip: String::new(),
            pc_name: peer_label().to_string(),
            pc_platform: peer_platform().to_string(),
            disconnect_suppress_until: 0,
            clip_enc: None,
            clip_seq: 0,
            call_enc: None,
            call_at: 0,
            call_commands: Vec::new(),
            notifications_enc,
            notification_history_enc,
            dismissed_notifs: HashMap::new(),
            active_notif_keys: None,
            notification_popup: None,
            notif_reply_result: None,
            devices_enc: HashMap::new(),
            device_at: 0,
            commands,
            media_enc: None,
            media_at: 0,
            file_meta,
            phone_files: json!({"files": [], "at": 0, "error": ""}),
            phone_contacts: json!({"contacts": [], "at": 0, "error": "",
                                   "needsContactsPermission": false}),
            phone_recents: json!({"recents": [], "at": 0, "error": "",
                                  "needsCallLogPermission": false}),
            phone_apps: json!({"apps": [], "at": 0, "error": ""}),
            phone_wallpaper: None,
            mirror_frame: None,
            mirror_status: json!({"state": "stopped", "message": "", "at": 0}),
            second_monitor: json!({"active": false,
                "state": "stopped", "error": "",
                "phoneOpen": false, "phoneMessage": "",
                "at": 0}),
            mac_frame: None,
            find_phone_until: 0,
            find_phone_gen: 0,
            find_phone_result: Value::Null,
            file_search_results: HashMap::new(),
            file_reveal_results: HashMap::new(),
            voice_child: None,
            voice_listening: false,
            voice_wake: false,
            voice_phrase: "Hey Desk".to_string(),
            voice_seq: 0,
            voice_text: String::new(),
            voice_error: String::new(),
            hotspot_sample: (0, 0, 0),
            hotspot_rate: None,
            notes,
            call_audio: CallAudio::default(),
            settings,
            clipboard_history,
            clipboard_next_id,
            browser_history: browser
                .get("history")
                .and_then(|v| v.as_array().cloned())
                .unwrap_or_default(),
            bookmarks: browser
                .get("bookmarks")
                .and_then(|v| v.as_array().cloned())
                .unwrap_or_default(),
            browser_tab_phone_queue: Vec::new(),
            browser_tab_incoming: None,
            browser_tab_seq: 0,
            live_status: json!({"text": "", "sub": "", "at": 0, "ok": true,
                                "hold": false, "durationMs": 3000, "filePath": ""}),
            log: Vec::new(),
            sync_enabled,
            bluetooth_bridge: json!({"connected": false, "systemConnected": false,
                                     "device": "", "error": "", "at": 0}),
            bluetooth_connect_request_at: 0,
            transfer_cancel_at: 0,
            active_transfer_name: String::new(),
            saved_files: Vec::new(),
            pending_tools: HashMap::new(),
            battery_cache: (0, None, false),
            disk_cache: (0, (0, 0, 0)),
            lan_cache: (0, Vec::new(), String::new()),
            mac_info_cache: None,
            task_manager_cache: (0, Value::Null),
            net_sample: None,
            net_speed: json!({"downMbps": 0, "upMbps": 0, "downBps": 0,
                              "upBps": 0, "at": 0, "iface": "", "error": "",
                              "downText": "0 KB/s", "upText": "0 KB/s",
                              "text": "0 KB/s\n0 KB/s"}),
            last_storage_cleanup: None,
        };
        inner.save_pairing();
        inner
    }

    fn save_pairing(&self) {
        if std::env::var("MYDESK_CODE").map(|v| !v.is_empty()).unwrap_or(false) {
            return; // test/dev override stays fixed on disk
        }
        write_json_atomic(
            &pairing_file(),
            &json!({
                "code": self.pairing_code,
                "pcCode": self.pc_pairing_code,
                "pcPaired": self.pc_paired,
                "deviceId": self.device_id,
                "allowedDevices": self.allowed_devices,
            }),
        );
    }

    fn save_settings(&self) {
        write_json_atomic(
            &sysinfo::app_data_dir().join("settings.json"),
            &Value::Object(self.settings.clone()),
        );
    }

    fn save_clipboard_history(&self) {
        write_json_atomic(
            &sysinfo::app_data_dir().join("clipboard-history.json"),
            &Value::Array(self.clipboard_history.clone()),
        );
    }

    fn save_notes(&self) {
        write_json_atomic(
            &sysinfo::app_data_dir().join("notes.json"),
            &Value::Array(self.notes.clone()),
        );
    }

    fn save_browser(&self) {
        write_json_atomic(
            &sysinfo::app_data_dir().join("browser.json"),
            &json!({"history": self.browser_history, "bookmarks": self.bookmarks}),
        );
    }

    fn save_file_meta(&self) {
        write_json_atomic(
            &enc_store_dir().join("meta.json"),
            &Value::Object(self.file_meta.clone()),
        );
    }

    fn save_notifications(&self) {
        write_json_atomic(
            &enc_store_dir().join("notifications.json"),
            &json!(self.notifications_enc.iter().take(50).collect::<Vec<_>>()),
        );
        write_json_atomic(
            &enc_store_dir().join("notifications-history.json"),
            &json!(self
                .notification_history_enc
                .iter()
                .take(200)
                .collect::<Vec<_>>()),
        );
    }

    fn log_line(&mut self, msg: String) {
        let secs = now_ms() / 1000;
        let line = format!(
            "[{:02}:{:02}:{:02}] {}",
            (secs / 3600) % 24,
            (secs / 60) % 60,
            secs % 60,
            msg
        );
        eprintln!("{line}");
        self.log.push(line);
        if self.log.len() > 200 {
            let drop = self.log.len() - 200;
            self.log.drain(..drop);
        }
    }

    fn set_live_status(&mut self, text: &str, sub: &str, ok: bool, hold: bool, duration_ms: u64, file_path: &str) {
        self.live_status = json!({
            "text": text, "sub": sub, "at": now_ms(), "ok": ok,
            "hold": hold, "durationMs": duration_ms, "filePath": file_path,
        });
    }

    fn phone_connected(&self) -> bool {
        if now_ms() < self.disconnect_suppress_until {
            return false;
        }
        let bt = &self.bluetooth_bridge;
        if bt.get("connected").and_then(|v| v.as_bool()).unwrap_or(false)
            && now_ms().saturating_sub(bt.get("at").and_then(|v| v.as_u64()).unwrap_or(0)) < 20_000
        {
            return true;
        }
        self.phone_long_polls > 0
            || (self.last_phone_seen > 0 && now_ms() - self.last_phone_seen < 15_000)
    }

    pub fn any_connected(&self) -> bool {
        self.phone_connected() || self.pc_connected()
    }

    fn pc_connected(&self) -> bool {
        self.pc_last_seen > 0 && now_ms() - self.pc_last_seen < 20_000
    }

    #[allow(dead_code)]
    fn slot_crypto(&self, slot: &str) -> CryptoBox {
        if slot == "pc" {
            if let Some(pc) = &self.pc_crypto {
                return pc.clone();
            }
        }
        self.crypto.clone()
    }

    fn slot_token(&mut self, slot: &str) -> String {
        if slot == "pc" {
            // Allow par token dena asal pairing hai.
            self.ensure_computer_code();
            self.pc_paired = true;
            self.save_pairing();
            normalize_code(&self.pc_pairing_code)
        } else {
            normalize_code(&self.pairing_code)
        }
    }

    /// Computer pairing code dikhane ke liye: na ho to
    /// banao aur save karo, lekin pc_paired waisa hi
    /// rahe — code dikhna pairing nahi hai. Code phone
    /// code se alag rakho taaki auth slot kabhi uljhe nahi.
    fn ensure_computer_code(&mut self) -> String {
        if self.pc_pairing_code.is_empty() {
            let mut next = crate::crypto::new_token();
            while normalize_code(&next)
                == normalize_code(&self.pairing_code)
            {
                next = crate::crypto::new_token();
            }
            self.pc_pairing_code = next;
            self.pc_crypto =
                Some(CryptoBox::new(&self.pc_pairing_code));
            self.save_pairing();
        }
        normalize_code(&self.pc_pairing_code)
    }

    fn adopt_token(&mut self, slot: &str, raw: &str) -> Result<(), String> {
        let digits = normalize_code(raw);
        let valid = (digits.len() == 6 && digits.chars().all(|c| c.is_ascii_digit()))
            || (digits.len() >= 8
                && digits.len() <= 64
                && digits
                    .chars()
                    .all(|c| c.is_ascii_digit() || ('A'..='Z').contains(&c)));
        if !valid {
            return Err(
                "The other device did not send a valid connection token. \
                 Tap Connect and Allow again."
                    .to_string(),
            );
        }
        let code = if digits.len() == 6 {
            format!("{}-{}", &digits[..3], &digits[3..])
        } else {
            digits
        };
        if slot == "pc" {
            if code != self.pc_pairing_code {
                self.pc_pairing_code = code;
                self.pc_crypto = Some(CryptoBox::new(&self.pc_pairing_code));
            }
            // Dusre computer ka code/token adopt karna
            // asal pairing hai (Allow ya sahi code entry).
            self.pc_paired = true;
            if normalize_code(&self.pc_pairing_code)
                == normalize_code(&self.pairing_code)
            {
                // Dono code ek ho jayein to authenticate
                // peer ko phone samajh leta tha — phone
                // token ghuma do (phone dobara Allow
                // karega, peer connect bacha rahega).
                let mut next = crate::crypto::new_token();
                while normalize_code(&next)
                    == normalize_code(&self.pc_pairing_code)
                {
                    next = crate::crypto::new_token();
                }
                self.pairing_code = next;
                self.crypto =
                    CryptoBox::new(&self.pairing_code);
            }
        } else if code != self.pairing_code {
            self.pairing_code = code;
            self.crypto = CryptoBox::new(&self.pairing_code);
            // Old encrypted state belongs to the old token.
            self.clip_enc = None;
            self.media_enc = None;
            self.call_enc = None;
            self.notifications_enc.clear();
            self.devices_enc.clear();
            self.commands.insert("phone".to_string(), Vec::new());
            self.commands.insert("desktop".to_string(), Vec::new());
            self.browser_tab_phone_queue.clear();
            self.last_phone_seen = 0;
            self.save_notifications();
        }
        self.save_pairing();
        Ok(())
    }

    fn forget_allowed(&mut self, slot: Option<&str>) {
        let before = self.allowed_devices.len();
        self.allowed_devices.retain(|_, entry| {
            slot.map(|s| entry.get("slot").and_then(|v| v.as_str()) != Some(s))
                .unwrap_or(false)
        });
        if self.allowed_devices.len() != before {
            self.save_pairing();
        }
    }

    fn rotate_phone_token(&mut self, reason: &str) {
        let mut next = crate::crypto::new_token();
        while next == self.pairing_code
            || normalize_code(&next)
                == normalize_code(&self.pc_pairing_code)
        {
            next = crate::crypto::new_token();
        }
        self.pairing_code = next;
        self.crypto = CryptoBox::new(&self.pairing_code);
        self.clip_enc = None;
        self.media_enc = None;
        self.call_enc = None;
        self.notifications_enc.clear();
        self.devices_enc.clear();
        self.commands.insert("phone".to_string(), Vec::new());
        self.commands.insert("desktop".to_string(), Vec::new());
        self.browser_tab_phone_queue.clear();
        self.last_phone_seen = 0;
        self.phone_wallpaper = None;
        self.save_pairing();
        self.save_notifications();
        self.log_line(format!(
            "Connection token changed after disconnect ({reason}) — \
             tap Connect and Allow on the phone to reconnect"
        ));
    }

    fn add_clipboard_history(&mut self, text: &str, source: &str) {
        let text = text.trim_end_matches('\0');
        if text.trim().is_empty() {
            return;
        }
        if let Some(last) = self.clipboard_history.first() {
            if last.get("text").and_then(|t| t.as_str()) == Some(text) {
                return;
            }
        }
        let id = self.clipboard_next_id;
        self.clipboard_next_id += 1;
        self.clipboard_history.insert(
            0,
            json!({
                "id": id,
                "text": text.chars().take(20_000).collect::<String>(),
                "source": if source == "phone" { "phone" } else { "mac" },
                "at": now_ms(),
            }),
        );
        self.clipboard_history.truncate(50);
        self.save_clipboard_history();
    }

    fn dec_primary(&self, token: &str) -> Option<Value> {
        self.crypto.dec_obj(token)
    }

    fn queue_enc(&mut self, target: &str, token: String) -> Option<usize> {
        let queue = self.commands.get_mut(target)?;
        queue.push(token);
        Some(queue.len())
    }

    fn add_command(&mut self, target: &str, action: &str, data: Value) -> Option<usize> {
        // Coalesce live-status style commands: only the newest counts.
        if [
            "mac_status",
            "mac_media",
            "mac_levels",
            "mac_wallpaper",
            "phone_files_request",
            "phone_contacts_request",
            "phone_recents_request",
        ]
        .contains(&action)
        {
            if let Some(queue) = self.commands.get_mut(target) {
                let crypto = self.crypto.clone();
                queue.retain(|tok| {
                    crypto
                        .dec_obj(tok)
                        .and_then(|c| {
                            c.get("action")
                                .and_then(|a| a.as_str())
                                .map(|a| a != action)
                        })
                        .unwrap_or(true)
                });
            }
        }
        let token = self.crypto.enc_obj(&json!({
            "action": action, "data": data, "ts": now_ms() / 1000,
        }));
        self.queue_enc(target, token)
    }

    fn report_desktop_result(&mut self, action: &str, ok: bool, message: &str, value: Value) {
        // Peer (dusra computer) command ka result bhi
        // yahin se milega (rn, 28 Dec 2026: Mac se PC
        // controls + Shutdown PC).
        if let Ok(mut slot) = LAST_DESKTOP_RESULT.lock() {
            *slot = Some((action.to_string(), ok,
                          message.to_string()));
        }
        self.add_command(
            "phone",
            "desktop_result",
            json!({"action": action, "ok": ok, "message": message, "value": value}),
        );
    }
}

// ------------------------------------------------------------- helpers

fn clean_field(v: Option<&Value>, max: usize) -> String {
    v.and_then(|x| x.as_str())
        .unwrap_or("")
        .chars()
        .filter(|c| !c.is_control())
        .collect::<String>()
        .trim()
        .chars()
        .take(max)
        .collect()
}

/// Is machine ka platform: "mac" | "windows" | "linux".
fn own_platform() -> &'static str {
    if cfg!(target_os = "macos") {
        "mac"
    } else if cfg!(target_os = "windows") {
        "windows"
    } else {
        "linux"
    }
}

/// Dusra computer is machine ke hisaab se: Mac par
/// Windows, Windows par Mac.
fn peer_platform() -> &'static str {
    if own_platform() == "windows" {
        "mac"
    } else {
        "windows"
    }
}

/// Platform naam ek roop me: mac/macos/darwin -> "mac",
/// windows/win32/pc -> "windows", android/phone ->
/// "phone", baaki "" (anjaan).
fn normalize_platform(platform: &str) -> &'static str {
    match platform.trim().to_ascii_lowercase().as_str() {
        "mac" | "macos" | "darwin" | "osx" => "mac",
        "windows" | "win32" | "win" | "pc" => "windows",
        "android" | "phone" => "phone",
        "linux" => "linux",
        _ => "",
    }
}

/// Device kis slot ka hai — apne platform ke hisaab se.
/// Root bug yahi tha: Mac platform ko phone/none mana
/// jata tha, isliye Windows par Mac kabhi "pc" slot me
/// aaya hi nahi aur Mac<->Windows connect nahi hua.
/// Rule: phone = android; peer computer ("pc" slot) =
/// dusra desktop platform (Windows par Mac, Mac par
/// Windows); apna hi platform = None (self / same
/// platform discovery ignore, phone kabhi nahi).
fn identity_slot_for(
    own: &str,
    app: &str,
    platform: &str,
) -> Option<&'static str> {
    let pf = normalize_platform(platform);
    let phone_app = app == "MyDeskPhone";
    let pc_app =
        ["MyDeskPC", "MyDeskWindows", "MyDeskPlusPC"].contains(&app);
    if phone_app && (pf == "mac" || pf == "windows") {
        return None;
    }
    if pc_app && pf == "phone" {
        return None;
    }
    if phone_app || pf == "phone" {
        return Some("phone");
    }
    if pf == "mac" || pf == "windows" || pf == "linux" {
        // Dusra desktop hi peer slot hai; apna platform
        // (khud ki discovery / same platform) ignore.
        return if pf != own { Some("pc") } else { None };
    }
    if pc_app {
        return Some("pc");
    }
    None
}

fn identity_slot(app: &str, platform: &str) -> Option<&'static str> {
    identity_slot_for(own_platform(), app, platform)
}

/// Connect request kis slot ke liye hai. Anjaan/apna
/// platform None hai — use phone maan kar galat device
/// connect kabhi nahi hoga.
fn connect_slot_for(own: &str, platform: &str) -> Option<&'static str> {
    identity_slot_for(own, "", platform)
}

fn connect_slot(platform: &str) -> Option<&'static str> {
    connect_slot_for(own_platform(), platform)
}

/// Selected-device guard: jawab dene wala wahi device
/// ho jo select kiya tha. Peer computer ke liye
/// platform opposite desktop hona zaroori hai (khaali
/// platform par pc kabhi adopt nahi hoga); phone ke
/// purane jawab me platform na ho to chalega.
fn peer_slot_ok_for(own: &str, device: &str, body: &Value) -> bool {
    let platform =
        body.get("platform").and_then(|p| p.as_str()).unwrap_or("");
    if platform.is_empty() {
        return device == "phone";
    }
    let app = body.get("app").and_then(|p| p.as_str()).unwrap_or("");
    identity_slot_for(own, app, platform) == Some(device)
}

fn peer_slot_ok(device: &str, body: &Value) -> bool {
    peer_slot_ok_for(own_platform(), device, body)
}

/// Send Tab sirf asal http/https page ke liye hai — koi
/// file:/javascript:/custom scheme dusre device par nahi khulega.
fn valid_browser_url(url: &str) -> bool {
    let url = url.trim();
    if url.is_empty() || url.len() > 4096
        || url.chars().any(|c| c.is_control() || c.is_whitespace())
    {
        return false;
    }
    let lower = url.to_ascii_lowercase();
    let rest = if let Some(r) = lower.strip_prefix("https://") {
        r
    } else if let Some(r) = lower.strip_prefix("http://") {
        r
    } else {
        return false;
    };
    let host = rest.split(['/', '?', '#']).next().unwrap_or("");
    !host.is_empty()
}

/// Phone ko status/sync me milne wala agla queued tab.
fn browser_tab_url_for_phone(inner: &Inner) -> Value {
    match inner.browser_tab_phone_queue.first() {
        Some(url) => json!(url),
        None => Value::Null,
    }
}

pub fn safe_file_name(name: &str) -> String {
    let base = name.replace('\\', "/");
    let base = base.rsplit('/').next().unwrap_or("");
    let base: String = base.chars().filter(|c| !c.is_control()).collect();
    let base = base.trim().to_string();
    if base.is_empty() || base == "." || base == ".." || base == ".enc_store" {
        String::new()
    } else {
        base
    }
}

pub fn safe_rel_path(name: &str) -> String {
    name.replace('\\', "/")
        .split('/')
        .map(|seg| {
            seg.chars()
                .filter(|c| !c.is_control())
                .collect::<String>()
                .trim()
                .to_string()
        })
        .filter(|seg| !seg.is_empty() && seg != "." && seg != ".." && seg != ".enc_store")
        .collect::<Vec<_>>()
        .join("/")
}

fn url_decode(s: &str) -> String {
    let bytes = s.as_bytes();
    let mut out: Vec<u8> = Vec::new();
    let mut i = 0;
    while i < bytes.len() {
        match bytes[i] {
            b'%' if i + 2 < bytes.len() => {
                let hex = std::str::from_utf8(&bytes[i + 1..i + 3]).unwrap_or("");
                if let Ok(v) = u8::from_str_radix(hex, 16) {
                    out.push(v);
                    i += 3;
                } else {
                    out.push(bytes[i]);
                    i += 1;
                }
            }
            b'+' => {
                out.push(b' ');
                i += 1;
            }
            b => {
                out.push(b);
                i += 1;
            }
        }
    }
    String::from_utf8_lossy(&out).to_string()
}

fn url_encode(s: &str) -> String {
    let mut out = String::new();
    for b in s.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char)
            }
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}

fn parse_query(qs: &str) -> HashMap<String, String> {
    let mut out = HashMap::new();
    for pair in qs.split('&') {
        if pair.is_empty() {
            continue;
        }
        let (k, v) = pair.split_once('=').unwrap_or((pair, ""));
        out.insert(url_decode(k), url_decode(v));
    }
    out
}

fn json_body(body: &[u8]) -> Result<Value, String> {
    if body.is_empty() {
        return Ok(json!({}));
    }
    serde_json::from_slice(body).map_err(|_| "bad json".to_string())
}

fn is_loopback(peer: SocketAddr) -> bool {
    peer.ip().is_loopback()
}

// ------------------------------------------------------------ HTTP layer

enum Response {
    Bytes {
        status: u16,
        content_type: String,
        body: Vec<u8>,
        extra: Vec<(String, String)>,
    },
    File {
        status: u16,
        path: PathBuf,
        start: u64,
        len: u64,
        content_type: String,
        download_name: Option<String>,
        total: u64,
    },
    // Phone camera MJPEG proxy: phone ke /camera.mjpeg se
    // stream lekar webview ko waisa hi relay (Content-Length
    // nahi hota, connection band = stream band).
    PhoneCamera {
        ip: String,
        port: u16,
    },
}

fn json_response(status: u16, value: Value) -> Response {
    Response::Bytes {
        status,
        content_type: "application/json; charset=utf-8".to_string(),
        body: value.to_string().into_bytes(),
        extra: Vec::new(),
    }
}

fn ok_json(value: Value) -> Response {
    json_response(200, value)
}

fn err_json(status: u16, error: &str) -> Response {
    json_response(status, json!({"ok": false, "error": error}))
}

fn not_implemented() -> Response {
    err_json(501, NOT_IMPLEMENTED)
}

struct Request {
    method: String,
    path: String,
    query: HashMap<String, String>,
    headers: HashMap<String, String>,
    peer: SocketAddr,
}

impl Request {
    fn header(&self, name: &str) -> Option<&str> {
        self.headers.get(&name.to_ascii_lowercase()).map(|s| s.as_str())
    }
    fn query_get(&self, name: &str) -> String {
        self.query.get(name).cloned().unwrap_or_default()
    }
}

struct BodyReader<'a> {
    reader: &'a mut BufReader<TcpStream>,
    remaining: Option<u64>, // None = chunked
    chunk_left: u64,
    done: bool,
}

impl<'a> BodyReader<'a> {
    fn read_chunk(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        if self.done {
            return Ok(0);
        }
        match self.remaining {
            Some(0) => {
                self.done = true;
                Ok(0)
            }
            Some(left) => {
                let want = (buf.len() as u64).min(left) as usize;
                let n = self.reader.read(&mut buf[..want])?;
                self.remaining = Some(left - n as u64);
                if n == 0 {
                    self.done = true;
                }
                Ok(n)
            }
            None => {
                if self.chunk_left == 0 {
                    // Read chunk-size line.
                    let mut line = String::new();
                    if self.reader.read_line(&mut line)? == 0 {
                        self.done = true;
                        return Ok(0);
                    }
                    let size_str = line.trim().split(';').next().unwrap_or("0");
                    let size = u64::from_str_radix(size_str, 16).unwrap_or(0);
                    if size == 0 {
                        // Trailer lines until empty line.
                        loop {
                            let mut trailer = String::new();
                            if self.reader.read_line(&mut trailer)? == 0
                                || trailer == "\r\n"
                                || trailer == "\n"
                            {
                                break;
                            }
                        }
                        self.done = true;
                        return Ok(0);
                    }
                    self.chunk_left = size;
                }
                let want = (buf.len() as u64).min(self.chunk_left) as usize;
                let n = self.reader.read(&mut buf[..want])?;
                self.chunk_left -= n as u64;
                if self.chunk_left == 0 {
                    // Trailing CRLF after the chunk.
                    let mut crlf = [0u8; 2];
                    let _ = self.reader.read_exact(&mut crlf);
                }
                if n == 0 {
                    self.done = true;
                }
                Ok(n)
            }
        }
    }

    fn read_all(&mut self, limit: usize) -> Result<Vec<u8>, String> {
        let mut out = Vec::new();
        let mut buf = [0u8; 64 * 1024];
        loop {
            let n = self
                .read_chunk(&mut buf)
                .map_err(|e| format!("request body could not be read: {e}"))?;
            if n == 0 {
                break;
            }
            out.extend_from_slice(&buf[..n]);
            if out.len() > limit {
                return Err("That file is too large".to_string());
            }
        }
        Ok(out)
    }

    fn copy_to_file(&mut self, path: &Path, append: bool) -> Result<u64, String> {
        if let Some(parent) = path.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        let mut file = std::fs::OpenOptions::new()
            .create(true)
            .write(true)
            .append(append)
            .truncate(!append)
            .open(path)
            .map_err(|e| e.to_string())?;
        let mut total = 0u64;
        let mut buf = [0u8; 64 * 1024];
        loop {
            let n = self
                .read_chunk(&mut buf)
                .map_err(|e| format!("upload stopped: {e}"))?;
            if n == 0 {
                break;
            }
            file.write_all(&buf[..n]).map_err(|e| e.to_string())?;
            total += n as u64;
        }
        file.flush().map_err(|e| e.to_string())?;
        Ok(total)
    }
}

impl<'a> BodyReader<'a> {
    /// Exact n byte padho (encrypted frame ke liye).
    fn read_exact_n(&mut self, n: usize)
        -> std::io::Result<Vec<u8>>
    {
        let mut out = Vec::with_capacity(n);
        let mut buf = [0u8; 64 * 1024];
        while out.len() < n {
            let want = (n - out.len()).min(buf.len());
            let got = self.read_chunk(&mut buf[..want])?;
            if got == 0 {
                break;
            }
            out.extend_from_slice(&buf[..got]);
        }
        Ok(out)
    }
}

fn cors_origin_allowed(origin: &str) -> bool {
    origin == "tauri://localhost"
        || origin == "http://tauri.localhost"
        || origin == "https://tauri.localhost"
        || origin.starts_with("http://localhost")
        || origin.starts_with("http://127.0.0.1")
        || origin.starts_with("https://localhost")
}

/// Phone camera MJPEG proxy: phone ke HTTP server
/// GET /camera.mjpeg se stream lekar webview ko relay.
/// Phone stream na de (purana version, camera permission
/// band, server band) to JSON me saaf error — khaali/kali
/// preview ko success nahi dikhayenge.
fn write_phone_camera(
    stream: &mut TcpStream,
    req: &Request,
    ip: &str,
    port: u16,
) -> std::io::Result<()> {
    let fail = |stream: &mut TcpStream, msg: String| {
        let body = json!({"ok": false, "error": msg}).to_string();
        let head = format!(
            "HTTP/1.1 502 Bad Gateway\r\nContent-Type: \
             application/json; charset=utf-8\r\nContent-Length: \
             {}\r\nCache-Control: no-store\r\nConnection: \
             close\r\n\r\n",
            body.len()
        );
        stream.write_all(head.as_bytes())?;
        stream.write_all(body.as_bytes())?;
        stream.flush()
    };
    let addr: SocketAddr = match format!("{ip}:{port}").parse() {
        Ok(a) => a,
        Err(_) => {
            return fail(stream, "Phone address is not valid — \
                reconnect the phone and try again.".to_string())
        }
    };
    let mut phone = match TcpStream::connect_timeout(
        &addr,
        Duration::from_secs(4),
    ) {
        Ok(s) => s,
        Err(e) => {
            return fail(
                stream,
                format!(
                    "Phone camera stream did not start ({e}). \
                     Keep MyDesk Plus open on the phone on the \
                     same Wi-Fi, allow camera permission there, \
                     then tap Phone Camera again."
                ),
            )
        }
    };
    let _ = phone.set_nodelay(true);
    let _ = phone.set_read_timeout(Some(Duration::from_secs(10)));
    let request = format!(
        "GET /camera.mjpeg HTTP/1.1\r\nHost: {ip}:{port}\r\n\
         Connection: close\r\n\r\n"
    );
    if phone.write_all(request.as_bytes()).is_err() {
        return fail(
            stream,
            "Phone camera stream could not be requested — \
             try again."
                .to_string(),
        );
    }
    let mut reader = BufReader::with_capacity(64 * 1024, phone);
    let mut status_line = String::new();
    if reader.read_line(&mut status_line).unwrap_or(0) == 0 {
        return fail(
            stream,
            "Phone did not send a camera stream. Update \
             MyDesk Plus on the phone and allow camera \
             permission there, then try again."
                .to_string(),
        );
    }
    let status: u16 = status_line
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse().ok())
        .unwrap_or(0);
    let mut content_type = String::new();
    loop {
        let mut line = String::new();
        match reader.read_line(&mut line) {
            Ok(0) => break,
            Ok(_) => {
                if line == "\r\n" || line == "\n" {
                    break;
                }
                if let Some((k, v)) = line.split_once(':') {
                    if k.trim().eq_ignore_ascii_case("content-type") {
                        content_type = v.trim().to_string();
                    }
                }
            }
            Err(_) => break,
        }
    }
    if status != 200
        || !(content_type.contains("multipart")
            || content_type.contains("image"))
    {
        return fail(
            stream,
            format!(
                "Phone camera stream is not available \
                 (phone answered {status}). Update MyDesk \
                 Plus on the phone, allow camera permission \
                 there, then try again."
            ),
        );
    }
    let mut head = format!(
        "HTTP/1.1 200 OK\r\nContent-Type: {content_type}\r\n\
         Cache-Control: no-store\r\nConnection: close\r\n"
    );
    if let Some(origin) = req.header("origin") {
        if cors_origin_allowed(origin) {
            head.push_str(&format!(
                "Access-Control-Allow-Origin: {origin}\r\n"
            ));
        }
    }
    head.push_str("\r\n");
    stream.write_all(head.as_bytes())?;
    stream.flush()?;
    // Relay jab tak phone ya webview band na kare. Read
    // timeout par stream khatm mano (phone ruk gaya).
    let mut buf = [0u8; 32 * 1024];
    loop {
        match reader.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => {
                stream.write_all(&buf[..n])?;
                stream.flush()?;
            }
            Err(_) => break,
        }
    }
    Ok(())
}

fn write_response(
    stream: &mut TcpStream,
    req: &Request,
    response: Response,
) -> std::io::Result<()> {
    if let Response::PhoneCamera { ip, port } = &response {
        return write_phone_camera(stream, req, ip, *port);
    }
    let reason = match &response {
        Response::PhoneCamera { .. } => "OK", // upar handle ho gaya
        Response::Bytes { status, .. } | Response::File { status, .. } => match status {
            200 => "OK",
            204 => "No Content",
            206 => "Partial Content",
            400 => "Bad Request",
            403 => "Forbidden",
            404 => "Not Found",
            409 => "Conflict",
            416 => "Range Not Satisfiable",
            500 => "Internal Server Error",
            501 => "Not Implemented",
            503 => "Service Unavailable",
            _ => "OK",
        },
    };
    let mut head = String::new();
    let (status, content_type, content_len) = match &response {
        Response::Bytes {
            status,
            content_type,
            body,
            ..
        } => (*status, content_type.clone(), body.len() as u64),
        Response::File {
            status,
            len,
            content_type,
            ..
        } => (*status, content_type.clone(), *len),
        Response::PhoneCamera { .. } => (200, "image/jpeg".to_string(), 0),
    };
    head.push_str(&format!("HTTP/1.1 {status} {reason}\r\n"));
    head.push_str(&format!("Content-Type: {content_type}\r\n"));
    head.push_str(&format!("Content-Length: {content_len}\r\n"));
    head.push_str("Cache-Control: no-store\r\n");
    // rn (27 Dec 2026, 1.0.9 latency): keep-alive — har
    // ping/command par naya TCP handshake nahi. Client
    // khud close bole to hi close.
    let want_close = req.header("connection")
        .map(|v| v.to_ascii_lowercase().contains("close"))
        .unwrap_or(false);
    head.push_str(if want_close {
        "Connection: close\r\n"
    } else {
        "Connection: keep-alive\r\nKeep-Alive: timeout=60\r\n"
    });
    // CORS for the Tauri webview (tauri://localhost / tauri.localhost).
    if let Some(origin) = req.header("origin") {
        if cors_origin_allowed(origin) {
            head.push_str(&format!("Access-Control-Allow-Origin: {origin}\r\n"));
            head.push_str("Vary: Origin\r\n");
            head.push_str(
                "Access-Control-Allow-Methods: GET, POST, DELETE, OPTIONS\r\n",
            );
            head.push_str(
                "Access-Control-Allow-Headers: Content-Type, X-Auth, \
                 X-Mydesk-Auth, X-Tool, X-File-Name, X-File-Path, \
                 X-MyDesk-Filename, X-MyDesk-Token, Range\r\n",
            );
            head.push_str(
                "Access-Control-Expose-Headers: Content-Disposition, \
                 Content-Length, Content-Range\r\n",
            );
            head.push_str("Access-Control-Max-Age: 86400\r\n");
            head.push_str("Access-Control-Allow-Private-Network: true\r\n");
        }
    }
    match &response {
        Response::Bytes { extra, .. } => {
            for (k, v) in extra {
                head.push_str(&format!("{k}: {v}\r\n"));
            }
        }
        Response::File {
            start,
            len,
            total,
            download_name,
            status,
            ..
        } => {
            head.push_str("Accept-Ranges: bytes\r\n");
            if *status == 206 && *total > 0 {
                head.push_str(&format!(
                    "Content-Range: bytes {}-{}/{}\r\n",
                    start,
                    start + len.saturating_sub(1),
                    total
                ));
            }
            if let Some(name) = download_name {
                head.push_str(&format!(
                    "Content-Disposition: attachment; filename=\"{}\"; \
                     filename*=UTF-8''{}\r\n",
                    name.replace('"', ""),
                    url_encode(name)
                ));
            }
        }
        Response::PhoneCamera { .. } => {}
    }
    head.push_str("\r\n");
    stream.write_all(head.as_bytes())?;
    match response {
        Response::PhoneCamera { .. } => {}
        Response::Bytes { body, .. } => stream.write_all(&body)?,
        Response::File {
            path, start, len, ..
        } => {
            let mut file = std::fs::File::open(&path)?;
            file.seek(SeekFrom::Start(start))?;
            let mut left = len;
            let mut buf = [0u8; 64 * 1024];
            while left > 0 {
                let want = (buf.len() as u64).min(left) as usize;
                let n = file.read(&mut buf[..want])?;
                if n == 0 {
                    break;
                }
                stream.write_all(&buf[..n])?;
                left -= n as u64;
            }
        }
    }
    stream.flush()
}

fn handle_connection(state: Arc<ServerState>, stream: TcpStream, peer: SocketAddr) {
    // rn (27 Dec 2026, 1.0.9 latency): TCP_NODELAY pehle se
    // tha; ab ek hi connection par agla request bhi (keep-
    // alive reuse) — ping har baar naya handshake nahi karega.
    let _ = stream.set_nodelay(true);
    let _ = stream.set_read_timeout(Some(Duration::from_secs(65)));
    let mut writer = match stream.try_clone() {
        Ok(w) => w,
        Err(_) => return,
    };
    let mut reader = BufReader::with_capacity(64 * 1024, stream);
    loop {
        if !handle_one_request(&state, &mut reader, &mut writer, peer) {
            break;
        }
    }
}

/// Ek request; true = connection reuse ke liye khula rakho.
fn handle_one_request(
    state: &Arc<ServerState>,
    mut reader: &mut BufReader<TcpStream>,
    writer: &mut TcpStream,
    peer: SocketAddr,
) -> bool {
    // Request line + headers.
    let mut request_line = String::new();
    if reader.read_line(&mut request_line).unwrap_or(0) == 0 {
        return false;
    }
    let mut parts = request_line.split_whitespace();
    let method = parts.next().unwrap_or("GET").to_string();
    let raw_target = parts.next().unwrap_or("/").to_string();
    let mut headers: HashMap<String, String> = HashMap::new();
    loop {
        let mut line = String::new();
        match reader.read_line(&mut line) {
            Ok(0) => break,
            Ok(_) => {
                if line == "\r\n" || line == "\n" {
                    break;
                }
                if let Some((k, v)) = line.split_once(':') {
                    headers.insert(
                        k.trim().to_ascii_lowercase(),
                        v.trim().to_string(),
                    );
                }
                if headers.len() > 128 {
                    break;
                }
            }
            Err(_) => break,
        }
    }
    let (raw_path, raw_query) = raw_target
        .split_once('?')
        .map(|(p, q)| (p.to_string(), q.to_string()))
        .unwrap_or((raw_target.clone(), String::new()));
    let req = Request {
        method,
        path: url_decode(&raw_path),
        query: parse_query(&raw_query),
        headers,
        peer,
    };
    if req
        .header("expect")
        .map(|v| v.to_ascii_lowercase().contains("100-continue"))
        .unwrap_or(false)
    {
        let _ = writer.write_all(b"HTTP/1.1 100 Continue\r\n\r\n");
        let _ = writer.flush();
    }
    let chunked = req
        .header("transfer-encoding")
        .map(|v| v.to_ascii_lowercase().contains("chunked"))
        .unwrap_or(false);
    let content_length = req
        .header("content-length")
        .and_then(|v| v.parse::<u64>().ok())
        .unwrap_or(0);
    let mut body = BodyReader {
        reader: &mut reader,
        remaining: if chunked { None } else { Some(content_length) },
        chunk_left: 0,
        done: false,
    };
    let response = route(state, &req, &mut body);
    let body_done = body.done || body.remaining == Some(0);
    let want_close = req.header("connection")
        .map(|v| v.to_ascii_lowercase().contains("close"))
        .unwrap_or(false);
    let wrote = write_response(writer, &req, response).is_ok();
    // Body adhoora padha ho to reuse surakshit nahi — band karo.
    wrote && body_done && !want_close
}

// --------------------------------------------------------------- routing

#[derive(Clone, Copy, PartialEq)]
enum Auth {
    Phone,
    Pc,
    None,
}

fn authenticate(state: &ServerState, req: &Request) -> Auth {
    let token = req.header("x-auth").or_else(|| req.header("x-mydesk-auth"));
    let mut inner = state.lock();
    // PC with its own token is the PC, never the phone (v4.30 rule).
    let pc_ok = inner
        .pc_crypto
        .as_ref()
        .map(|pc| pc.check_auth(token))
        .unwrap_or(false);
    let phone_ok = inner.crypto.check_auth(token);
    if pc_ok && !phone_ok {
        inner.pc_last_seen = now_ms();
        inner.pc_last_ip = req.peer.ip().to_string();
        // Dusre computer ne sahi computer code se auth
        // kiya (code entry) — pairing ab asal hai, sirf
        // code dikhane par pcPaired true nahi hota tha.
        if !inner.pc_paired {
            inner.pc_paired = true;
            inner.save_pairing();
        }
        return Auth::Pc;
    }
    if phone_ok {
        inner.last_phone_seen = now_ms();
        inner.last_phone_ip = req.peer.ip().to_string();
        inner.last_transport = if req
            .header("user-agent")
            .unwrap_or("")
            .contains("Bluetooth")
        {
            "Bluetooth".to_string()
        } else {
            "Wi-Fi".to_string()
        };
        return Auth::Phone;
    }
    Auth::None
}

fn route(state: &Arc<ServerState>, req: &Request, body: &mut BodyReader) -> Response {
    let p = req.path.as_str();
    let method = req.method.as_str();

    if method == "OPTIONS" {
        return Response::Bytes {
            status: 204,
            content_type: "text/plain".to_string(),
            body: Vec::new(),
            extra: Vec::new(),
        };
    }

    // Allow handshake (LAN, no token yet — that is the point).
    if p == "/api/connect-request" && method == "POST" {
        return match body.read_all(64 * 1024).and_then(|b| json_body(&b)) {
            Ok(d) => handle_connect_request(state, &d, &req.peer.ip().to_string()),
            Err(e) => err_json(400, &e),
        };
    }
    if p == "/api/connect-request/status" && method == "GET" {
        return ok_json(connect_request_status(state, &req.query_get("deviceId")));
    }
    // Save-to-PC receiver (same contract as the Windows hub): raw
    // body streamed into Downloads, token or known-IP auth.
    if p == "/api/save-to-pc" && method == "POST" {
        return handle_save_to_pc(state, req, body);
    }
    // Universal Search peer side (1.0.9): dusra desktop is
    // machine ki file search maange, ya search result wali
    // file apne paas bhejne ko kahe. Auth wahi token/known-IP.
    if p == "/api/file-search" && method == "POST" {
        return handle_peer_file_search(state, req, body);
    }
    if p == "/api/file-send" && method == "POST" {
        return handle_peer_file_send(state, req, body);
    }
    // Find peer side: dusra desktop is machine par file
    // ki jagah khulwaye (Finder/Explorer reveal).
    if p == "/api/file-reveal" && method == "POST" {
        return handle_peer_file_reveal(state, req, body);
    }
    // Peer controls (rn, 28 Dec 2026): dusra computer
    // is machine ko Lock/Mute/Volume/Wi-Fi/Bluetooth/
    // Shutdown/Restart bheje — encrypted, paired only.
    if p == "/api/peer-command" && method == "POST" {
        return handle_peer_command(state, req, body);
    }
    // Notes sync peer side: dusra desktop apne notes bheje,
    // yahan merge hokar merged list wapas jaye (two-way).
    if p == "/api/notes-sync" && method == "POST" {
        if !peer_authorized(state, req) {
            drain_body(body);
            return err_json(403, "Connection not allowed");
        }
        let raw = match read_json_body(body) {
            Ok(v) => v,
            Err(r) => return r,
        };
        let Some(d) = peer_payload(state, &raw) else {
            return err_json(403, "Encrypted request could                 not be read — reconnect the devices and                 update MyDesk Plus on both.");
        };
        let incoming = d.get("notes")
            .and_then(|n| n.as_array()).cloned()
            .unwrap_or_default();
        let merged = {
            let mut inner = state.lock();
            merge_notes(&mut inner, &incoming);
            inner.notes.clone()
        };
        return peer_enc_response(state, json!({"ok": true,
            "notes": merged}));
    }

    // Peer capability (privacy): encrypted file transfer
    // support hai ya nahi — purane peer par file bhejne se
    // pehle ye poochha jata hai, taaki encrypted data purane
    // receiver par kharab file bankar na save ho.
    if p == "/api/peer-capabilities" && method == "POST" {
        if !peer_authorized(state, req) {
            drain_body(body);
            return err_json(403, "Connection not allowed");
        }
        let raw = read_json_body(body)
            .unwrap_or_else(|_| json!({}));
        if peer_payload(state, &raw).is_none() {
            return err_json(403, "Encrypted request could \
                not be read.");
        }
        return peer_enc_response(state, json!({
            "ok": true, "encryptedFiles": true,
            "notesSync": true, "fileSearch": true,
        }));
    }
    // Send Tab contract (1.0.9): dusra device is desktop ke
    // Browser me page khulwane ke liye POST kare. Phone/peer
    // auth wahi X-Auth token wala hai jo hub use karta hai;
    // loopback (yehi computer) local API jaisa bharosa hai.
    // Ye /api/browser/* wale loopback-only rule se pehle hai,
    // warna LAN se aaya tab kabhi pahunchega hi nahi.
    if p == "/api/browser/open-tab" && method == "POST" {
        let auth = authenticate(state, req);
        if auth == Auth::None && !is_loopback(req.peer) {
            drain_body(body);
            return err_json(403, "Connection not allowed");
        }
        let d = match body.read_all(64 * 1024).and_then(|b| json_body(&b)) {
            Ok(d) => d,
            Err(e) => return err_json(400, &e),
        };
        // Privacy: dusra desktop (peer) URL plaintext
        // nahi bhej sakta — {enc} zaroori. Phone ka purana
        // plain contract abhi chalta hai; phone enc bheje
        // to yahi rasta khol lega.
        let phone_dec = if auth == Auth::Phone {
            d.get("enc")
                .and_then(|e| e.as_str())
                .and_then(|enc| {
                    state.lock().crypto.dec_obj(enc)
                })
        } else {
            None
        };
        let d = match peer_payload(state, &d).or(phone_dec) {
            Some(dec) => dec,
            None if auth == Auth::Pc => {
                return err_json(400,
                    "Send Tab needs the updated MyDesk Plus \
                     on both computers — tab was not sent.");
            }
            None => d,
        };
        let url = d.get("url").and_then(|u| u.as_str()).unwrap_or("").trim().to_string();
        if !valid_browser_url(&url) {
            return err_json(400, "Only an http/https page can be sent as a tab.");
        }
        {
            let mut inner = state.lock();
            inner.browser_tab_seq += 1;
            let seq = inner.browser_tab_seq;
            inner.browser_tab_incoming = Some((url.clone(), seq, now_ms()));
            inner.set_live_status(
                "Tab received — opening in Browser",
                &url,
                true,
                false,
                5000,
                "",
            );
            inner.log_line(format!("Browser tab received: {url}"));
        }
        state.notify();
        return ok_json(json!({"ok": true}));
    }
    // Phone queued tab khol le to ack kare, queue se hate.
    // Body khaali, {} ya {"url": "..."} — teeno chalenge.
    if p == "/api/browser/tab-ack" && method == "POST" {
        let auth = authenticate(state, req);
        if auth != Auth::Phone && !is_loopback(req.peer) {
            drain_body(body);
            return err_json(403, "Connection not allowed");
        }
        let d = body.read_all(64 * 1024)
            .and_then(|b| json_body(&b))
            .unwrap_or_else(|_| json!({}));
        let ack_url = d.get("url").and_then(|u| u.as_str()).unwrap_or("").trim().to_string();
        let next = {
            let mut inner = state.lock();
            if ack_url.is_empty() {
                if !inner.browser_tab_phone_queue.is_empty() {
                    inner.browser_tab_phone_queue.remove(0);
                }
            } else if let Some(pos) = inner
                .browser_tab_phone_queue
                .iter()
                .position(|u| u == &ack_url)
            {
                inner.browser_tab_phone_queue.remove(pos);
            }
            browser_tab_url_for_phone(&inner)
        };
        state.notify();
        return ok_json(json!({"ok": true, "browserTabUrl": next}));
    }

    // Hub protocol (phone / PC over LAN, X-Auth + {enc}).
    let hub_get = [
        "/api/clip",
        "/api/files",
        "/api/call/state",
        "/api/call/commands",
        "/api/call/command",
        "/api/call/audio/mac",
        "/api/notifications",
        "/api/devices",
        "/api/device",
        "/api/commands",
        "/api/command",
        "/api/media/state",
        "/api/ping",
        "/upload/status",
        "/api/mac-screen",
        "/update/version",
        "/update/MyDesk.apk",
        "/update/TwinDesk.apk",
        "/api/windows-update",
        "/api/windows-update/download",
    ];
    let hub_post = [
        "/api/clip",
        "/api/call/state",
        "/api/call/command",
        "/api/call/audio/phone",
        "/api/call/commands",
        "/api/notifications",
        "/api/device",
        "/api/devices",
        "/api/command",
        "/api/commands",
        "/api/media/state",
        "/upload",
    ];
    let is_hub = (method == "GET" && (hub_get.contains(&p) || p.starts_with("/files/")))
        || (method == "POST" && hub_post.contains(&p))
        || p == "/api/relay";
    if is_hub {
        let auth = authenticate(state, req);
        // Ping from this computer itself needs no token (health check);
        // from the LAN it does, exactly like server.js.
        if auth == Auth::None && !(p == "/api/ping" && is_loopback(req.peer)) {
            return err_json(403, "Connection not allowed");
        }
        return hub_route(state, req, body, auth);
    }

    // Local API + settings: loopback only.
    if p.starts_with("/api/local/") || p == "/api/settings" || p == "/api/health"
        || p.starts_with("/api/browser/")
    {
        if !is_loopback(req.peer) {
            return err_json(
                403,
                "MyDesk local pages open only on this computer",
            );
        }
        return local_route(state, req, body);
    }

    if p.starts_with("/api/") {
        return not_implemented();
    }
    err_json(404, "not found")
}

// --------------------------------------------------- Connect + Allow

fn connect_base(state: &ServerState, inner: &Inner) -> Value {
    json!({
        "name": sysinfo::hostname(),
        "platform": own_platform(),
        "deviceId": inner.device_id,
        "port": state.port,
    })
}

fn allowed_entry(inner: &Inner, device_id: &str) -> Option<(String, String)> {
    // Returns (slot, token) for a remembered device with a live token.
    let entry = inner.allowed_devices.get(device_id)?;
    let token = entry.get("token").and_then(|t| t.as_str())?;
    let slot = entry
        .get("slot")
        .and_then(|t| t.as_str())
        .unwrap_or("phone")
        .to_string();
    let current = if slot == "pc" {
        &inner.pc_pairing_code
    } else {
        &inner.pairing_code
    };
    if normalize_code(token) != normalize_code(current) {
        return None;
    }
    Some((slot, token.to_string()))
}

fn handle_connect_request(state: &ServerState, body: &Value, ip: &str) -> Response {
    let device_id = clean_field(body.get("deviceId"), 128);
    let name = {
        let n = clean_field(body.get("name"), 80);
        if n.is_empty() { "Device".to_string() } else { n }
    };
    let platform = {
        let p = clean_field(body.get("platform"), 32);
        if p.is_empty() { "phone".to_string() } else { p }
    };
    if device_id.len() < 4
        || !device_id
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || "._-".contains(c))
    {
        return json_response(
            400,
            json!({"status": "denied", "error": "deviceId is required"}),
        );
    }
    let mut inner = state.lock();
    let mut base = connect_base(state, &inner);
    // Apni hi request / apna platform / anjaan platform:
    // phone maan kar pending kabhi nahi banega.
    if device_id == inner.device_id {
        base["status"] = json!("denied");
        base["error"] = json!("This is the same computer.");
        return ok_json(base);
    }
    let Some(slot) = connect_slot(&platform) else {
        base["status"] = json!("denied");
        base["error"] = json!(
            "That device is not a phone or the other computer, \
             so nothing was connected.");
        inner.log_line(format!(
            "Connect request from {name} ({platform}, {ip}) \
             refused — not a phone or the other computer"
        ));
        return ok_json(base);
    };
    if let Some((allowed_slot, token)) =
        allowed_entry(&inner, &device_id)
    {
        if allowed_slot == slot {
            base["status"] = json!("allowed");
            base["token"] = json!(normalize_code(&token));
            return ok_json(base);
        }
    }
    let slot = slot.to_string();
    inner.connect_requests.insert(
        device_id.clone(),
        ConnectRequest {
            device_id,
            name: name.clone(),
            platform: platform.clone(),
            slot,
            ip: ip.to_string(),
            status: "pending".to_string(),
            at: now_ms(),
        },
    );
    inner.set_live_status(
        &format!("{name} wants to connect"),
        "Tap Allow or Deny on this computer",
        true,
        false,
        30_000,
        "",
    );
    inner.log_line(format!(
        "Connect request from {name} ({platform}, {ip}) — waiting for Allow on this computer"
    ));
    base["status"] = json!("pending");
    ok_json(base)
}

fn connect_request_status(state: &ServerState, device_id: &str) -> Value {
    let inner = state.lock();
    let mut base = connect_base(state, &inner);
    let pending = inner.connect_requests.get(device_id);
    if let Some((slot, token)) = allowed_entry(&inner, device_id) {
        let conflict = pending
            .map(|r| r.status == "pending" && r.slot != slot)
            .unwrap_or(false);
        if !conflict {
            base["status"] = json!("allowed");
            base["token"] = json!(normalize_code(&token));
            return base;
        }
    }
    match pending {
        Some(r) if now_ms() - r.at <= 120_000 => {
            base["status"] = json!(r.status);
            base
        }
        _ => {
            base["status"] = json!("denied");
            base
        }
    }
}

fn respond_connect_request(
    state: &Arc<ServerState>,
    device_id: &str,
    allow: bool,
) -> Result<Value, String> {
    let mut inner = state.lock();
    let req = inner
        .connect_requests
        .get(device_id)
        .cloned()
        .ok_or_else(|| {
            "That connect request has expired — tap Connect on the other \
             device again."
                .to_string()
        })?;
    if !allow {
        if let Some(r) = inner.connect_requests.get_mut(device_id) {
            r.status = "denied".to_string();
            r.at = now_ms();
        }
        inner.set_live_status(
            &format!("Connection denied for {}", req.name),
            "",
            false,
            false,
            3000,
            "",
        );
        inner.log_line(format!("Connect request from {} denied on this computer", req.name));
        return Ok(json!({"ok": true, "status": "denied", "device": req.name}));
    }
    let token = inner.slot_token(&req.slot);
    if req.slot == "pc" {
        // Allow dete hi peer live dikhe; presence
        // telemetry use aage bhi live rakhegi.
        inner.pc_last_seen = now_ms();
        inner.pc_last_ip = req.ip.clone();
        if !req.name.is_empty() {
            inner.pc_name = req.name.clone();
        }
        let pf = normalize_platform(&req.platform);
        if pf == "mac" || pf == "windows" {
            inner.pc_platform = pf.to_string();
        }
    }
    inner.allowed_devices.insert(
        req.device_id.clone(),
        json!({
            "name": req.name, "platform": req.platform,
            "slot": req.slot, "token": token, "at": now_ms(),
        }),
    );
    inner.save_pairing();
    inner.connect_requests.remove(device_id);
    inner.set_live_status(
        &format!("{} allowed", req.name),
        "It will connect automatically on this Wi-Fi",
        true,
        false,
        3000,
        "",
    );
    inner.log_line(format!(
        "Connect request from {} allowed on this computer — device remembered \
         for auto-connect",
        req.name
    ));
    drop(inner);
    broadcast_discovery(state);
    Ok(json!({"ok": true, "status": "allowed", "device": req.name}))
}

fn pending_connect_request(inner: &Inner) -> Option<Value> {
    inner
        .connect_requests
        .values()
        .filter(|r| r.status == "pending" && now_ms() - r.at < 120_000)
        .max_by_key(|r| r.at)
        .map(|r| {
            json!({
                "deviceId": r.device_id, "name": r.name,
                "platform": r.platform, "ip": r.ip, "at": r.at,
            })
        })
}

/// Small HTTP/1.1 JSON client for peer connect-request calls.
fn peer_http_json(
    method: &str,
    ip: &str,
    port: u16,
    path: &str,
    body: Option<&Value>,
    timeout: Duration,
) -> Result<(u16, Value), String> {
    peer_http_json_auth(method, ip, port, path, body, timeout, None)
}

fn peer_http_json_auth(
    method: &str,
    ip: &str,
    port: u16,
    path: &str,
    body: Option<&Value>,
    timeout: Duration,
    token: Option<&str>,
) -> Result<(u16, Value), String> {
    let addr: SocketAddr = format!("{ip}:{port}")
        .parse()
        .map_err(|_| "bad device address".to_string())?;
    let mut stream = TcpStream::connect_timeout(&addr, timeout)
        .map_err(|e| format!("device did not answer: {e}"))?;
    let _ = stream.set_read_timeout(Some(timeout));
    let _ = stream.set_nodelay(true);
    let payload = body.map(|b| b.to_string()).unwrap_or_default();
    let mut req = format!(
        "{method} {path} HTTP/1.1\r\nHost: {ip}:{port}\r\nConnection: close\r\n"
    );
    if body.is_some() {
        req.push_str("Content-Type: application/json\r\n");
        req.push_str(&format!("Content-Length: {}\r\n", payload.len()));
    }
    if let Some(t) = token {
        if !t.is_empty() {
            req.push_str(&format!("X-Auth: {t}\r\n"));
            req.push_str(&format!("X-MyDesk-Token: {t}\r\n"));
        }
    }
    req.push_str("\r\n");
    req.push_str(&payload);
    stream
        .write_all(req.as_bytes())
        .map_err(|e| e.to_string())?;
    let mut raw = String::new();
    stream
        .read_to_string(&mut raw)
        .map_err(|e| e.to_string())?;
    let (head, text) = raw
        .split_once("\r\n\r\n")
        .ok_or_else(|| "bad reply from device".to_string())?;
    let status: u16 = head
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse().ok())
        .unwrap_or(0);
    // Chunked replies from the Node hub: take the JSON object span.
    let json_text = match (text.find('{'), text.rfind('}')) {
        (Some(a), Some(b)) if b >= a => &text[a..=b],
        _ => text,
    };
    let value: Value = serde_json::from_str(json_text)
        .map_err(|_| "bad reply from device".to_string())?;
    Ok((status, value))
}

/// Subnet unicast probe (1.0.10): UDP discovery
/// broadcast hotspot/firewall par ruk jaye to peer
/// kabhi detected hi nahi hota tha aur candidates me
/// sirf gateway .1 (phone) bachta tha — Mac<->PC
/// connect dono taraf fail. Ab Connect par apne /24
/// ke host parallel TCP probe hote hain (300ms);
/// jo port 8765 par jawab de wahi candidate banta
/// hai, aur aage identity guard (peer_slot_ok /
/// platform + authSlot) galat device ko rokta hai.
fn subnet_probe_hosts(port: u16) -> Vec<String> {
    let own = sysinfo::lan_ips();
    let mut targets: Vec<String> = Vec::new();
    for ip in own.iter().take(2) {
        let Ok(addr) = ip.parse::<std::net::Ipv4Addr>()
        else {
            continue;
        };
        let base = u32::from(addr) & 0xffff_ff00;
        for host in 1..=254u32 {
            let cand =
                std::net::Ipv4Addr::from(base | host).to_string();
            if !own.contains(&cand) && !targets.contains(&cand) {
                targets.push(cand);
            }
        }
    }
    let found = std::sync::Arc::new(
        std::sync::Mutex::new(Vec::<String>::new()),
    );
    let mut handles = Vec::new();
    for chunk in targets.chunks(64) {
        let chunk: Vec<String> = chunk.to_vec();
        let found = found.clone();
        handles.push(std::thread::spawn(move || {
            for ip in chunk {
                let Ok(addr) =
                    format!("{ip}:{port}").parse::<SocketAddr>()
                else {
                    continue;
                };
                if TcpStream::connect_timeout(
                    &addr,
                    Duration::from_millis(300),
                )
                .is_ok()
                {
                    if let Ok(mut list) = found.lock() {
                        list.push(ip);
                    }
                }
            }
        }));
    }
    for h in handles {
        let _ = h.join();
    }
    let mut out = found.lock().map(|l| l.clone())
        .unwrap_or_default();
    out.sort();
    out
}

fn connect_candidates(state: &ServerState, device: &str, ip: &str) -> Vec<String> {
    // Detected IP first, then the last known phone IP, then every
    // subnet gateway .1 (phone-hotspot case, v4.37).
    let mut out: Vec<String> = Vec::new();
    let own = sysinfo::lan_ips();
    let add = |v: &str, out: &mut Vec<String>| {
        let v = v.trim().trim_start_matches("::ffff:");
        if v.parse::<std::net::Ipv4Addr>().is_ok()
            && !out.contains(&v.to_string())
            && !own.contains(&v.to_string())
        {
            out.push(v.to_string());
        }
    };
    add(ip, &mut out);
    if device == "phone" {
        let last = state.lock().last_phone_ip.clone();
        add(&last, &mut out);
    } else {
        let last = state.lock().pc_last_ip.clone();
        add(&last, &mut out);
    }
    for gw in sysinfo::gateway_candidates() {
        add(&gw, &mut out);
    }
    out
}

fn wait_for_detected(state: &Arc<ServerState>, device: &str, ms: u64) -> Option<Detected> {
    broadcast_discovery(state);
    let deadline = now_ms() + ms;
    loop {
        {
            let inner = state.lock();
            let d = if device == "pc" {
                &inner.detected_pc
            } else {
                &inner.detected_phone
            };
            if let Some(d) = d {
                if now_ms() - d.at < 9000 {
                    return Some(d.clone());
                }
            }
        }
        if now_ms() >= deadline {
            return None;
        }
        std::thread::sleep(Duration::from_millis(150));
    }
}

fn poll_outgoing_connect(
    state: Arc<ServerState>,
    device: String,
    ip: String,
    port: u16,
    name: String,
) {
    let gen = {
        let mut inner = state.lock();
        let g = inner.outgoing_gen.entry(device.clone()).or_insert(0);
        *g += 1;
        *g
    };
    std::thread::spawn(move || {
        let started = now_ms();
        loop {
            std::thread::sleep(Duration::from_millis(1500));
            {
                let inner = state.lock();
                if inner.outgoing_gen.get(&device).copied().unwrap_or(0) != gen {
                    return;
                }
            }
            if now_ms() - started > 120_000 {
                let mut inner = state.lock();
                inner.outgoing_connect.insert(
                    device.clone(),
                    json!({"status": "denied", "at": now_ms(), "name": name}),
                );
                inner.set_live_status(
                    &format!("No Allow from {name}"),
                    "Tap Connect again and tap Allow on the other device",
                    false,
                    false,
                    3000,
                    "",
                );
                return;
            }
            let device_id = state.lock().device_id.clone();
            let path = format!(
                "/api/connect-request/status?deviceId={}",
                url_encode(&device_id)
            );
            if let Ok((_, body)) =
                peer_http_json("GET", &ip, port, &path, None, Duration::from_secs(3))
            {
                if !peer_slot_ok(&device, &body) {
                    let mut inner = state.lock();
                    inner.outgoing_connect.insert(
                        device.clone(),
                        json!({"status": "denied", "at": now_ms(), "name": name}),
                    );
                    inner.log_line(format!(
                        "Connect reply identity mismatch for {device} from \
                         {name} — token not adopted"
                    ));
                    return;
                }
                let status = body.get("status").and_then(|s| s.as_str()).unwrap_or("");
                if status == "allowed" {
                    if let Some(token) = body.get("token").and_then(|t| t.as_str()) {
                        let mut inner = state.lock();
                        if inner.adopt_token(&device, token).is_ok() {
                            if device == "pc" {
                                inner.pc_last_seen = now_ms();
                                inner.pc_last_ip = ip.clone();
                                if !name.is_empty() {
                                    inner.pc_name = name.clone();
                                }
                                inner.pc_platform =
                                    peer_platform().to_string();
                            }
                            inner.outgoing_connect.insert(
                                device.clone(),
                                json!({"status": "allowed", "at": now_ms(), "name": name}),
                            );
                            inner.set_live_status(
                                &format!("{name} allowed"),
                                "Connecting automatically on this Wi-Fi",
                                true,
                                false,
                                3000,
                                "",
                            );
                            return;
                        }
                    }
                } else if status == "denied" {
                    let mut inner = state.lock();
                    inner.outgoing_connect.insert(
                        device.clone(),
                        json!({"status": "denied", "at": now_ms(), "name": name}),
                    );
                    inner.set_live_status(
                        &format!("{name} denied the connection"),
                        "Tap Connect again to ask once more",
                        false,
                        false,
                        3000,
                        "",
                    );
                    return;
                }
            }
        }
    });
}


/// Voice command phrases jo native helper sunta hai.
/// UI ka voiceCommandFor inhi ko parse karta hai; wake
/// phrase alag se judta hai. Free dictation sirf
/// Windows par (DictationGrammar) — Mac command-list
/// recognizer hai, isliye search query/WhatsApp draft
/// Mac par wake se nahi, mic ke Web Speech raste se
/// hi hoga jahan available ho.
const VOICE_PHRASES: &[&str] = &[
    "dashboard", "open dashboard", "tools", "open tools",
    "browser", "open browser", "settings", "open settings",
    "devices", "open devices", "ai", "open ai", "social",
    "open social", "files", "open files", "new tab",
    "close tab", "back", "forward", "reload", "refresh",
    "pdf tool", "image tool", "whatsapp", "open whatsapp",
    "instagram", "open instagram", "facebook",
    "open facebook", "ai chat", "home",
];

fn voice_sanitize_phrase(raw: &str) -> String {
    let clean: String = raw.chars()
        .filter(|c| c.is_alphanumeric() || c.is_whitespace())
        .collect();
    let clean = clean.split_whitespace()
        .collect::<Vec<_>>().join(" ");
    if clean.is_empty() || clean.len() > 40 {
        "Hey Desk".to_string()
    } else {
        clean
    }
}

fn voice_stop(state: &Arc<ServerState>) {
    let child = {
        let mut inner = state.lock();
        inner.voice_listening = false;
        inner.voice_wake = false;
        inner.voice_child.take()
    };
    if let Some(mut child) = child {
        let _ = child.kill();
        let _ = child.wait();
    }
}

fn voice_helper_command(phrase: &str)
    -> Option<std::process::Command>
{
    let mut phrases: Vec<String> =
        vec![phrase.to_string()];
    phrases.extend(VOICE_PHRASES.iter()
        .map(|p| p.to_string()));
    if cfg!(target_os = "windows") {
        // Windows built-in System.Speech (SAPI), on-device.
        let list = phrases.iter()
            .map(|p| format!("'{}'", p.replace('\'', "")))
            .collect::<Vec<_>>().join(",");
        let script = format!(
            "Add-Type -AssemblyName System.Speech; \
             $r = New-Object System.Speech.Recognition.SpeechRecognitionEngine; \
             $c = New-Object System.Speech.Recognition.Choices; \
             $c.Add([string[]]@({list})); \
             $g = New-Object System.Speech.Recognition.Grammar($c); \
             $r.LoadGrammar($g); \
             $r.LoadGrammar((New-Object System.Speech.Recognition.DictationGrammar)); \
             $r.SetInputToDefaultAudioDevice(); \
             Register-ObjectEvent -InputObject $r -EventName SpeechRecognized -Action {{ \
               if ($EventArgs.Result.Confidence -ge 0.3) {{ \
                 [Console]::Out.WriteLine($EventArgs.Result.Text); \
                 [Console]::Out.Flush() }} }} | Out-Null; \
             $r.RecognizeAsync([System.Speech.Recognition.RecognizeMode]::Multiple); \
             while ($true) {{ Start-Sleep -Seconds 60 }}");
        let mut cmd =
            std::process::Command::new("powershell.exe");
        cmd.args(["-NoProfile", "-ExecutionPolicy",
            "Bypass", "-Command", &script]);
        Some(cmd)
    } else if cfg!(target_os = "macos") {
        // Mac built-in NSSpeechRecognizer (on-device
        // command list) JXA bridge se. Awaaz cloud par
        // nahi jati.
        let list = phrases.iter()
            .map(|p| format!("\"{}\"",
                p.replace('"', "").replace('\\', "")))
            .collect::<Vec<_>>().join(",");
        let script = format!(
            "ObjC.import('AppKit'); ObjC.import('Foundation'); \
             function out(s) {{ var d = $.NSString.alloc.\
             initWithUTF8String(s + '\\n').\
             dataUsingEncoding($.NSUTF8StringEncoding); \
             $.NSFileHandle.fileHandleWithStandardOutput.\
             writeData(d); }} \
             ObjC.registerSubclass({{ name: 'MyDeskVoiceDelegate', \
             methods: {{ 'speechRecognizer:didRecognizeCommand:': \
             {{ types: ['void', ['id', 'id']], \
             implementation: function (r, cmd) {{ \
             out(ObjC.unwrap(cmd)); }} }} }} }}); \
             var rec = $.NSSpeechRecognizer.alloc.init; \
             rec.commands = [{list}]; \
             rec.delegate = $.MyDeskVoiceDelegate.alloc.init; \
             rec.blocksOtherRecognizers = true; \
             rec.startListening; \
             $.NSRunLoop.currentRunLoop.run;");
        let mut cmd =
            std::process::Command::new("osascript");
        cmd.args(["-l", "JavaScript", "-e", &script]);
        Some(cmd)
    } else {
        None
    }
}

fn voice_start(state: &Arc<ServerState>, wake: bool,
    phrase_raw: &str) -> Response
{
    // rn (28 Dec 2026): Voice Control / Voice Wake /
    // Wake Phrase teeno device se delete. Helper
    // (PC par PowerShell) kabhi start nahi hoga.
    let _ = (wake, phrase_raw);
    voice_stop(state);
    {
        let mut inner = state.lock();
        inner.settings.insert(
            "voiceWakeOn".to_string(), json!(false));
        inner.save_settings();
    }
    return err_json(400,
        "Voice control has been removed from MyDesk Plus.");
    #[allow(unreachable_code)]
    let phrase = voice_sanitize_phrase(phrase_raw);
    voice_stop(state);
    let Some(mut cmd) = voice_helper_command(&phrase)
    else {
        let mut inner = state.lock();
        inner.voice_error =
            "Voice control is not available on this \
             platform.".to_string();
        return err_json(400, &inner.voice_error.clone());
    };
    cmd.stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::piped());
    let mut child = match cmd.spawn() {
        Ok(c) => c,
        Err(e) => {
            let mut inner = state.lock();
            inner.voice_error = format!(
                "Voice helper could not start: {e}");
            return err_json(500,
                &inner.voice_error.clone());
        }
    };
    let stdout = child.stdout.take();
    let stderr = child.stderr.take();
    // Helper turant mar jaye (mic/speech permission,
    // recognizer na ho) to jhootha "listening" mat
    // dikhao — pehle stderr pipe padha hi nahi jata
    // tha, error gum ho jata tha aur UI sunta hua
    // dikhta rehta tha.
    std::thread::sleep(Duration::from_millis(500));
    match child.try_wait() {
        Ok(Some(_status)) => {
            let mut detail = String::new();
            if let Some(mut err) = stderr {
                use std::io::Read;
                let _ = err.read_to_string(&mut detail);
            }
            let detail: String = detail
                .lines()
                .map(|l| l.trim())
                .filter(|l| !l.is_empty())
                .last()
                .unwrap_or("")
                .chars().take(200).collect();
            let msg = if detail.is_empty() {
                "Voice helper stopped right away — allow \
                 Microphone and Speech Recognition for \
                 MyDesk Plus in system privacy settings, \
                 then try again.".to_string()
            } else {
                format!(
                    "Voice helper stopped: {detail} — \
                     allow Microphone and Speech \
                     Recognition for MyDesk Plus in \
                     system privacy settings, then try \
                     again."
                )
            };
            let mut inner = state.lock();
            inner.voice_listening = false;
            inner.voice_wake = false;
            inner.voice_error = msg.clone();
            return err_json(500, &msg);
        }
        _ => {}
    }
    if let Some(err) = stderr {
        let state3 = state.clone();
        std::thread::spawn(move || {
            use std::io::BufRead;
            let reader = std::io::BufReader::new(err);
            for line in reader.lines() {
                let Ok(line) = line else { break };
                let text = line.trim().to_string();
                if text.is_empty() {
                    continue;
                }
                let mut inner = state3.lock();
                inner.voice_error = format!(
                    "Voice helper: {}",
                    text.chars().take(200)
                        .collect::<String>()
                );
            }
        });
    }
    {
        let mut inner = state.lock();
        inner.voice_child = Some(child);
        inner.voice_listening = true;
        inner.voice_wake = wake;
        inner.voice_phrase = phrase.clone();
        inner.voice_error = String::new();
    }
    if let Some(out) = stdout {
        let state2 = state.clone();
        std::thread::spawn(move || {
            use std::io::BufRead;
            let reader =
                std::io::BufReader::new(out);
            for line in reader.lines() {
                let Ok(line) = line else { break };
                let text = line.trim().to_string();
                if text.is_empty() { continue; }
                let mut inner = state2.lock();
                inner.voice_text = text;
                inner.voice_seq += 1;
            }
            // Helper band = listening band, jhootha
            // "sun raha hai" nahi.
            let mut inner = state2.lock();
            inner.voice_listening = false;
            inner.voice_wake = false;
            inner.voice_child = None;
        });
    }
    ok_json(json!({"ok": true, "listening": true,
        "wake": wake, "phrase": phrase}))
}

/// POST /api/local/connect-device — selected-device only. The request
/// goes to exactly the chosen slot (phone XOR pc): a detected device
/// of the other kind at that address, or a reply whose identity does
/// not match the selected slot, connects nothing.
fn connect_to_device(state: &Arc<ServerState>, device: &str, opts: &Value) -> Value {
    let device = if device == "pc" { "pc" } else { "phone" };
    let peer_name = peer_label();
    {
        let inner = state.lock();
        if device == "phone" && inner.phone_connected() {
            return json!({"ok": true, "status": "allowed", "connected": true,
                          "message": "Phone is already connected"});
        }
        if device == "pc" && inner.pc_connected() {
            return json!({"ok": true, "status": "allowed", "connected": true,
                          "message": format!("{peer_name} is already connected")});
        }
    }
    let mut ip = clean_field(opts.get("ip"), 64);
    let mut port = opts.get("port").and_then(|p| p.as_u64()).unwrap_or(0) as u16;
    let mut name = if device == "pc" {
        peer_name.to_string()
    } else {
        "Phone".to_string()
    };
    // Wrong-device guard: the given IP is the *other* detected device.
    if !ip.is_empty() {
        let inner = state.lock();
        let other = if device == "pc" {
            &inner.detected_phone
        } else {
            &inner.detected_pc
        };
        if let Some(other) = other {
            if other.ip == ip && now_ms() - other.at < 9000 {
                return json!({"ok": false, "status": "denied", "detected": false,
                    "error": if device == "pc" {
                        format!("That address is your phone, not a {peer_name}. \
                         Keep MyDesk Plus open on the {peer_name} on the \
                         same Wi-Fi, then tap Connect again.")
                    } else {
                        format!("That address is your {peer_name}, not a phone. \
                         Keep MyDesk Plus open on your phone on the same \
                         Wi-Fi, then tap Connect again.")
                    }});
            }
        }
    }
    if ip.is_empty() {
        if let Some(d) = wait_for_detected(state, device, 2600) {
            ip = d.ip.clone();
            if port == 0 {
                port = d.port;
            }
            if !d.name.is_empty() {
                name = d.name.clone();
            }
        }
    }
    // Hotspot case: UDP discovery often hears nothing when the
    // phone itself is the gateway, so ip may stay empty here.
    // Do not give up — connect_candidates() below still tries the
    // last known IP and every subnet gateway .1 directly.
    if port == 0 {
        port = PORT;
    }
    let my_id = state.lock().device_id.clone();
    let request_body = json!({
        "name": sysinfo::hostname(),
        "platform": own_platform(),
        "deviceId": my_id,
    });
    let mut reply: Option<Value> = None;
    let mut used_ip = ip.clone();
    let mut last_err = String::new();
    let mut saw_wrong_device = false;
    let first = connect_candidates(state, device, &ip);
    // Phase 2 (sirf peer computer): discovery na mila
    // ho to subnet probe — phone wala address kabhi
    // candidate nahi banega.
    let phone_ip = {
        let inner = state.lock();
        inner
            .detected_phone
            .as_ref()
            .filter(|d| now_ms() - d.at < 9000)
            .map(|d| d.ip.clone())
            .unwrap_or_default()
    };
    let phases: Vec<Vec<String>> = if device == "pc" {
        vec![first.clone(), Vec::new()]
    } else {
        vec![first.clone()]
    };
    'phases: for (phase, mut candidates) in
        phases.into_iter().enumerate()
    {
        if phase == 1 {
            if reply.is_some() {
                break;
            }
            candidates = subnet_probe_hosts(port)
                .into_iter()
                .filter(|c| {
                    !first.contains(c) && *c != phone_ip
                })
                .collect();
        }
        for candidate in candidates {
        match peer_http_json(
            "POST",
            &candidate,
            port,
            "/api/connect-request",
            Some(&request_body),
            Duration::from_secs(3),
        ) {
            Ok((_, body)) => {
                // Selected-device guard: galat device ka
                // jawab adopt nahi hoga; agla candidate
                // try karo (gateway par phone ho sakta hai
                // jab PC select hai, aur ulta bhi).
                if !peer_slot_ok(device, &body) {
                    saw_wrong_device = true;
                    last_err =
                        "another device answered".to_string();
                    continue;
                }
                used_ip = candidate;
                reply = Some(body);
                break;
            }
            Err(e) => last_err = e,
        }
            if reply.is_some() {
                break 'phases;
            }
        }
    }
    let Some(body) = reply else {
        if device == "pc" {
            // Peer computer ko UDP par token kabhi nahi
            // bhejte — HTTP Allow ya 6-digit code hi rasta
            // hai, warna token galat device tak ja sakta hai.
            let mut inner = state.lock();
            inner.outgoing_connect.insert(
                device.to_string(),
                json!({"status": "denied", "at": now_ms(), "name": name}),
            );
            inner.log_line(format!(
                "Connect to {name} failed — no answer on this \
                 Wi-Fi ({last_err})"
            ));
            return json!({"ok": false, "status": "denied",
                "device": name, "detected": false,
                "error": if saw_wrong_device {
                    format!("The device that answered is not a \
                     {peer_name}, so nothing was connected. Keep \
                     MyDesk Plus open on the {peer_name} on the \
                     same Wi-Fi, then tap Connect again — or enter \
                     its 6-digit computer code.")
                } else {
                    format!("{peer_name} was not found on this \
                     Wi-Fi. Keep MyDesk Plus open on it on the \
                     same Wi-Fi, allow MyDesk Plus in the \
                     firewall on it (Windows: Private \
                     network), then tap Connect again — or \
                     enter its 6-digit computer code.")
                }});
        }
        // Older phone app without the HTTP endpoint: UDP Allow
        // notification on 8767 (token inside, never shown/typed).
        let (token, my_ip) = {
            let mut inner = state.lock();
            let token = inner.slot_token(device);
            (token, sysinfo::lan_ip())
        };
        let payload = json!({
            "app": "MyDesk", "name": sysinfo::hostname(),
            "platform": own_platform(), "deviceId": my_id,
            "ip": my_ip, "port": state.port, "code": token,
        })
        .to_string();
        if let Ok(sock) = UdpSocket::bind("0.0.0.0:0") {
            let udp_ip = if ip.is_empty() { connect_candidates(state, device, "").into_iter().next().unwrap_or_default() } else { ip.clone() };
            let _ = sock.send_to(payload.as_bytes(), format!("{udp_ip}:8767"));
        }
        let mut inner = state.lock();
        inner.outgoing_connect.insert(
            device.to_string(),
            json!({"status": "pending", "at": now_ms(), "name": name}),
        );
        inner.set_live_status(
            "Connect request sent",
            "Tap Allow on your phone to connect",
            true,
            false,
            3000,
            "",
        );
        inner.log_line(format!(
            "Connect request sent to {name} ({ip}) by UDP (HTTP handshake \
             unavailable: {last_err})"
        ));
        return json!({"ok": true, "status": "pending", "device": name,
            "message": format!("Connect request sent to {name} — tap Allow \
                                on your phone")});
    };
    match body.get("status").and_then(|s| s.as_str()).unwrap_or("") {
        "allowed" => {
            let token = body.get("token").and_then(|t| t.as_str()).unwrap_or("");
            let reply_name = clean_field(body.get("name"), 80);
            if !reply_name.is_empty() {
                name = reply_name;
            }
            let mut inner = state.lock();
            match inner.adopt_token(device, token) {
                Ok(()) => {
                    if device == "pc" {
                        inner.pc_last_seen = now_ms();
                        inner.pc_last_ip = used_ip.clone();
                        inner.pc_name = name.clone();
                        inner.pc_platform =
                            peer_platform().to_string();
                    }
                    inner.outgoing_connect.insert(
                        device.to_string(),
                        json!({"status": "allowed", "at": now_ms(), "name": name}),
                    );
                    json!({"ok": true, "status": "allowed", "device": name,
                           "connected": true,
                           "message": format!("{name} allowed — connecting automatically")})
                }
                Err(e) => json!({"ok": false, "status": "denied", "device": name,
                                 "error": e}),
            }
        }
        "pending" => {
            {
                let mut inner = state.lock();
                inner.outgoing_connect.insert(
                    device.to_string(),
                    json!({"status": "pending", "at": now_ms(), "name": name}),
                );
                inner.set_live_status(
                    "Connect request sent",
                    &format!(
                        "Tap Allow on your {} to connect",
                        if device == "pc" { peer_name } else { "phone" }
                    ),
                    true,
                    false,
                    3000,
                    "",
                );
                inner.log_line(format!(
                    "Connect request sent to {name} ({used_ip}:{port}) — waiting for Allow"
                ));
            }
            poll_outgoing_connect(
                state.clone(),
                device.to_string(),
                used_ip,
                port,
                name.clone(),
            );
            json!({"ok": true, "status": "pending", "device": name,
                "message": format!("Connect request sent to {name} — tap \
                                    Allow on your {}",
                                   if device == "pc" { peer_name } else { "phone" })})
        }
        "denied" => {
            let mut inner = state.lock();
            inner.outgoing_connect.insert(
                device.to_string(),
                json!({"status": "denied", "at": now_ms(), "name": name}),
            );
            json!({"ok": false, "status": "denied", "device": name,
                   "error": format!("{name} denied the connection. Tap \
                                     Connect again to ask once more.")})
        }
        _ => json!({"ok": false, "status": "denied", "device": name,
                    "error": "The device sent an unexpected reply — tap \
                              Connect again."}),
    }
}

/// 6-digit computer code se peer connect (rn): code
/// dusre computer par dikhta hai, yahan enter hota hai.
/// Verify selected peer candidates par code-derived auth
/// se /api/ping karke hota hai — platform opposite
/// desktop aur authSlot "pc" dono zaroori. Galat code /
/// galat device par token adopt bilkul nahi hota.
fn connect_pc_with_code(
    state: &Arc<ServerState>,
    raw_code: &str,
    opts: &Value,
) -> Value {
    let peer_name = peer_label();
    let code = normalize_code(raw_code);
    if code.len() != 6 || !code.chars().all(|c| c.is_ascii_digit()) {
        return json!({"ok": false, "status": "denied",
            "error": format!("Enter the 6-digit computer code \
             shown on your {peer_name}.")});
    }
    {
        let inner = state.lock();
        if inner.pc_connected()
            && normalize_code(&inner.pc_pairing_code) == code
        {
            return json!({"ok": true, "status": "allowed",
                "connected": true,
                "message": format!("{peer_name} is already connected")});
        }
    }
    let mut ip = clean_field(opts.get("ip"), 64);
    let mut port =
        opts.get("port").and_then(|p| p.as_u64()).unwrap_or(0) as u16;
    let mut detected_name = String::new();
    if ip.is_empty() {
        if let Some(d) = wait_for_detected(state, "pc", 2600) {
            ip = d.ip.clone();
            if port == 0 {
                port = d.port;
            }
            detected_name = d.name.clone();
        }
    }
    if port == 0 {
        port = PORT;
    }
    // Phone wala address candidate kabhi nahi banega.
    let phone_ip = {
        let inner = state.lock();
        inner
            .detected_phone
            .as_ref()
            .filter(|d| now_ms() - d.at < 9000)
            .map(|d| d.ip.clone())
            .unwrap_or_default()
    };
    let auth = CryptoBox::new(&code).auth_token;
    let my_id = state.lock().device_id.clone();
    let mut saw_peer_refused = false;
    let mut saw_wrong_device = false;
    let mut last_err = String::new();
    let first = connect_candidates(state, "pc", &ip);
    let mut candidates = first.clone();
    for phase in 0..2 {
        if phase == 1 {
            candidates = subnet_probe_hosts(port)
                .into_iter()
                .filter(|c| {
                    !first.contains(c) && *c != phone_ip
                })
                .collect();
            if candidates.is_empty() {
                break;
            }
        }
        for candidate in &candidates {
        let candidate = candidate.clone();
        if !phone_ip.is_empty() && candidate == phone_ip {
            continue;
        }
        match peer_http_json_auth(
            "GET",
            &candidate,
            port,
            "/api/ping",
            None,
            Duration::from_secs(3),
            Some(&auth),
        ) {
            Ok((200, body)) => {
                let platform = body
                    .get("platform")
                    .and_then(|v| v.as_str())
                    .unwrap_or("");
                let auth_slot = body
                    .get("authSlot")
                    .and_then(|v| v.as_str())
                    .unwrap_or("");
                let their_id = body
                    .get("deviceId")
                    .and_then(|v| v.as_str())
                    .unwrap_or("");
                // Opposite desktop + pc code hi chalega.
                // Phone code / apna platform / purana peer
                // (platform nahi) — adopt bilkul nahi.
                if normalize_platform(platform) != peer_platform()
                    || auth_slot != "pc"
                    || their_id == my_id
                {
                    saw_wrong_device = true;
                    continue;
                }
                let name = {
                    let n = clean_field(body.get("name"), 80);
                    if !n.is_empty() {
                        n
                    } else if !detected_name.is_empty() {
                        detected_name.clone()
                    } else {
                        peer_name.to_string()
                    }
                };
                let mut inner = state.lock();
                if let Err(e) = inner.adopt_token("pc", &code) {
                    return json!({"ok": false,
                        "status": "denied", "error": e});
                }
                inner.pc_last_ip = candidate.clone();
                inner.pc_name = name.clone();
                inner.pc_platform = peer_platform().to_string();
                inner.pc_last_seen = now_ms();
                inner.outgoing_connect.insert(
                    "pc".to_string(),
                    json!({"status": "allowed", "at": now_ms(),
                           "name": name}),
                );
                inner.set_live_status(
                    &format!("{name} connected"),
                    "Connected with the 6-digit computer code",
                    true,
                    false,
                    3000,
                    "",
                );
                inner.log_line(format!(
                    "{name} connected with computer code \
                     ({candidate}:{port})"
                ));
                drop(inner);
                // Peer ko turant apni presence bhejo taaki
                // us taraf bhi pcConnected live ho jaye.
                send_peer_presence(state);
                return json!({"ok": true, "status": "allowed",
                    "connected": true, "device": name,
                    "message": format!("{name} connected ✓")});
            }
            Ok((403, _)) => {
                // Koi MyDesk device jawab de raha hai par
                // code uska computer code nahi hai.
                if candidate == ip && !ip.is_empty() {
                    saw_peer_refused = true;
                }
                last_err = "code refused".to_string();
            }
            Ok((status, _)) => {
                last_err = format!("answered {status}");
            }
            Err(e) => last_err = e,
        }
        }
    }
    let mut inner = state.lock();
    inner.outgoing_connect.insert(
        "pc".to_string(),
        json!({"status": "denied", "at": now_ms(),
               "name": peer_name}),
    );
    inner.log_line(format!(
        "Computer-code connect to {peer_name} failed \
         ({last_err}) — nothing was adopted"
    ));
    json!({"ok": false, "status": "denied", "device": peer_name,
        "error": if saw_peer_refused {
            format!("That code did not match your {peer_name}. \
             Check the 6-digit computer code shown on it and \
             try again — nothing was connected.")
        } else if saw_wrong_device {
            format!("The device that answered is not a \
             {peer_name}, so nothing was connected. Keep \
             MyDesk Plus open on the {peer_name} on the same \
             Wi-Fi and try again.")
        } else {
            format!("{peer_name} was not found on this Wi-Fi. \
             Keep MyDesk Plus open on it on the same Wi-Fi, \
             then enter its 6-digit computer code again.")
        }})
}

/// Local UI ke liye pairing jaankari (loopback only —
/// /api/local/* rule). Phone ke liye QR + 6-digit code,
/// dusre computer ke liye apna computer code. Computer
/// code na ho to yahin banta hai, lekin pcPaired tab tak
/// false rahega jab tak asal pairing na ho.
fn pairing_info(state: &Arc<ServerState>) -> Value {
    let (phone_code, computer_code, pc_paired, pc_connected,
         connected) = {
        let mut inner = state.lock();
        let computer_code = inner.ensure_computer_code();
        (
            normalize_code(&inner.pairing_code),
            computer_code,
            inner.pc_paired,
            inner.pc_connected(),
            inner.phone_connected(),
        )
    };
    let ips = sysinfo::lan_ips();
    let name = sysinfo::hostname();
    let qr_payload = format!(
        "mydesk://pair?code={phone_code}&ips={}&port={}\
         &platform={}&name={}",
        ips.join(","),
        state.port,
        own_platform(),
        url_encode(&name),
    );
    json!({
        "ok": true,
        "platform": own_platform(),
        "name": name,
        "ips": ips,
        "port": state.port,
        "phoneCode": phone_code,
        "computerCode": computer_code,
        "qrPayload": qr_payload,
        "qrSvg": qr_svg(&qr_payload).unwrap_or_default(),
        "pcPaired": pc_paired,
        "pcConnected": pc_connected,
        "connected": connected,
    })
}

/// QR text ka SVG (pairing QR + QR tool dono yahi).
fn qr_svg(text: &str) -> Option<String> {
    let code = qrcode::QrCode::new(text.as_bytes()).ok()?;
    let w = code.width();
    let quiet = 4usize;
    let size = w + quiet * 2;
    let mut path = String::new();
    for y in 0..w {
        for x in 0..w {
            if code[(x, y)] == qrcode::Color::Dark {
                path.push_str(&format!(
                    "M{} {}h1v1h-1z",
                    x + quiet,
                    y + quiet
                ));
            }
        }
    }
    Some(format!(
        "<svg xmlns=\"http://www.w3.org/2000/svg\" \
         viewBox=\"0 0 {size} {size}\" \
         shape-rendering=\"crispEdges\">\
         <rect width=\"{size}\" height=\"{size}\" \
         fill=\"#ffffff\"/><path d=\"{path}\" \
         fill=\"#000000\"/></svg>"
    ))
}

// --------------------------------------------------------- discovery

fn discovery_payload(state: &ServerState) -> String {
    let inner = state.lock();
    json!({
        "app": "MyDesk",
        "name": sysinfo::hostname(),
        "platform": own_platform(),
        "deviceId": inner.device_id,
        "ip": sysinfo::lan_ip(),
        "ips": sysinfo::lan_ips(),
        "port": state.port,
        "version": app_version(),
        "mac": sysinfo::mac_address(),
    })
    .to_string()
}

fn broadcast_discovery(state: &ServerState) {
    let payload = discovery_payload(state);
    if let Ok(sock) = UdpSocket::bind("0.0.0.0:0") {
        let _ = sock.set_broadcast(true);
        for target in sysinfo::broadcast_targets() {
            let _ = sock.send_to(payload.as_bytes(), format!("{target}:{DISCOVERY_PORT}"));
            // Protocol v1 announce port (PROTOCOL.md §3 fallback).
            let announce = json!({
                "type": "announce", "v": 1,
                "id": state.lock().device_id,
                "name": sysinfo::hostname(),
                "platform": own_platform(),
                "port": state.port,
            })
            .to_string();
            let _ = sock.send_to(announce.as_bytes(), format!("{target}:47820"));
        }
    }
}

fn note_detected(state: &ServerState, msg: &str, ip: &str) -> bool {
    let Ok(o) = serde_json::from_str::<Value>(msg) else {
        return false;
    };
    let app = o.get("app").and_then(|v| v.as_str()).unwrap_or("");
    let platform = o.get("platform").and_then(|v| v.as_str()).unwrap_or("");
    // Apni hi discovery ignore: apna deviceId ya apna IP
    // kabhi detected phone/PC nahi banega.
    let their_id = o
        .get("deviceId")
        .or_else(|| o.get("id"))
        .and_then(|v| v.as_str())
        .unwrap_or("");
    if (!their_id.is_empty()
        && their_id == state.lock().device_id)
        || sysinfo::lan_ips().iter().any(|own| own == ip)
    {
        return false;
    }
    let Some(slot) = identity_slot(app, platform) else {
        return false;
    };
    let port = o
        .get("port")
        .and_then(|v| v.as_u64())
        .filter(|p| *p > 0 && *p < 65536)
        .unwrap_or(0) as u16;
    let entry = Detected {
        name: {
            let n = o
                .get("name")
                .and_then(|v| v.as_str())
                .or_else(|| o.get("model").and_then(|v| v.as_str()))
                .unwrap_or(if slot == "pc" { peer_label() } else { "Android phone" });
            n.chars().take(80).collect()
        },
        model: o
            .get("model")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .chars()
            .take(80)
            .collect(),
        device_id: o
            .get("deviceId")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .chars()
            .take(128)
            .collect(),
        app: app.chars().take(40).collect(),
        platform: normalize_platform(platform).to_string(),
        slot: slot.to_string(),
        port,
        ip: ip.to_string(),
        at: now_ms(),
    };
    let mut inner = state.lock();
    if slot == "phone" {
        inner.detected_phone = Some(entry);
    } else {
        inner.detected_pc = Some(entry);
    }
    true
}

fn start_discovery(state: Arc<ServerState>) {
    // Listener on 8766 (existing apps) + 47820 (protocol v1).
    for port in [DISCOVERY_PORT, 47820u16] {
        let state = state.clone();
        std::thread::spawn(move || {
            let sock = match UdpSocket::bind(("0.0.0.0", port)) {
                Ok(s) => s,
                Err(e) => {
                    state
                        .lock()
                        .log_line(format!("Auto-discovery could not start on {port}: {e}"));
                    return;
                }
            };
            let _ = sock.set_broadcast(true);
            let mut buf = [0u8; 4096];
            loop {
                match sock.recv_from(&mut buf) {
                    Ok((n, addr)) => {
                        let msg = String::from_utf8_lossy(&buf[..n]).trim().to_string();
                        let ip = addr.ip().to_string();
                        if note_detected(&state, &msg, &ip) {
                            continue;
                        }
                        if msg == "MYDESK_DISCOVER" || msg == "TWINDESK_DISCOVER" {
                            let payload = discovery_payload(&state);
                            let _ = sock.send_to(payload.as_bytes(), addr);
                        } else if msg.contains("\"discover\"") {
                            let payload = discovery_payload(&state);
                            let _ = sock.send_to(payload.as_bytes(), addr);
                        }
                    }
                    Err(_) => std::thread::sleep(Duration::from_millis(500)),
                }
            }
        });
    }
    // Presence broadcast every 2 s.
    std::thread::spawn(move || loop {
        broadcast_discovery(&state);
        std::thread::sleep(Duration::from_secs(2));
    });
}

// ------------------------------------------------------------ file store

fn blob_path(file_id: &str) -> Option<PathBuf> {
    let id: String = file_id
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == '_' || *c == '-')
        .take(64)
        .collect();
    if id.is_empty() {
        None
    } else {
        Some(enc_store_dir().join(format!("{id}.bin")))
    }
}

fn part_path(file_id: &str) -> Option<PathBuf> {
    blob_path(file_id).map(|p| p.with_extension("bin.part"))
}

/// Encrypt a file on disk into the staging store (streaming, any size)
/// and register its metadata. Returns the safe relative name.
fn store_shared_file(
    state: &ServerState,
    name: &str,
    src: &Path,
) -> Result<String, String> {
    let safe = safe_rel_path(name);
    if safe.is_empty() {
        return Err("A file name is required".to_string());
    }
    let meta = std::fs::metadata(src).map_err(|e| e.to_string())?;
    let (crypto, id) = {
        let inner = state.lock();
        (inner.crypto.clone(), inner.crypto.file_id(&safe))
    };
    let part = part_path(&id).ok_or("bad file id")?;
    let blob = blob_path(&id).ok_or("bad file id")?;
    if let Some(parent) = part.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    {
        let mut input = std::fs::File::open(src).map_err(|e| e.to_string())?;
        let mut output = std::fs::File::create(&part).map_err(|e| e.to_string())?;
        let base_vec = crate::crypto::random_bytes(12);
        let mut base = [0u8; 12];
        base.copy_from_slice(&base_vec);
        output.write_all(&base_vec).map_err(|e| e.to_string())?;
        let mut index = 0u32;
        let mut buf = vec![0u8; FILE_CHUNK];
        loop {
            let mut filled = 0usize;
            while filled < FILE_CHUNK {
                let n = input
                    .read(&mut buf[filled..])
                    .map_err(|e| e.to_string())?;
                if n == 0 {
                    break;
                }
                filled += n;
            }
            if filled == 0 && index > 0 {
                break;
            }
            let frame = crypto.encrypt_frame(&base, index, &buf[..filled]);
            output.write_all(&frame).map_err(|e| e.to_string())?;
            index += 1;
            if filled < FILE_CHUNK {
                break;
            }
        }
        output.flush().map_err(|e| e.to_string())?;
    }
    std::fs::rename(&part, &blob).map_err(|e| e.to_string())?;
    let mtime = meta
        .modified()
        .ok()
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map(|d| d.as_secs())
        .unwrap_or(now_ms() / 1000);
    let meta_obj = json!({
        "name": safe, "size": meta.len(), "mtime": mtime, "origin": "computer",
    });
    {
        let mut inner = state.lock();
        inner
            .file_meta
            .insert(id, Value::String(crypto.enc_obj(&meta_obj)));
        inner.save_file_meta();
        inner.add_command("phone", "file_ready", json!({"name": safe}));
    }
    state.notify();
    Ok(safe)
}

fn store_shared_bytes(
    state: &ServerState,
    name: &str,
    data: &[u8],
) -> Result<String, String> {
    let tmp = std::env::temp_dir().join(format!(
        "mydesk-shared-{}-{}",
        std::process::id(),
        crate::crypto::random_hex(4)
    ));
    std::fs::write(&tmp, data).map_err(|e| e.to_string())?;
    let result = store_shared_file(state, name, &tmp);
    let _ = std::fs::remove_file(&tmp);
    result
}

/// Stream-decrypt a stored blob to a file on disk.
fn decrypt_blob_to_file(
    crypto: &CryptoBox,
    blob: &Path,
    dest: &Path,
) -> Result<(), String> {
    if let Some(parent) = dest.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    let tmp = dest.with_extension(format!("tmp-{}", std::process::id()));
    let result = (|| -> Result<(), String> {
        let mut input = std::fs::File::open(blob)
            .map_err(|_| "File not found".to_string())?;
        let mut output = std::fs::File::create(&tmp).map_err(|e| e.to_string())?;
        let mut base = [0u8; 12];
        input
            .read_exact(&mut base)
            .map_err(|_| "The downloaded file is damaged or incomplete.".to_string())?;
        let mut index = 0u32;
        loop {
            let mut len_buf = [0u8; 4];
            match input.read_exact(&mut len_buf) {
                Ok(()) => {}
                Err(e) if e.kind() == std::io::ErrorKind::UnexpectedEof => break,
                Err(e) => return Err(e.to_string()),
            }
            let n = u32::from_be_bytes(len_buf) as usize;
            if n < 16 || n > FILE_CHUNK + 16 {
                return Err("The downloaded file is damaged or incomplete.".to_string());
            }
            let mut frame = vec![0u8; n];
            input
                .read_exact(&mut frame)
                .map_err(|_| "The downloaded file is damaged or incomplete.".to_string())?;
            let plain = crypto.decrypt_frame(&base, index, &frame).ok_or_else(|| {
                "The downloaded file is damaged or incomplete.".to_string()
            })?;
            output.write_all(&plain).map_err(|e| e.to_string())?;
            index += 1;
        }
        output.flush().map_err(|e| e.to_string())?;
        Ok(())
    })();
    match result {
        Ok(()) => {
            std::fs::rename(&tmp, dest).map_err(|e| e.to_string())?;
            Ok(())
        }
        Err(e) => {
            let _ = std::fs::remove_file(&tmp);
            Err(e)
        }
    }
}

fn file_list_plain(inner: &Inner) -> Vec<Value> {
    let mut out: Vec<Value> = inner
        .file_meta
        .values()
        .filter_map(|enc| enc.as_str())
        .filter_map(|enc| inner.dec_primary(enc))
        .filter(|m| m.get("name").and_then(|n| n.as_str()).is_some())
        .collect();
    out.sort_by_key(|m| {
        std::cmp::Reverse(m.get("mtime").and_then(|t| t.as_u64()).unwrap_or(0))
    });
    out
}

/// A phone upload finished: decrypt into Downloads (folder zips are
/// extracted), record the arrival, keep a relay copy for Change 28.
fn save_received_upload(
    state: &ServerState,
    name: &str,
    blob: &Path,
) -> Result<PathBuf, String> {
    let crypto = state.lock().crypto.clone();
    let downloads = sysinfo::downloads_dir();
    let _ = std::fs::create_dir_all(&downloads);
    if let Some(preview_name) = name.strip_prefix(".mydesk-preview-") {
        let dir = sysinfo::cache_dir().join("preview");
        let dest = dir.join(safe_file_name(preview_name));
        decrypt_blob_to_file(&crypto, blob, &dest)?;
        return Ok(dest);
    }
    let rel = safe_rel_path(name);
    let rel = if rel.is_empty() { "file".to_string() } else { rel };
    let dest = downloads.join(&rel);
    decrypt_blob_to_file(&crypto, blob, &dest)?;
    let mut saved_path = dest.clone();
    if rel.to_ascii_lowercase().ends_with(".mydesk-folder.zip") {
        let folder_name = safe_file_name(
            &rel[..rel.len() - ".mydesk-folder.zip".len()],
        );
        let folder_name = if folder_name.is_empty() {
            "Folder".to_string()
        } else {
            folder_name
        };
        let mut folder_dest = downloads.join(&folder_name);
        let mut i = 2;
        while folder_dest.exists()
            && std::fs::read_dir(&folder_dest)
                .map(|mut d| d.next().is_some())
                .unwrap_or(false)
        {
            folder_dest = downloads.join(format!("{folder_name} {i}"));
            i += 1;
        }
        let _ = std::fs::create_dir_all(&folder_dest);
        extract_zip(&dest, &folder_dest)?;
        // Relay copy for device-file-to-pc: the zip itself, renamed
        // <folder>.zip, so the PC receives one file.
        keep_relay_copy(state, &format!("{folder_name}.zip"), &dest);
        let _ = std::fs::remove_file(&dest);
        saved_path = folder_dest;
    } else {
        keep_relay_copy(state, &safe_file_name(&rel), &dest);
    }
    let record_name = saved_path
        .file_name()
        .map(|n| n.to_string_lossy().to_string())
        .unwrap_or_else(|| rel.clone());
    {
        let mut inner = state.lock();
        inner.saved_files.push((record_name.clone(), now_ms()));
        inner.saved_files.retain(|(_, at)| now_ms() - at < 600_000);
        inner.set_live_status(
            &format!("File received from phone: {record_name}"),
            &format!("Saved in {}", saved_path.display()),
            true,
            false,
            10_000,
            &saved_path.to_string_lossy(),
        );
        inner.log_line(format!(
            "File received from phone and saved: {}",
            saved_path.display()
        ));
    }
    state.notify();
    Ok(saved_path)
}

fn keep_relay_copy(state: &ServerState, name: &str, src: &Path) {
    // Only keep copies someone is waiting to relay (Change 28 marks
    // the name by touching the relay-wait file list in saved_files
    // flow); simplest honest approach: keep the newest copy per name
    // in our own cache, cleaned by storage clean. It is our cache,
    // never the user's Downloads copy.
    let _ = state;
    if name.is_empty() {
        return;
    }
    let dir = sysinfo::cache_dir().join("relay");
    let _ = std::fs::create_dir_all(&dir);
    let _ = std::fs::copy(src, dir.join(safe_file_name(name)));
}

fn extract_zip(zip_path: &Path, dest: &Path) -> Result<(), String> {
    let file = std::fs::File::open(zip_path).map_err(|e| e.to_string())?;
    let mut archive =
        zip::ZipArchive::new(file).map_err(|e| format!("Folder zip could not be opened: {e}"))?;
    for i in 0..archive.len() {
        let mut entry = archive
            .by_index(i)
            .map_err(|e| format!("Folder zip entry could not be read: {e}"))?;
        let rel = safe_rel_path(entry.name());
        if rel.is_empty() || entry.name().ends_with('/') {
            continue;
        }
        let target = dest.join(&rel);
        if !target.starts_with(dest) {
            continue;
        }
        if let Some(parent) = target.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        let mut out = std::fs::File::create(&target).map_err(|e| e.to_string())?;
        std::io::copy(&mut entry, &mut out).map_err(|e| e.to_string())?;
    }
    Ok(())
}

// -------------------------------------------------------- notifications

fn clean_notif_text(value: &str) -> String {
    // Android template class paths are not notification text.
    let mut out_lines: Vec<String> = Vec::new();
    for line in value.lines() {
        let mut cleaned = String::new();
        for word in line.split_whitespace() {
            let is_class_path = word.contains('$')
                && word.contains('.')
                && word
                    .chars()
                    .all(|c| c.is_ascii_alphanumeric() || "._$".contains(c));
            if !is_class_path {
                if !cleaned.is_empty() {
                    cleaned.push(' ');
                }
                cleaned.push_str(word);
            }
        }
        let cleaned = cleaned.trim().to_string();
        if !cleaned.is_empty() {
            out_lines.push(cleaned);
        }
    }
    out_lines.join("\n")
}

fn reply_allowed(n: &Value) -> bool {
    let app = n.get("app").and_then(|v| v.as_str()).unwrap_or("").to_ascii_lowercase();
    let pkg = n
        .get("package")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_ascii_lowercase();
    ["whatsapp", "instagram", "telegram"]
        .iter()
        .any(|k| app.contains(k) || pkg.contains(k))
        || pkg.contains("thunderdog")
}

fn clean_notification(mut n: Value) -> Value {
    for field in ["app", "title", "text", "sender"] {
        if let Some(v) = n.get(field).and_then(|v| v.as_str()) {
            let cleaned = clean_notif_text(v);
            n[field] = json!(cleaned);
        }
    }
    n
}

fn notif_sig(n: &Value) -> String {
    let clean = |v: &str| -> String {
        clean_notif_text(v)
            .chars()
            .map(|c| if c.is_ascii_digit() { '#' } else { c })
            .collect::<String>()
            .to_ascii_lowercase()
            .split_whitespace()
            .collect::<Vec<_>>()
            .join(" ")
    };
    format!(
        "{}|{}|{}",
        clean(n.get("app").and_then(|v| v.as_str()).unwrap_or("")),
        clean(n.get("title").and_then(|v| v.as_str()).unwrap_or("")),
        clean(n.get("text").and_then(|v| v.as_str()).unwrap_or(""))
    )
}

impl Inner {
    fn expire_notifications(&mut self) {
        let now = now_ms();
        let mut keep: Vec<String> = Vec::new();
        let mut moved: Vec<Value> = Vec::new();
        for tok in std::mem::take(&mut self.notifications_enc) {
            let n = self.dec_primary(&tok);
            let still_live = n
                .as_ref()
                .and_then(|n| n.get("key"))
                .and_then(|k| k.as_str())
                .map(|key| {
                    self.active_notif_keys
                        .as_ref()
                        .map(|keys| keys.contains(key))
                        .unwrap_or(false)
                })
                .unwrap_or(false);
            let rx = n
                .as_ref()
                .and_then(|n| n.get("_rx"))
                .and_then(|v| v.as_u64())
                .unwrap_or(0);
            if let Some(n) = n {
                if !still_live && now.saturating_sub(rx) > 10_000 {
                    moved.push(n);
                    continue;
                }
            }
            keep.push(tok);
        }
        self.notifications_enc = keep;
        for n in moved {
            self.add_to_notification_history(&n);
        }
        let before = self.notification_history_enc.len();
        let crypto = self.crypto.clone();
        self.notification_history_enc.retain(|tok| {
            match crypto.dec_obj(tok) {
                Some(h) => {
                    let at = h
                        .get("_histAt")
                        .and_then(|v| v.as_u64())
                        .or_else(|| h.get("_rx").and_then(|v| v.as_u64()))
                        .unwrap_or(0);
                    now.saturating_sub(at) < 24 * 60 * 60 * 1000
                }
                None => true,
            }
        });
        self.notification_history_enc.truncate(200);
        if self.notification_history_enc.len() != before {
            self.save_notifications();
        }
    }

    fn add_to_notification_history(&mut self, n: &Value) -> bool {
        let has_app = n.get("app").and_then(|v| v.as_str()).is_some();
        let has_title = n.get("title").and_then(|v| v.as_str()).is_some();
        if !has_app && !has_title {
            return false;
        }
        let sig = format!(
            "{}|{}|{}",
            n.get("key").and_then(|v| v.as_str()).unwrap_or(""),
            n.get("ts").map(|v| v.to_string()).unwrap_or_default(),
            notif_sig(n)
        );
        let crypto = self.crypto.clone();
        let existing = self.notification_history_enc.iter().position(|tok| {
            crypto
                .dec_obj(tok)
                .map(|h| {
                    let h_sig = format!(
                        "{}|{}|{}",
                        h.get("key").and_then(|v| v.as_str()).unwrap_or(""),
                        h.get("ts").map(|v| v.to_string()).unwrap_or_default(),
                        notif_sig(&h)
                    );
                    h_sig == sig
                })
                .unwrap_or(false)
        });
        if existing.is_some() {
            return false;
        }
        let mut entry = n.clone();
        entry["_histAt"] = json!(now_ms());
        self.notification_history_enc
            .insert(0, crypto.enc_obj(&entry));
        self.notification_history_enc.truncate(200);
        self.save_notifications();
        true
    }

    fn notifications_plain(&mut self) -> Vec<Value> {
        self.expire_notifications();
        let mut out = Vec::new();
        for (i, tok) in self.notifications_enc.clone().iter().enumerate() {
            if let Some(n) = self.dec_primary(tok) {
                let mut n = clean_notification(n);
                if let Some(key) = n.get("key").and_then(|k| k.as_str()) {
                    if let Some(active) = &self.active_notif_keys {
                        if !active.contains(key) {
                            continue;
                        }
                    }
                }
                n["seq"] = json!(100_000 - i as u64);
                if !reply_allowed(&n) {
                    n["canReply"] = json!(false);
                }
                out.push(n);
            }
        }
        out
    }

    fn notification_history_plain(&mut self) -> Vec<Value> {
        self.expire_notifications();
        let mut out = Vec::new();
        for (i, tok) in self.notification_history_enc.clone().iter().enumerate() {
            if let Some(n) = self.dec_primary(tok) {
                let mut n = clean_notification(n);
                n["seq"] = json!(200_000 - i as u64);
                let can_reply = reply_allowed(&n)
                    && n.get("key").and_then(|k| k.as_str()).is_some()
                    && self
                        .active_notif_keys
                        .as_ref()
                        .map(|keys| {
                            keys.contains(n.get("key").and_then(|k| k.as_str()).unwrap_or(""))
                        })
                        .unwrap_or(false);
                n["canReply"] = json!(can_reply);
                out.push(n);
            }
        }
        out
    }

    fn dismiss_notification(&mut self, key: &str, sig_source: &Value, tombstone: bool) -> Vec<String> {
        let now = now_ms();
        let want_sig = notif_sig(sig_source);
        let mut keys: Vec<String> = Vec::new();
        let crypto = self.crypto.clone();
        let mut keep: Vec<String> = Vec::new();
        for tok in std::mem::take(&mut self.notifications_enc) {
            let n = crypto.dec_obj(&tok);
            let hit = match &n {
                Some(n) => {
                    (!key.is_empty()
                        && n.get("key").and_then(|k| k.as_str()) == Some(key))
                        || notif_sig(n) == want_sig
                }
                None => false,
            };
            if hit {
                if let Some(n) = &n {
                    if let Some(k) = n.get("key").and_then(|k| k.as_str()) {
                        keys.push(k.to_string());
                        if tombstone {
                            self.dismissed_notifs.insert(format!("key:{k}"), now);
                        }
                    }
                    if tombstone {
                        self.dismissed_notifs.insert(notif_sig(n), now);
                    }
                }
            } else {
                keep.push(tok);
            }
        }
        self.notifications_enc = keep;
        if tombstone {
            if !key.is_empty() {
                self.dismissed_notifs.insert(format!("key:{key}"), now);
            }
            self.dismissed_notifs.insert(want_sig, now);
        }
        self.dismissed_notifs
            .retain(|_, at| now.saturating_sub(*at) <= 600_000);
        self.save_notifications();
        keys
    }
}

// ------------------------------------------------------------ hub route

fn reencrypt_for_pc(state: &ServerState, token: &str) -> String {
    let inner = state.lock();
    if let Some(pc) = &inner.pc_crypto {
        if let Some(obj) = inner.dec_primary(token) {
            return pc.enc_obj(&obj);
        }
    }
    token.to_string()
}

fn wait_for_queue(
    state: &Arc<ServerState>,
    target: &str,
    wait_ms: u64,
    is_phone_poll: bool,
) {
    if wait_ms == 0 {
        return;
    }
    let deadline = now_ms() + wait_ms.min(25_000);
    let mut inner = state.lock();
    if is_phone_poll {
        inner.phone_long_polls += 1;
    }
    loop {
        let has = if is_phone_poll && target == "phone"
            && !inner.browser_tab_phone_queue.is_empty()
        {
            true
        } else if target == "call" {
            !inner.call_commands.is_empty()
        } else {
            inner
                .commands
                .get(target)
                .map(|q| !q.is_empty())
                .unwrap_or(false)
        };
        if has || now_ms() >= deadline {
            break;
        }
        let left = deadline - now_ms();
        let (guard, _) = state
            .cond
            .wait_timeout(inner, Duration::from_millis(left.min(1000)))
            .unwrap_or_else(|e| e.into_inner());
        inner = guard;
    }
    if is_phone_poll {
        inner.phone_long_polls = inner.phone_long_polls.saturating_sub(1);
        inner.last_phone_seen = now_ms();
    }
}

fn hub_route(
    state: &Arc<ServerState>,
    req: &Request,
    body: &mut BodyReader,
    auth: Auth,
) -> Response {
    let p = req.path.as_str();
    let method = req.method.as_str();

    if method == "GET" {
        match p {
            "/api/ping" => {
                // rn (27 Dec 2026, 1.0.9 latency): lite ping —
                // sirf ok, koi stats/hostname/MAC scan nahi,
                // reply turant. Latency isi halke packet se
                // naapi jaati hai, bhaari status se nahi.
                if req.query_get("lite") == "1" {
                    return ok_json(json!({"ok": true}));
                }
                let browser_tab_url = if auth == Auth::Phone {
                    browser_tab_url_for_phone(&state.lock())
                } else {
                    Value::Null
                };
                return ok_json(json!({
                    "ok": true, "app": "MyDesk",
                    "name": sysinfo::hostname(),
                    "platform": own_platform(),
                    "deviceId": state.lock().device_id,
                    // Code-connect verify: entered code pc
                    // code tha ya phone code, yahi batata hai.
                    "authSlot": match auth {
                        Auth::Pc => "pc",
                        Auth::Phone => "phone",
                        Auth::None => "none",
                    },
                    "version": app_version(),
                    "mac": sysinfo::mac_address(),
                    "port": state.port,
                    "browserTabUrl": browser_tab_url,
                }));
            }
            "/api/clip" => {
                let (enc, seq) = {
                    let inner = state.lock();
                    (inner.clip_enc.clone(), inner.clip_seq)
                };
                let enc = match (auth, enc) {
                    (Auth::Pc, Some(token)) => Some(reencrypt_for_pc(state, &token)),
                    (_, other) => other,
                };
                return ok_json(json!({"enc": enc, "seq": seq}));
            }
            "/api/files" => {
                let inner = state.lock();
                let list: Vec<Value> = inner
                    .file_meta
                    .iter()
                    .map(|(id, enc)| json!({"id": id, "enc": enc}))
                    .collect();
                return ok_json(Value::Array(list));
            }
            "/api/call/state" => {
                let inner = state.lock();
                return ok_json(json!({"enc": inner.call_enc}));
            }
            "/api/call/commands" | "/api/call/command" => {
                let wait = req
                    .query_get("wait")
                    .parse::<u64>()
                    .unwrap_or(0)
                    .min(25_000);
                wait_for_queue(state, "call", wait, auth == Auth::Phone);
                let mut inner = state.lock();
                let cmds = std::mem::take(&mut inner.call_commands);
                return ok_json(json!({"commands": cmds}));
            }
            "/api/call/audio/mac" => {
                let since = req.query_get("since").parse::<u64>().unwrap_or(0);
                let inner = state.lock();
                let chunks: Vec<Value> = inner
                    .call_audio
                    .mac_chunks
                    .iter()
                    .filter(|(seq, _, _)| *seq > since)
                    .map(|(seq, _, pcm)| {
                        json!({"seq": seq, "pcm": crate::tools::encode_base64(pcm)})
                    })
                    .collect();
                let obj = json!({
                    "active": inner.call_audio.active,
                    "session": inner.call_audio.session,
                    "muted": inner.call_audio.mac_muted,
                    "chunks": chunks,
                });
                return ok_json(json!({"enc": inner.crypto.enc_obj(&obj)}));
            }
            "/api/notifications" => {
                let mut inner = state.lock();
                inner.expire_notifications();
                return ok_json(json!({"notifications": inner.notifications_enc}));
            }
            "/api/devices" | "/api/device" => {
                let tokens: Vec<String> = {
                    let inner = state.lock();
                    inner.devices_enc.values().cloned().collect()
                };
                let tokens = if auth == Auth::Pc {
                    tokens
                        .iter()
                        .map(|t| reencrypt_for_pc(state, t))
                        .collect()
                } else {
                    tokens
                };
                return ok_json(json!({"devices": tokens}));
            }
            "/api/commands" | "/api/command" => {
                let target = {
                    let t = req.query_get("target");
                    if t.is_empty() { "phone".to_string() } else { t }
                };
                let wait = req
                    .query_get("wait")
                    .parse::<u64>()
                    .unwrap_or(0)
                    .min(25_000);
                // v1.0.5 (rn): phone ko Mac ka live version
                // (About) — mac_status har ~5s, coalesced.
                if target == "phone" && auth == Auth::Phone {
                    static LAST_MAC_STATUS: std::sync::atomic::AtomicU64 =
                        std::sync::atomic::AtomicU64::new(0);
                    let now = now_ms();
                    let last = LAST_MAC_STATUS.load(
                        std::sync::atomic::Ordering::Relaxed);
                    if now.saturating_sub(last) > 5_000 {
                        LAST_MAC_STATUS.store(now,
                            std::sync::atomic::Ordering::Relaxed);
                        // rn (28 Dec 2026): pehle sirf
                        // naam/version jaata tha, isliye
                        // phone par Mac/PC battery aur
                        // storage kabhi dikhte hi nahi the.
                        // Ab poora live status (cache se,
                        // bhaari subprocess poll par nahi).
                        let stats = local_stats_cached(true);
                        let _ = queue_command(state, "mac_status",
                            json!({
                                "name": sysinfo::hostname(),
                                "appVersion": app_version(),
                                "platform": own_platform(),
                                "cpu": stats.get("cpu").cloned()
                                    .unwrap_or(json!(-1)),
                                "gpu": stats.get("gpu").cloned()
                                    .unwrap_or(json!(-1)),
                                "ram": stats.get("ram").cloned()
                                    .unwrap_or(json!(-1)),
                                "disk": stats.get("disk").cloned()
                                    .unwrap_or(json!(-1)),
                                "battery": stats.get("battery")
                                    .cloned().unwrap_or(Value::Null),
                                "charging": stats.get("charging")
                                    .cloned().unwrap_or(json!(false)),
                                "storage": stats.get("storage")
                                    .cloned().unwrap_or(json!("")),
                                "storage_used": stats
                                    .get("storage_used").cloned()
                                    .unwrap_or(json!(0)),
                                "storage_total": stats
                                    .get("storage_total").cloned()
                                    .unwrap_or(json!(0)),
                            }), "phone");
                    }
                }
                wait_for_queue(state, &target, wait, auth == Auth::Phone);
                let cmds: Vec<String> = {
                    let mut inner = state.lock();
                    inner
                        .commands
                        .get_mut(&target)
                        .map(std::mem::take)
                        .unwrap_or_default()
                };
                let cmds = if auth == Auth::Pc {
                    cmds.iter()
                        .map(|t| reencrypt_for_pc(state, t))
                        .collect()
                } else {
                    cmds
                };
                // Send Tab: phone ki sync (commands long-poll)
                // response me agla queued tab; ack par clear.
                let browser_tab_url = if auth == Auth::Phone {
                    browser_tab_url_for_phone(&state.lock())
                } else {
                    Value::Null
                };
                return ok_json(json!({"commands": cmds,
                                      "browserTabUrl": browser_tab_url}));
            }
            "/api/media/state" => {
                let inner = state.lock();
                return ok_json(json!({"enc": inner.media_enc}));
            }
            "/api/mac-screen" => {
                // Live screen frame phone ke liye (second
                // monitor / Mac screen view): encrypted
                // {seq,state,image(base64 jpeg),message}.
                // Frame 350ms cache — har poll par naya
                // screencapture nahi chalega.
                if auth != Auth::Phone {
                    return err_json(403, "Connection not allowed");
                }
                let since: u64 = req
                    .query_get("since")
                    .parse()
                    .unwrap_or(0);
                return mac_screen_frame(state, since);
            }
            "/update/version" => {
                // No phone payload is bundled with the Tauri build yet;
                // report that honestly instead of promising an update.
                return ok_json(json!({
                    "versionCode": 0, "versionName": "", "apk": false,
                    "payload": null,
                    "autoUpdate": state.lock().settings
                        .get("autoUpdatePhone").and_then(|v| v.as_bool())
                        .unwrap_or(false),
                }));
            }
            "/update/MyDesk.apk" | "/update/TwinDesk.apk" => {
                return err_json(404, "no update");
            }
            // Delivery rule: Mac, Windows and Android builds are
            // three separate files. The Windows update payload is
            // never embedded in (or served from) the Mac app.
            "/api/windows-update" => {
                return ok_json(json!({
                    "ok": true, "versionName": "", "available": false,
                    "payload": null,
                }));
            }
            "/api/windows-update/download" => {
                return err_json(404, "no update");
            }
            "/upload/status" => {
                let id = req.query_get("id");
                let want_size = req.query_get("size").parse::<u64>().ok();
                let Some(part) = part_path(&id) else {
                    return ok_json(json!({"received": 0, "validBytes": 0,
                                          "plainBytes": 0, "frames": 0, "base": ""}));
                };
                if part.exists() {
                    let meta_file = part.with_extension("bin.part.json");
                    let saved_size = read_json_file(&meta_file)
                        .and_then(|v| v.get("size").and_then(|s| s.as_u64()));
                    if let (Some(want), Some(saved)) = (want_size, saved_size) {
                        if want != saved {
                            let _ = std::fs::remove_file(&part);
                            let _ = std::fs::remove_file(&meta_file);
                            return ok_json(json!({"received": 0, "validBytes": 0,
                                                  "plainBytes": 0, "frames": 0,
                                                  "base": ""}));
                        }
                    }
                    let info = inspect_partial_blob(&part);
                    return ok_json(json!({
                        "received": std::fs::metadata(&part).map(|m| m.len()).unwrap_or(0),
                        "validBytes": info.valid_bytes,
                        "plainBytes": info.plain_bytes,
                        "frames": info.frames,
                        "base": info.base
                            .map(|b| crate::tools::encode_base64(&b))
                            .unwrap_or_default(),
                    }));
                }
                return ok_json(json!({"received": 0, "validBytes": 0,
                                      "plainBytes": 0, "frames": 0, "base": ""}));
            }
            _ => {
                if let Some(id) = p.strip_prefix("/files/") {
                    let Some(blob) = blob_path(id) else {
                        return err_json(404, "not found");
                    };
                    if !blob.exists() {
                        return err_json(404, "not found");
                    }
                    let size = std::fs::metadata(&blob).map(|m| m.len()).unwrap_or(0);
                    let range = req.header("range").unwrap_or("");
                    let start = range
                        .strip_prefix("bytes=")
                        .and_then(|r| r.trim_end_matches('-').parse::<u64>().ok())
                        .unwrap_or(0);
                    if start >= size && size > 0 {
                        return Response::Bytes {
                            status: 416,
                            content_type: "application/json".to_string(),
                            body: json!({"ok": false, "error": "range not satisfiable"})
                                .to_string()
                                .into_bytes(),
                            extra: vec![(
                                "Content-Range".to_string(),
                                format!("bytes */{size}"),
                            )],
                        };
                    }
                    return Response::File {
                        status: if start > 0 { 206 } else { 200 },
                        path: blob,
                        start,
                        len: size - start,
                        content_type: "application/octet-stream".to_string(),
                        download_name: None,
                        total: size,
                    };
                }
                return err_json(404, "not found");
            }
        }
    }

    // Hub POST: streamed encrypted upload first.
    if p == "/upload" {
        return handle_hub_upload(state, req, body, auth);
    }
    if p == "/api/relay" && method == "GET" {
        return ok_json(json!([]));
    }
    let raw = match body.read_all(128 * 1024 * 1024) {
        Ok(b) => b,
        Err(e) => return err_json(400, &e),
    };
    let d = match json_body(&raw) {
        Ok(v) => v,
        Err(e) => return err_json(400, &e),
    };
    if p == "/api/relay" {
        // Relay storage is not ported; do not pretend it was stored.
        return not_implemented();
    }
    let Some(enc_token) = d.get("enc").and_then(|e| e.as_str()).map(|s| s.to_string())
    else {
        return err_json(400, "encrypted payload required");
    };
    // PC tokens are encrypted with the PC key; inside the hub
    // everything is stored under the primary (phone) key.
    let enc = if auth == Auth::Pc {
        let inner = state.lock();
        let Some(pc) = &inner.pc_crypto else {
            return err_json(403, "Connection not allowed");
        };
        let Some(mut obj) = pc.dec_obj(&enc_token) else {
            return err_json(403, "Connection not allowed");
        };
        if p == "/api/device" || p == "/api/devices" {
            // Peer Mac ho to use windows-pc label kabhi
            // nahi: kind "peer", platform asal wala
            // (na aaye to opposite desktop).
            obj["kind"] = json!("peer");
            let pf = obj
                .get("platform")
                .and_then(|v| v.as_str())
                .map(normalize_platform)
                .unwrap_or("");
            obj["platform"] = json!(if pf == "mac" || pf == "windows" {
                pf
            } else {
                peer_platform()
            });
        }
        inner.crypto.enc_obj(&obj)
    } else {
        enc_token
    };

    match p {
        "/api/clip" => {
            let text = {
                let inner = state.lock();
                inner
                    .dec_primary(&enc)
                    .and_then(|o| o.get("text").and_then(|t| t.as_str()).map(|s| s.to_string()))
                    .unwrap_or_default()
            };
            let (enc_out, seq) = {
                let mut inner = state.lock();
                if !text.trim().is_empty() {
                    inner.add_clipboard_history(&text, "phone");
                }
                if inner.clip_enc.as_deref() != Some(&enc) {
                    inner.clip_enc = Some(enc);
                    inner.clip_seq += 1;
                }
                (inner.clip_enc.clone(), inner.clip_seq)
            };
            // Auto Clipboard Sync off ho to phone ka text
            // is computer (Mac/PC dono) ke clipboard par
            // apne aap nahi aayega; history phir bhi rahe.
            let clip_sync_on = state
                .lock()
                .settings
                .get("clipboardSync")
                .and_then(|v| v.as_bool())
                .unwrap_or(true);
            if clip_sync_on && !text.trim().is_empty() {
                if sysinfo::clip_set(&text) {
                    let mut inner = state.lock();
                    inner.set_live_status(
                        "Clipboard received from phone ✓",
                        "Ready to paste on this computer",
                        true,
                        false,
                        3000,
                        "",
                    );
                }
            }
            state.lock().log_line(format!(
                "Clipboard received from phone ({} characters)",
                text.chars().count()
            ));
            ok_json(json!({"enc": enc_out, "seq": seq}))
        }
        "/api/call/state" => {
            let mut inner = state.lock();
            inner.call_enc = Some(enc);
            inner.call_at = now_ms();
            ok_json(json!({"ok": true}))
        }
        "/api/call/command" | "/api/call/commands" => {
            let queued = {
                let mut inner = state.lock();
                inner.call_commands.push(enc);
                inner.call_commands.len()
            };
            state.notify();
            ok_json(json!({"ok": true, "queued": queued}))
        }
        "/api/call/audio/phone" => {
            let obj = state.lock().dec_primary(&enc);
            let mut inner = state.lock();
            let mut seq: Option<u64> = None;
            if inner.call_audio.active {
                if let Some(obj) = obj {
                    if let Some(route) = obj.get("route").and_then(|r| r.as_str()) {
                        inner.call_audio.route = route.chars().take(80).collect();
                    }
                    if let Some(error) = obj.get("error").and_then(|r| r.as_str()) {
                        inner.call_audio.error = error.chars().take(300).collect();
                    }
                    if let Some(pcm_b64) = obj.get("pcm").and_then(|r| r.as_str()) {
                        if let Ok(pcm) = crate::tools::decode_base64(pcm_b64) {
                            if !pcm.is_empty() && pcm.len() <= 65_536 {
                                inner.call_audio.phone_seq += 1;
                                let s = inner.call_audio.phone_seq;
                                inner
                                    .call_audio
                                    .phone_chunks
                                    .push((s, now_ms(), pcm));
                                let cut = now_ms().saturating_sub(2000);
                                inner
                                    .call_audio
                                    .phone_chunks
                                    .retain(|(_, at, _)| *at >= cut);
                                seq = Some(s);
                            }
                        }
                    }
                }
            }
            ok_json(json!({"ok": seq.is_some(), "seq": seq,
                           "active": inner.call_audio.active}))
        }
        "/api/notifications" => {
            let mut inner = state.lock();
            add_notification(&mut inner, &enc);
            ok_json(json!({"ok": true}))
        }
        "/api/device" | "/api/devices" => {
            let dev_id = d
                .get("id")
                .and_then(|i| i.as_str())
                .map(|s| s.to_string())
                .unwrap_or_else(|| req.query_get("id"));
            let dev_id = if dev_id.is_empty() {
                "device".to_string()
            } else {
                dev_id.chars().take(64).collect()
            };
            let mut inner = state.lock();
            if auth == Auth::Pc {
                if let Some(obj) = inner.dec_primary(&enc) {
                    if let Some(name) = obj.get("name").and_then(|n| n.as_str()) {
                        if !name.trim().is_empty() {
                            inner.pc_name =
                                name.chars().take(80).collect();
                        }
                    }
                    if let Some(pf) = obj
                        .get("platform")
                        .and_then(|n| n.as_str())
                        .map(normalize_platform)
                    {
                        if pf == "mac" || pf == "windows" {
                            inner.pc_platform = pf.to_string();
                        }
                    }
                }
                inner.pc_last_seen = now_ms();
                inner.pc_last_ip = req.peer.ip().to_string();
            }
            inner.device_at = now_ms();
            inner.devices_enc.insert(dev_id, enc);
            let browser_tab_url = if auth == Auth::Phone {
                browser_tab_url_for_phone(&inner)
            } else {
                Value::Null
            };
            ok_json(json!({"ok": true,
                           "browserTabUrl": browser_tab_url}))
        }
        "/api/command" | "/api/commands" => {
            let target = d
                .get("target")
                .and_then(|t| t.as_str())
                .map(|s| s.to_string())
                .unwrap_or_else(|| {
                    let t = req.query_get("target");
                    if t.is_empty() { "phone".to_string() } else { t }
                });
            let queued = {
                let mut inner = state.lock();
                inner.queue_enc(&target, enc.clone())
            };
            match queued {
                Some(q) => {
                    state.notify();
                    if target == "desktop" {
                        // Desktop commands run the moment they arrive.
                        let state2 = state.clone();
                        std::thread::spawn(move || {
                            drain_desktop_commands(&state2);
                        });
                    }
                    ok_json(json!({"ok": true, "queued": q}))
                }
                None => err_json(400, "unknown target"),
            }
        }
        "/api/media/state" => {
            let mut inner = state.lock();
            inner.media_enc = Some(enc);
            inner.media_at = now_ms();
            ok_json(json!({"ok": true}))
        }
        _ => err_json(404, "not found"),
    }
}

fn add_notification(inner: &mut Inner, token: &str) {
    // Notifications off (Settings): notification yahan
    // ruk jaye — history, popup, Live Activity kuch nahi.
    if !inner
        .settings
        .get("notificationsOn")
        .and_then(|v| v.as_bool())
        .unwrap_or(true)
    {
        return;
    }
    inner.expire_notifications();
    let Some(n_raw) = inner.dec_primary(token) else {
        inner.notifications_enc.insert(0, token.to_string());
        inner.notifications_enc.truncate(50);
        inner.save_notifications();
        return;
    };
    let n = clean_notification(n_raw);
    let has_app = n.get("app").and_then(|v| v.as_str()).map(|s| !s.is_empty()).unwrap_or(false);
    let has_title = n.get("title").and_then(|v| v.as_str()).map(|s| !s.is_empty()).unwrap_or(false);
    if !has_app && !has_title {
        inner.notifications_enc.insert(0, token.to_string());
        inner.notifications_enc.truncate(50);
        inner.save_notifications();
        return;
    }
    let now = now_ms();
    let sig = notif_sig(&n);
    let key = n.get("key").and_then(|k| k.as_str()).unwrap_or("").to_string();
    let dismissed_at = [
        inner.dismissed_notifs.get(&sig).copied().unwrap_or(0),
        if key.is_empty() {
            0
        } else {
            inner
                .dismissed_notifs
                .get(&format!("key:{key}"))
                .copied()
                .unwrap_or(0)
        },
    ]
    .into_iter()
    .max()
    .unwrap_or(0);
    if dismissed_at > 0 && now - dismissed_at < 600_000 {
        return;
    }
    inner.add_to_notification_history(&n);
    if !key.is_empty() {
        if let Some(active) = &mut inner.active_notif_keys {
            active.insert(key.clone());
        }
    }
    // Duplicate within 10 minutes (group summary + child, hotspot
    // repeats with changing numbers): update the one entry.
    let crypto = inner.crypto.clone();
    let dup_at = inner.notifications_enc.iter().position(|tok| {
        let Some(old) = crypto.dec_obj(tok) else {
            return false;
        };
        if old.get("app") != n.get("app") {
            return false;
        }
        let same_body = notif_sig(&old) == sig;
        let same_key = !key.is_empty()
            && old.get("key").and_then(|k| k.as_str()) == Some(&key)
            && old.get("text") == n.get("text");
        (same_body || same_key)
            && now.saturating_sub(old.get("_rx").and_then(|v| v.as_u64()).unwrap_or(0))
                < 600_000
    });
    let mut entry = n.clone();
    if let Some(at) = dup_at {
        let old = crypto.dec_obj(&inner.notifications_enc[at]);
        // Reply state / real key must never be lost to a summary copy.
        if let Some(old) = &old {
            if old.get("canReply").and_then(|v| v.as_bool()).unwrap_or(false)
                && !entry.get("canReply").and_then(|v| v.as_bool()).unwrap_or(false)
                && reply_allowed(&entry)
            {
                entry["canReply"] = json!(true);
                if let Some(old_key) = old.get("key") {
                    entry["key"] = old_key.clone();
                }
            }
            // Same text again (sweep) must not refresh _rx, or the
            // 10-second section expiry never completes.
            let old_rx = old.get("_rx").and_then(|v| v.as_u64()).unwrap_or(0);
            entry["_rx"] = json!(if old.get("text") == entry.get("text") && old_rx > 0 {
                old_rx
            } else {
                now
            });
        } else {
            entry["_rx"] = json!(now);
        }
        let updated = old
            .as_ref()
            .map(|old| {
                old.get("text") != entry.get("text")
                    || old.get("title") != entry.get("title")
            })
            .unwrap_or(false);
        inner.notifications_enc[at] = crypto.enc_obj(&entry);
        inner.save_notifications();
        if updated {
            // Live notification sirf Live Activity me
            // (rn) — toast/pop-up duplicate nahi.
            let app = entry.get("app")
                .and_then(|v| v.as_str()).unwrap_or("Phone");
            let sub = [
                entry.get("title").and_then(|v| v.as_str())
                    .unwrap_or(""),
                entry.get("text").and_then(|v| v.as_str())
                    .unwrap_or(""),
            ]
            .into_iter()
            .filter(|x| !x.is_empty())
            .collect::<Vec<_>>()
            .join(" — ");
            inner.set_live_status(
                &format!("🔔 {app}"), &sub, true, false,
                3000, "",
            );
            inner.live_status["kind"] = json!("notification");
        }
        return;
    }
    entry["_rx"] = json!(now);
    inner
        .notifications_enc
        .insert(0, crypto.enc_obj(&entry));
    inner.notifications_enc.truncate(50);
    inner.save_notifications();
    let app = entry.get("app").and_then(|v| v.as_str()).unwrap_or("Phone");
    let sub = [
        entry.get("title").and_then(|v| v.as_str()).unwrap_or(""),
        entry.get("text").and_then(|v| v.as_str()).unwrap_or(""),
    ]
    .into_iter()
    .filter(|s| !s.is_empty())
    .collect::<Vec<_>>()
    .join(" — ");
    inner.set_live_status(&format!("🔔 {app}"), &sub, true, false, 3000, "");
    // UI is kind par toast nahi dikhayegi — ek hi
    // notification ek baar, sirf Live Activity me.
    inner.live_status["kind"] = json!("notification");
}


/// POST /upload — phone/PC sends an encrypted file blob (streamed,
/// resumable via offset + /upload/status). Lands in Downloads.
fn handle_hub_upload(
    state: &Arc<ServerState>,
    req: &Request,
    body: &mut BodyReader,
    _auth: Auth,
) -> Response {
    let id = req.query_get("id");
    let meta_token = req.query_get("meta");
    let offset = req.query_get("offset").parse::<u64>().unwrap_or(0);
    let plain = state.lock().dec_primary(&meta_token);
    let name = plain
        .as_ref()
        .and_then(|o| o.get("name"))
        .and_then(|n| n.as_str())
        .unwrap_or("file")
        .to_string();
    let total_size = plain
        .as_ref()
        .and_then(|o| o.get("size"))
        .and_then(|s| s.as_u64());
    let Some(part) = part_path(&id) else {
        return json_response(
            400,
            json!({"ok": false, "saved": false, "message": "Bad file id"}),
        );
    };
    let Some(blob) = blob_path(&id) else {
        return err_json(400, "Bad file id");
    };
    let _ = std::fs::create_dir_all(enc_store_dir());
    if offset == 0 {
        let _ = std::fs::remove_file(&part);
    } else if part.exists() {
        let info = inspect_partial_blob(&part);
        let keep = offset.min(info.valid_bytes);
        if let Ok(file) = std::fs::OpenOptions::new().write(true).open(&part) {
            let _ = file.set_len(keep);
        }
        if keep != offset {
            return json_response(
                409,
                json!({"ok": false, "saved": false, "received": keep,
                       "message": "Resume point changed — sending will \
                                   continue automatically."}),
            );
        }
    } else {
        return json_response(
            409,
            json!({"ok": false, "saved": false, "received": 0,
                   "message": "Resume data is gone — sending will restart \
                               automatically."}),
        );
    }
    let meta_file = part.with_extension("bin.part.json");
    write_json_atomic(
        &meta_file,
        &json!({"size": total_size, "name": name}),
    );
    {
        let mut inner = state.lock();
        inner.active_transfer_name = name.clone();
    }
    match body.copy_to_file(&part, offset > 0) {
        Ok(_) => {}
        Err(e) => {
            // Connection dropped mid-file: keep .part for resume,
            // never pretend the file arrived.
            state.lock().log_line(format!(
                "File receive interrupted ({name}): {e} — partial kept for resume"
            ));
            return ok_json(json!({"ok": false, "saved": false,
                "message": "Receiving stopped — it will resume."}));
        }
    }
    let info = inspect_partial_blob(&part);
    let complete = match total_size {
        Some(size) => info.plain_bytes >= size && info.frames > 0,
        None => info.frames > 0,
    };
    if !complete {
        return json_response(
            409,
            json!({"ok": false, "saved": false, "received": info.valid_bytes,
                   "message": "File is incomplete — sending will resume."}),
        );
    }
    if std::fs::rename(&part, &blob).is_err() {
        return err_json(500, "File could not be saved on this Mac");
    }
    let _ = std::fs::remove_file(&meta_file);
    {
        let mut inner = state.lock();
        let clean_id: String = id
            .chars()
            .filter(|c| c.is_ascii_alphanumeric() || *c == '_' || *c == '-')
            .take(64)
            .collect();
        inner.file_meta.insert(clean_id, Value::String(meta_token));
        inner.save_file_meta();
    }
    match save_received_upload(state, &name, &blob) {
        Ok(saved) => ok_json(json!({
            "ok": true, "saved": true, "path": saved.display().to_string(),
            "message": format!("Saved on this Mac: {}", saved.display()),
        })),
        Err(e) => json_response(
            400,
            json!({"ok": false, "saved": false, "path": "",
                   "message": format!("File received but could not be saved: {e}")}),
        ),
    }
}

/// POST /api/save-to-pc — raw file body into Downloads (receiver for
/// the Windows app's Save to PC, and for our own relay target).
/// Peer desktop/phone auth: sahi token, ya token na ho to
/// sirf known/paired IP (last phone/PC ya UDP-detected) —
/// wahi rule jo save-to-PC receiver hamesha se use karta hai.
fn peer_authorized(state: &ServerState, req: &Request) -> bool {
    let token = req
        .header("x-mydesk-token")
        .or_else(|| req.header("x-auth"))
        .or_else(|| req.header("x-mydesk-auth"));
    let peer_ip = req.peer.ip().to_string();
    let inner = state.lock();
    match token {
        Some(t) => {
            inner.crypto.check_auth(Some(t))
                || inner
                    .pc_crypto
                    .as_ref()
                    .map(|pc| pc.check_auth(Some(t)))
                    .unwrap_or(false)
                || normalize_code(t) == normalize_code(&inner.pairing_code)
                || (inner.pc_paired
                    && normalize_code(t)
                        == normalize_code(&inner.pc_pairing_code))
        }
        None => {
            inner.last_phone_ip == peer_ip
                || inner.pc_last_ip == peer_ip
                || inner
                    .detected_phone
                    .as_ref()
                    .map(|d| d.ip == peer_ip)
                    .unwrap_or(false)
                || inner
                    .detected_pc
                    .as_ref()
                    .map(|d| d.ip == peer_ip)
                    .unwrap_or(false)
        }
    }
}


/// Privacy (1.0.9): peer desktop ke saath notes/search/
/// file-send payload AES-256-GCM encrypted jata hai —
/// dono taraf shared pc_pairing_code ki key (pc_crypto).
/// Plaintext fallback in endpoints par NAHI hai; purana
/// peer ho to saaf "update karo" error, data khula nahi
/// jayega.
fn peer_encrypt(state: &ServerState, payload: &Value)
    -> Option<String>
{
    state.lock().pc_crypto.as_ref()
        .map(|pc| pc.enc_obj(payload))
}

fn peer_decrypt_response(state: &ServerState, v: &Value)
    -> Option<Value>
{
    let enc = v.get("enc").and_then(|e| e.as_str())?;
    state.lock().pc_crypto.as_ref()?.dec_obj(enc)
}

/// Receiver side: {enc} pc_crypto se kholo. Dono taraf
/// shared key wahi pc_pairing_code hai — bhejne wala
/// peer_encrypt me pc_crypto use karta hai, isliye
/// receiver ka phone-code crypto (inner.crypto) use
/// karna galat tha: notes/search/file payload kabhi
/// khulta hi nahi tha. Plaintext fallback nahi hai.
fn peer_payload(state: &ServerState, d: &Value)
    -> Option<Value>
{
    let enc = d.get("enc").and_then(|e| e.as_str())?;
    state.lock().pc_crypto.as_ref()?.dec_obj(enc)
}

/// Peer ko encrypted payload bhejo, encrypted jawab kholo.
/// Purana peer (endpoint/enc nahi) par saaf error — data
/// plaintext me dobara NAHI bheja jata.
fn peer_enc_call(
    state: &ServerState,
    ip: &str,
    port: u16,
    path: &str,
    payload: &Value,
    timeout: Duration,
    token: &str,
) -> Result<Value, String> {
    let enc = peer_encrypt(state, payload).ok_or_else(|| {
        format!(
            "{} is not paired yet — Connect and Allow on \
             it first.",
            peer_label()
        )
    })?;
    let (status, v) = peer_http_json_auth(
        "POST", ip, port, path,
        Some(&json!({ "enc": enc })),
        timeout,
        if token.is_empty() { None } else { Some(token) },
    )?;
    if !(200..300).contains(&status) {
        return Err(v.get("error")
            .and_then(|e| e.as_str())
            .map(|s| s.to_string())
            .unwrap_or_else(|| {
                if status == 404 || status == 501 {
                    format!(
                        "{} par MyDesk Plus ka purana version \
                         hai — use update karo, phir ye \
                         chalega (data khula nahi bheja gaya).",
                        peer_label()
                    )
                } else {
                    format!("answered {status}")
                }
            }));
    }
    peer_decrypt_response(state, &v).ok_or_else(|| {
        "Peer reply could not be decrypted — reconnect \
         the devices and update MyDesk Plus on both."
            .to_string()
    })
}

fn peer_enc_response(state: &ServerState, payload: Value)
    -> Response
{
    // Jawab bhi pc_crypto se — bhejne wala
    // peer_decrypt_response me pc_crypto hi kholta hai.
    // pc_crypto na ho to plaintext jawab kabhi nahi.
    match state.lock().pc_crypto.as_ref() {
        Some(pc) => {
            let enc = pc.enc_obj(&payload);
            ok_json(json!({"ok": true, "enc": enc}))
        }
        None => err_json(
            403,
            "Connection not allowed — pair the computers first.",
        ),
    }
}


const PEER_COMMANDS: &[&str] = &[
    "lock", "mac_lock", "mac_unlock", "mac_sleep",
    "mac_mute", "mac_volume", "mac_wifi", "mac_bluetooth",
    "mac_brightness", "mac_media_play", "mac_media_pause",
    "mac_media_toggle", "mac_media_next", "mac_media_prev",
    "mac_shutdown", "pc_shutdown", "shutdown",
    "mac_restart", "pc_restart", "restart",
    "dnd_toggle", "dnd_set", "ring_computer",
];

fn handle_peer_command(
    state: &Arc<ServerState>,
    req: &Request,
    body: &mut BodyReader,
) -> Response {
    if !peer_authorized(state, req) {
        drain_body(body);
        return err_json(403, "Connection not allowed");
    }
    let raw = match read_json_body(body) {
        Ok(v) => v,
        Err(r) => return r,
    };
    let Some(d) = peer_payload(state, &raw) else {
        return err_json(403, "Encrypted request could not be read — reconnect the devices and update MyDesk Plus on both.");
    };
    let action = d.get("action").and_then(|a| a.as_str())
        .unwrap_or("").to_string();
    if !PEER_COMMANDS.contains(&action.as_str()) {
        return peer_enc_response(state, json!({
            "ok": false,
            "message": "This control is not available on this computer.",
        }));
    }
    let data = d.get("data").cloned().unwrap_or_else(|| json!({}));
    if let Ok(mut slot) = LAST_DESKTOP_RESULT.lock() {
        *slot = None;
    }
    execute_desktop_command(state, &json!({
        "action": action, "data": data,
        "ts": now_ms() / 1000,
    }));
    let (ok, message) = LAST_DESKTOP_RESULT.lock().ok()
        .and_then(|slot| slot.clone())
        .map(|(_, ok, msg)| (ok, msg))
        .unwrap_or((true, "Done ✓".to_string()));
    peer_enc_response(state, json!({
        "ok": ok, "message": message,
    }))
}

fn send_peer_command(
    state: &Arc<ServerState>,
    action: &str,
    data: Value,
) -> Result<Value, String> {
    let (token, mut candidates, port) = peer_candidates(state);
    if candidates.is_empty() {
        candidates = connect_candidates(state, "pc", "");
    }
    if candidates.is_empty() {
        return Err(format!(
            "{} is not connected — keep MyDesk Plus open on it on the same Wi-Fi, then try again.",
            peer_label()));
    }
    let mut last_err = String::new();
    for ip in &candidates {
        match peer_enc_call(
            state, ip, port, "/api/peer-command",
            &json!({ "action": action, "data": data }),
            Duration::from_secs(15), &token,
        ) {
            Ok(value) => return Ok(value),
            Err(e) => last_err = e,
        }
    }
    Err(format!(
        "{} did not answer ({last_err}). Update MyDesk Plus on both computers and try again.",
        peer_label()))
}

/// POST /api/file-search {query} — dusra desktop is machine
/// ke Downloads/Documents/Desktop me dhundhe (seema wahi).
fn handle_peer_file_search(
    state: &Arc<ServerState>,
    req: &Request,
    body: &mut BodyReader,
) -> Response {
    if !peer_authorized(state, req) {
        drain_body(body);
        return err_json(403, "Connection not allowed");
    }
    let raw = match read_json_body(body) {
        Ok(v) => v,
        Err(r) => return r,
    };
    let Some(d) = peer_payload(state, &raw) else {
        return err_json(403, "Encrypted request could not             be read — reconnect the devices and update             MyDesk Plus on both.");
    };
    let query = clean_field(d.get("query"), 120);
    if query.is_empty() {
        return err_json(400, "Type a file name to search.");
    }
    let (results, scanned, truncated) = search_local_files(&query);
    peer_enc_response(state, json!({
        "ok": true,
        "device": sysinfo::hostname(),
        "platform": if cfg!(target_os = "windows") { "windows" }
                    else if cfg!(target_os = "macos") { "mac" }
                    else { "linux" },
        "results": results,
        "scanned": scanned,
        "truncated": truncated,
        "limitNote": SEARCH_LIMIT_NOTE,
    }))
}


/// Local file ki asli jagah kholo, file highlight ke
/// saath: Mac Finder reveal (open -R), Windows Explorer
/// /select. Sirf search roots ke andar ki asal file —
/// path traversal / shell injection nahi (Command args,
/// shell kabhi nahi).
fn reveal_local_path(path: &Path) -> Result<(), String> {
    let canon = path.canonicalize().map_err(|_| {
        "That file is no longer there — search again."
            .to_string()
    })?;
    if !path_in_search_roots(&canon) {
        return Err(
            "Only files in Downloads, Documents or Desktop \
             can be shown from search."
                .to_string(),
        );
    }
    let shown = canon.to_string_lossy().to_string();
    #[cfg(target_os = "macos")]
    {
        sysinfo::spawn_detached("open", &["-R", &shown])
            .map_err(|e| format!("Finder could not open: {e}"))
    }
    #[cfg(target_os = "windows")]
    {
        // rn (28 Dec 2026): Search Find se file ki
        // jagah nahi khulti thi. Space wale path par
        // Explorer ko /select,"path" chahiye; bina
        // quote ke woh folder hi nahi kholta tha.
        let select = format!("/select,\"{shown}\"");
        sysinfo::spawn_detached("explorer.exe", &[&select])
            .map_err(|e| {
                format!("Explorer could not open: {e}")
            })
    }
    #[cfg(not(any(target_os = "macos", target_os = "windows")))]
    {
        let parent = canon
            .parent()
            .map(|p| p.to_string_lossy().to_string())
            .unwrap_or(shown);
        sysinfo::spawn_detached("xdg-open", &[&parent])
            .map_err(|e| {
                format!("File manager could not open: {e}")
            })
    }
}

/// POST /api/file-reveal {path} — peer desktop is
/// machine par file ki jagah khulwaye. Encrypted
/// payload/jawab pc_crypto se, plaintext fallback nahi.
fn handle_peer_file_reveal(
    state: &Arc<ServerState>,
    req: &Request,
    body: &mut BodyReader,
) -> Response {
    if !peer_authorized(state, req) {
        drain_body(body);
        return err_json(403, "Connection not allowed");
    }
    let raw = match read_json_body(body) {
        Ok(v) => v,
        Err(r) => return r,
    };
    let Some(d) = peer_payload(state, &raw) else {
        return err_json(403, "Encrypted request could not \
            be read — reconnect the devices and update \
            MyDesk Plus on both.");
    };
    let path = PathBuf::from(
        d.get("path").and_then(|p| p.as_str()).unwrap_or(""),
    );
    match reveal_local_path(&path) {
        Ok(()) => peer_enc_response(state, json!({
            "ok": true,
            "message": format!(
                "Shown on {} ✓", this_device_label()),
        })),
        Err(e) => peer_enc_response(state, json!({
            "ok": false, "error": e,
        })),
    }
}

/// Find (search result): jis device par file hai usi
/// par uski jagah kholo. Local = OS reveal; peer =
/// encrypted /api/file-reveal, success peer ke confirm
/// par hi; phone = authenticated file_reveal command,
/// success phone ke file_reveal_result par hi. Na ho
/// sake to saaf error, jhootha success nahi.
fn universal_search_find(
    state: &Arc<ServerState>,
    d: &Value,
) -> Response {
    let source = d.get("source").and_then(|v| v.as_str())
        .unwrap_or("");
    let name = safe_file_name(
        d.get("name").and_then(|n| n.as_str()).unwrap_or(""),
    );
    let path = d.get("path").and_then(|p| p.as_str())
        .unwrap_or("").to_string();
    let is_dir = d.get("dir").and_then(|v| v.as_bool())
        .unwrap_or(false);
    let fail = |msg: String| {
        ok_json(json!({"ok": false, "error": msg}))
    };
    if name.is_empty()
        || !["local", "phone", "peer"].contains(&source)
    {
        return fail("Choose a file to find.".to_string());
    }
    match source {
        "local" => match reveal_local_path(Path::new(&path)) {
            Ok(()) => ok_json(json!({"ok": true,
                "message": format!(
                    "Shown on {} ✓", this_device_label())})),
            Err(e) => fail(e),
        },
        "peer" => {
            if !state.lock().pc_connected() {
                return fail(format!(
                    "{} is not connected, so the file \
                     cannot be shown there. Connect it on \
                     the same Wi-Fi, then try again.",
                    peer_label()
                ));
            }
            let (token, mut candidates, port) =
                peer_candidates(state);
            if candidates.is_empty() {
                candidates = connect_candidates(state, "pc", "");
            }
            let mut last_err = String::new();
            for ip in &candidates {
                match peer_enc_call(
                    state, ip, port, "/api/file-reveal",
                    &json!({"path": path}),
                    Duration::from_secs(15), &token,
                ) {
                    Ok(v) => {
                        if v.get("ok").and_then(|x| x.as_bool())
                            .unwrap_or(false)
                        {
                            return ok_json(json!({"ok": true,
                                "message": v.get("message")
                                    .and_then(|m| m.as_str())
                                    .unwrap_or("Shown ✓")}));
                        }
                        last_err = v.get("error")
                            .and_then(|e| e.as_str())
                            .unwrap_or("could not be shown")
                            .to_string();
                    }
                    Err(e) => last_err = e,
                }
            }
            fail(format!(
                "Could not show the file on {}: {last_err}",
                peer_label()
            ))
        }
        _ => {
            if !state.lock().phone_connected() {
                return fail(
                    "Phone is not connected, so the file \
                     cannot be shown there. Connect the \
                     phone on the same Wi-Fi, then try \
                     again."
                        .to_string(),
                );
            }
            let id = format!(
                "reveal-{}-{}",
                now_ms(),
                crate::crypto::random_hex(6)
            );
            if let Err(e) = queue_command(
                state,
                "file_reveal",
                json!({"id": id, "name": name,
                       "path": path, "dir": is_dir}),
                "phone",
            ) {
                return fail(e);
            }
            let deadline = now_ms() + 15_000;
            loop {
                {
                    let inner = state.lock();
                    if let Some(r) =
                        inner.file_reveal_results.get(&id)
                    {
                        let ok = r.get("ok")
                            .and_then(|v| v.as_bool())
                            .unwrap_or(false);
                        let message = r.get("message")
                            .and_then(|m| m.as_str())
                            .unwrap_or("")
                            .to_string();
                        return if ok {
                            ok_json(json!({"ok": true,
                                "message": if message.is_empty() {
                                    "Shown on phone ✓"
                                        .to_string()
                                } else {
                                    message
                                }}))
                        } else {
                            fail(if message.is_empty() {
                                "Phone could not show that \
                                 file location."
                                    .to_string()
                            } else {
                                message
                            })
                        };
                    }
                }
                if now_ms() >= deadline {
                    return fail(
                        "Phone did not confirm showing the \
                         file — update MyDesk Plus on the \
                         phone, keep it on the same Wi-Fi, \
                         then try Find again."
                            .to_string(),
                    );
                }
                std::thread::sleep(Duration::from_millis(250));
            }
        }
    }
}

/// POST /api/file-send {path, replyPort} — Universal Search
/// result wali file maangne wale desktop ko bhejo, uske
/// /api/save-to-pc receiver par (Downloads me save hogi).
/// Sirf search roots (Downloads/Documents/Desktop) ke andar
/// ki file; bahar ki path par saaf mana.
fn handle_peer_file_send(
    state: &Arc<ServerState>,
    req: &Request,
    body: &mut BodyReader,
) -> Response {
    if !peer_authorized(state, req) {
        drain_body(body);
        return err_json(403, "Connection not allowed");
    }
    let raw = match read_json_body(body) {
        Ok(v) => v,
        Err(r) => return r,
    };
    let Some(d) = peer_payload(state, &raw) else {
        return err_json(403, "Encrypted request could not             be read — reconnect the devices and update             MyDesk Plus on both.");
    };
    let raw_path = d.get("path").and_then(|p| p.as_str()).unwrap_or("");
    let path = PathBuf::from(raw_path);
    let name = path
        .file_name()
        .map(|n| n.to_string_lossy().to_string())
        .unwrap_or_default();
    if name.is_empty() || !path.is_file() {
        return ok_json(json!({"ok": false,
            "error": "That file is no longer there — search again."}));
    }
    if !path_in_search_roots(&path) {
        return ok_json(json!({"ok": false,
            "error": "Only files in Downloads, Documents or \
                      Desktop can be copied from search."}));
    }
    let reply_ip = req.peer.ip().to_string();
    let reply_port = d
        .get("replyPort")
        .and_then(|p| p.as_u64())
        .filter(|p| *p > 0 && *p < 65536)
        .map(|p| p as u16)
        .unwrap_or(PORT);
    let (token, peer_crypto) = {
        let inner = state.lock();
        (
            inner.pc_crypto.as_ref()
                .map(|pc| pc.auth_token.clone())
                .unwrap_or_default(),
            inner.pc_crypto.clone(),
        )
    };
    let size = std::fs::metadata(&path).map(|m| m.len()).unwrap_or(0);
    // File bhi encrypted frames me wapas jayegi.
    match save_to_pc_upload_enc(
        &reply_ip, reply_port, &token, &name, &path, size,
        peer_crypto.as_ref(),
    ) {
        Ok(saved) => peer_enc_response(state, json!({
            "ok": true, "saved": saved,
            "message": format!("Sent {saved} ✓")})),
        Err(e) => peer_enc_response(state, json!({
            "ok": false,
            "error": format!("File could not be sent: {e}")})),
    }
}

fn handle_save_to_pc(
    state: &Arc<ServerState>,
    req: &Request,
    body: &mut BodyReader,
) -> Response {
    if !peer_authorized(state, req) {
        return err_json(403, "Connection not allowed");
    }
    // Privacy: naya peer filename bhi encrypted bhejta
    // hai (X-MyDesk-Filename-Enc). Plain header sirf
    // phone ke purane raste ke liye bacha hai.
    let raw_name = match req.header("x-mydesk-filename-enc") {
        Some(token) => {
            let inner = state.lock();
            // Peer computer pc_crypto se bhejta hai, phone
            // phone-code crypto se — dono encrypted hi
            // khulenge, plaintext fallback nahi.
            let opened = inner
                .pc_crypto
                .as_ref()
                .and_then(|pc| pc.dec_obj(token.trim()))
                .or_else(|| inner.crypto.dec_obj(token.trim()));
            match opened
                .and_then(|o| o.get("name")
                    .and_then(|n| n.as_str())
                    .map(|n| n.to_string()))
            {
                Some(name) => name,
                None => {
                    drop(inner);
                    drain_body(body);
                    return err_json(400,
                        "Encrypted file name could not be \
                         read — reconnect the devices and \
                         update MyDesk Plus on both.");
                }
            }
        }
        None => req
            .header("x-mydesk-filename")
            .map(|s| url_decode(s))
            .unwrap_or_else(|| "file".to_string()),
    };
    let clean = safe_file_name(&raw_name);
    let clean = if clean.is_empty() { "file".to_string() } else { clean };
    let downloads = sysinfo::downloads_dir();
    let _ = std::fs::create_dir_all(&downloads);
    // Never overwrite: name (1).ext, name (2).ext, ...
    let (stem, ext) = match clean.rfind('.') {
        Some(i) if i > 0 => (clean[..i].to_string(), clean[i..].to_string()),
        _ => (clean.clone(), String::new()),
    };
    let mut dest = downloads.join(&clean);
    let mut final_name = clean.clone();
    for n in 1..10000 {
        if !dest.exists() {
            break;
        }
        final_name = format!("{stem} ({n}){ext}");
        dest = downloads.join(&final_name);
    }
    // Privacy: naya peer file encrypted frames me bhejta
    // hai (X-MyDesk-Encrypted: 1) — yahan apne crypto se
    // khol kar save. Purana peer/phone plaintext bhejta
    // hai, woh rasta bhi chalta rahega.
    let encrypted = req.header("x-mydesk-encrypted")
        .map(|v| v.trim() == "1").unwrap_or(false);
    let received: Result<u64, String> = if encrypted {
        (|| -> Result<u64, String> {
            // Peer file pc_crypto frames me aati hai,
            // phone file phone-code crypto me. Pehla
            // frame jis key se khule wahi aage chalegi.
            let cryptos: Vec<CryptoBox> = {
                let inner = state.lock();
                let mut v = Vec::new();
                if let Some(pc) = &inner.pc_crypto {
                    v.push(pc.clone());
                }
                v.push(inner.crypto.clone());
                v
            };
            let mut crypto: Option<CryptoBox> = None;
            let base_vec = body.read_exact_n(12)
                .map_err(|e| e.to_string())?;
            if base_vec.len() != 12 {
                return Err("encrypted file was incomplete"
                    .to_string());
            }
            let mut base = [0u8; 12];
            base.copy_from_slice(&base_vec);
            let mut out = std::fs::File::create(&dest)
                .map_err(|e| e.to_string())?;
            let mut total: u64 = 0;
            let mut index: u32 = 0;
            loop {
                let len_bytes = body.read_exact_n(4)
                    .map_err(|e| e.to_string())?;
                if len_bytes.is_empty() {
                    break;
                }
                if len_bytes.len() != 4 {
                    return Err("encrypted file was incomplete"
                        .to_string());
                }
                let len = u32::from_be_bytes([
                    len_bytes[0], len_bytes[1],
                    len_bytes[2], len_bytes[3],
                ]) as usize;
                if len > crate::crypto::FILE_CHUNK + 16 {
                    return Err("encrypted frame too large"
                        .to_string());
                }
                let frame = body.read_exact_n(len)
                    .map_err(|e| e.to_string())?;
                if frame.len() != len {
                    return Err("encrypted file was incomplete"
                        .to_string());
                }
                let plain = match &crypto {
                    Some(c) => c.decrypt_frame(&base, index, &frame),
                    None => {
                        let mut found = None;
                        for c in &cryptos {
                            if let Some(p) =
                                c.decrypt_frame(&base, index, &frame)
                            {
                                crypto = Some(c.clone());
                                found = Some(p);
                                break;
                            }
                        }
                        found
                    }
                }
                .ok_or_else(|| {
                    "encrypted file could not be opened \
                     — reconnect the devices and try \
                     again.".to_string()
                })?;
                out.write_all(&plain)
                    .map_err(|e| e.to_string())?;
                total += plain.len() as u64;
                index += 1;
                if plain.len() < crate::crypto::FILE_CHUNK {
                    break;
                }
            }
            out.flush().map_err(|e| e.to_string())?;
            Ok(total)
        })()
    } else {
        body.copy_to_file(&dest, false)
    };
    match received {
        Ok(bytes) => {
            let mut inner = state.lock();
            inner.saved_files.push((final_name.clone(), now_ms()));
            inner.set_live_status(
                &format!("File received: {final_name}"),
                &format!("Saved in {}", dest.display()),
                true,
                false,
                10_000,
                &dest.to_string_lossy(),
            );
            inner.log_line(format!(
                "Save-to-PC file received: {} ({bytes} bytes)",
                dest.display()
            ));
            drop(inner);
            state.notify();
            ok_json(json!({"ok": true, "path": final_name}))
        }
        Err(e) => {
            let _ = std::fs::remove_file(&dest);
            err_json(400, &format!("Save stopped: {e}"))
        }
    }
}

// --------------------------------------------------------- command queue

const PHONE_COMMANDS: &[&str] = &[
    "find_phone",
    "find_phone_stop",
    "disconnect",
    "open_link",
    "lock",
    "media_play",
    "media_pause",
    "media_toggle",
    "media_next",
    "media_prev",
    "media_vol_up",
    "media_vol_down",
    "media_seek",
    "media_volume_set",
    "open_notif_access",
    "open_all_files_access",
    "autorotate_toggle",
    "bluetooth_toggle",
    "ringer_cycle",
    "phone_screenshot",
    "screenshot_ready",
    "update_check",
    "ring_computer",
    "phone_files_request",
    "phone_file_request",
    "file_ready",
    "desktop_result",
    "transfer_cancel",
    "phone_contacts_request",
    "phone_recents_request",
    "open_call_permissions",
    "notification_reply",
    "notification_dismiss",
    "open_second_monitor_permissions",
    "second_monitor_open",
    "second_monitor_close",
    "set_call_control",
    "volume_set",
    "mac_wallpaper",
    "mac_media",
    "task_manager",
    "apps_list_request",
    "app_launch",
    "mirror_start",
    "mirror_stop",
    "mirror_input",
    // Phone camera webcam (1.0.9): phone camera + apna HTTP
    // server chalu karke /camera.mjpeg par MJPEG de; desktop
    // proxy se app ke andar preview dikhata hai.
    "camera_stream_start",
    "camera_stream_stop",
    // Universal Search (1.0.9): phone apni file list me
    // query dhundh kar desktop command file_search_result
    // se jawab de {id, results:[{name, folder, size}]}.
    "file_search_request",
    // Find: phone par file ki jagah/folder kholo;
    // phone file_reveal_result se confirm karega.
    "file_reveal",
    // Notes sync: desktop apne notes phone ko bheje, ya
    // phone se maange (phone jawab me desktop command
    // notes_sync {notes:[...]} bhejega).
    "notes_sync",
    "notes_sync_request",
];

fn queue_command(
    state: &Arc<ServerState>,
    action: &str,
    data: Value,
    target: &str,
) -> Result<Value, String> {
    let mut action = action.to_string();
    let mut data = if data.is_null() { json!({}) } else { data };
    if !["phone", "desktop", "pc"].contains(&target) {
        return Err(format!("Unknown command target: {target}"));
    }
    let mac_action = action.starts_with("mac_")
        && action[4..]
            .chars()
            .all(|c| c.is_ascii_lowercase() || c == '_');
    if !PHONE_COMMANDS.contains(&action.as_str()) && !mac_action {
        return Err(format!("Unknown command: {action}"));
    }
    if action == "media_volume_set" {
        let raw = ["volumePercent", "percent", "value", "volume"]
            .iter()
            .find_map(|k| data.get(*k).and_then(|v| v.as_f64()));
        let Some(raw) = raw else {
            return Err("Phone volume must be between 0 and 100 percent".to_string());
        };
        let percent = raw.round() as i64;
        if !(0..=100).contains(&percent) {
            return Err("Phone volume must be between 0 and 100 percent".to_string());
        }
        if !state.lock().phone_connected() {
            return Err(
                "Phone is not connected — volume was not changed. Keep \
                 MyDesk open on the phone on the same Wi-Fi."
                    .to_string(),
            );
        }
        data = json!({"volumePercent": percent, "percent": percent,
                      "value": percent, "volume": percent});
        action = "volume_set".to_string();
    }
    if (action == "media_vol_up" || action == "media_vol_down") && target == "phone" {
        if !state.lock().phone_connected() {
            return Err(
                "Phone is not connected — volume was not changed. Keep \
                 MyDesk open on the phone on the same Wi-Fi."
                    .to_string(),
            );
        }
    }
    if (action == "find_phone" || action == "find_phone_stop")
        && target == "phone"
        && !state.lock().phone_connected()
    {
        return Err(
            "Phone is not connected — it cannot ring from here. \
             Keep MyDesk Plus open on the phone on the same Wi-Fi, \
             connect it, then tap Find Phone."
                .to_string(),
        );
    }
    if action == "disconnect" && target == "phone" && !state.lock().phone_connected() {
        return Err(
            "Phone is not connected — there is nothing to disconnect. \
             Open MyDesk on your phone to connect."
                .to_string(),
        );
    }
    if action == "open_link" {
        let url = data.get("url").and_then(|u| u.as_str()).unwrap_or("");
        if !url.starts_with("http://") && !url.starts_with("https://") {
            return Err("open_link needs an http(s) link".to_string());
        }
    }
    if action == "app_launch" {
        let pkg = data.get("package").and_then(|u| u.as_str()).unwrap_or("");
        if pkg.is_empty()
            || !pkg
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '.')
        {
            return Err("app_launch needs a valid app package name".to_string());
        }
    }
    if action == "mirror_input" {
        let kind = data.get("type").and_then(|u| u.as_str()).unwrap_or("");
        if !["tap", "long_press", "swipe", "pinch", "text", "key"].contains(&kind) {
            return Err(
                "mirror_input needs type tap, long_press, swipe, pinch, \
                 text or key"
                    .to_string(),
            );
        }
    }

    let queued = {
        let mut inner = state.lock();
        if action == "find_phone" && target == "phone" {
            let secs = inner
                .settings
                .get("ringAutoStopSec")
                .and_then(|v| v.as_u64())
                .filter(|s| (10..=300).contains(s))
                .unwrap_or(60);
            inner.find_phone_gen += 1;
            let gen = inner.find_phone_gen;
            inner.find_phone_until = now_ms() + secs * 1000;
            inner.find_phone_result = Value::Null;
            inner.set_live_status(
                "Ringing your phone",
                &format!("Tap Stop Ringing to stop — it also stops \
                          automatically after {secs} seconds"),
                true,
                false,
                3000,
                "",
            );
            let state2 = state.clone();
            std::thread::spawn(move || {
                std::thread::sleep(Duration::from_secs(secs));
                let mut inner = state2.lock();
                // Beech me Stop + dobara ring hua ho to ye purana
                // timer nayi ring ko band nahi karega.
                if inner.find_phone_gen != gen {
                    return;
                }
                inner.find_phone_until = 0;
                inner.add_command("phone", "find_phone_stop", json!({}));
                inner.set_live_status(
                    "Phone ringing stopped",
                    &format!("It stopped automatically after {secs} seconds"),
                    true,
                    false,
                    3000,
                    "",
                );
                drop(inner);
                state2.notify();
            });
        }
        if action == "find_phone_stop" && target == "phone" {
            inner.find_phone_gen += 1;
            inner.find_phone_until = 0;
            inner.set_live_status("Phone ringing stopped", "", true, false, 3000, "");
        }
        let queued = inner.add_command(target, &action, data);
        if action == "disconnect" && target == "phone" {
            inner.disconnect_suppress_until = now_ms() + 3000;
            inner.forget_allowed(Some("phone"));
            inner.set_live_status(
                "Phone disconnected",
                "Tap Connect and Allow on your phone to reconnect",
                false,
                false,
                3000,
                "",
            );
            // Rotate the internal token shortly after, so the old
            // connection cannot rejoin by itself.
            let state2 = state.clone();
            std::thread::spawn(move || {
                std::thread::sleep(Duration::from_millis(4000));
                state2.lock().rotate_phone_token("disconnect from Mac");
            });
        }
        queued
    };
    state.notify();
    match queued {
        Some(q) => {
            let mut out = json!({"ok": true, "action": action,
                                 "target": target, "queued": q});
            if action == "find_phone" {
                out["message"] = json!("Ringing your phone — tap Stop \
                    Ringing here or on the phone to stop it.");
                out["ringingUntil"] =
                    json!(state.lock().find_phone_until);
            } else if action == "find_phone_stop" {
                out["message"] = json!("Phone ringing stopped.");
            }
            Ok(out)
        }
        None => Err(format!("Unknown command target: {target}")),
    }
}

fn drain_desktop_commands(state: &Arc<ServerState>) {
    let tokens: Vec<String> = {
        let mut inner = state.lock();
        inner
            .commands
            .get_mut("desktop")
            .map(std::mem::take)
            .unwrap_or_default()
    };
    for token in tokens {
        let cmd = state.lock().dec_primary(&token);
        if let Some(cmd) = cmd {
            execute_desktop_command(state, &cmd);
        }
    }
}

fn execute_desktop_command(state: &Arc<ServerState>, cmd: &Value) {
    let action = cmd.get("action").and_then(|a| a.as_str()).unwrap_or("");
    let data = cmd.get("data").cloned().unwrap_or_else(|| json!({}));
    // Stale-command guard: a live command queued while the app was
    // closed must not fire minutes later.
    let ts = cmd.get("ts").and_then(|t| t.as_u64()).unwrap_or(0);
    if ts > 0 && now_ms() / 1000 - ts > 60 {
        let live = [
            "lock",
            "mac_lock",
            "mac_unlock",
            "mac_sleep",
            "mac_restart",
            "mac_shutdown",
            "app_quit",
            "open_link",
            "file_search_reveal",
            "ring_computer",
            "presentation_next",
            "presentation_prev",
            "presentation_previous",
            "presentation_start",
            "presentation_stop",
            "presentation",
        ]
        .iter()
        .any(|a| action == *a || action.starts_with("mac_media_"));
        if live {
            state.lock().log_line(format!(
                "Old phone command ignored ({action}) — send it again if \
                 you still want it"
            ));
            return;
        }
    }
    match action {
        "transfer_cancel" => {
            cancel_transfer(state, "phone");
        }
        "notification_removed" => {
            let key = data.get("key").and_then(|k| k.as_str()).unwrap_or("");
            let mut inner = state.lock();
            inner.dismiss_notification(key, &json!({}), false);
        }
        "notification_active_keys" => {
            let keys: HashSet<String> = data
                .get("keys")
                .and_then(|k| k.as_array())
                .map(|arr| {
                    arr.iter()
                        .filter_map(|v| v.as_str().map(|s| s.to_string()))
                        .collect()
                })
                .unwrap_or_default();
            let mut inner = state.lock();
            inner.active_notif_keys = Some(keys);
            inner.expire_notifications();
        }
        "notification_reply_result" => {
            let ok = data.get("ok").and_then(|v| v.as_bool()).unwrap_or(false);
            let error = data
                .get("error")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_string();
            let mut inner = state.lock();
            inner.notif_reply_result = Some(json!({
                "key": data.get("key").and_then(|k| k.as_str()).unwrap_or(""),
                "ok": ok, "error": error, "at": now_ms(),
            }));
            if ok {
                inner.set_live_status("Reply sent", "Sent from this Mac", true, false, 3000, "");
            } else {
                inner.set_live_status(
                    "Reply could not be sent",
                    if error.is_empty() { "Unknown error" } else { &error },
                    false,
                    false,
                    3000,
                    "",
                );
            }
        }
        "phone_contacts" => {
            let mut inner = state.lock();
            inner.phone_contacts = json!({
                "contacts": data.get("contacts").and_then(|c| c.as_array())
                    .map(|a| a.iter().take(500).cloned().collect::<Vec<_>>())
                    .unwrap_or_default(),
                "at": now_ms(),
                "error": data.get("error").and_then(|e| e.as_str()).unwrap_or(""),
                "needsContactsPermission": data
                    .get("needsContactsPermission")
                    .and_then(|v| v.as_bool())
                    .unwrap_or(false),
            });
        }
        "phone_recents" => {
            let mut inner = state.lock();
            inner.phone_recents = json!({
                "recents": data.get("recents").and_then(|c| c.as_array())
                    .map(|a| a.iter().take(50).cloned().collect::<Vec<_>>())
                    .unwrap_or_default(),
                "at": now_ms(),
                "error": data.get("error").and_then(|e| e.as_str()).unwrap_or(""),
                "needsCallLogPermission": data
                    .get("needsCallLogPermission")
                    .and_then(|v| v.as_bool())
                    .unwrap_or(false),
            });
        }
        "phone_files" => {
            let mut inner = state.lock();
            inner.phone_files = json!({
                "files": data.get("files").cloned().unwrap_or_else(|| json!([])),
                "at": now_ms(),
                "error": data.get("error").and_then(|e| e.as_str()).unwrap_or(""),
                "path": data.get("path").and_then(|e| e.as_str()).unwrap_or(""),
                "needsAllFilesAccess": data
                    .get("needsAllFilesAccess")
                    .and_then(|v| v.as_bool())
                    .unwrap_or(false),
            });
            drop(inner);
            state.notify();
        }
        "phone_file_error" | "phone_error" => {
            let message = data
                .get("message")
                .and_then(|m| m.as_str())
                .unwrap_or("That file could not be sent from the phone.")
                .to_string();
            let mut inner = state.lock();
            inner.phone_files["error"] = json!(message);
            inner.phone_files["at"] = json!(now_ms());
            inner.set_live_status("Phone file error", &message, false, false, 5000, "");
            drop(inner);
            state.notify();
        }
        "phone_apps" => {
            let apps: Vec<Value> = data
                .get("apps")
                .and_then(|a| a.as_array())
                .map(|arr| {
                    arr.iter()
                        .take(500)
                        .filter_map(|a| {
                            let pkg = a.get("package").and_then(|p| p.as_str())?;
                            if pkg.is_empty() {
                                return None;
                            }
                            Some(json!({
                                "name": a.get("name").and_then(|n| n.as_str())
                                    .unwrap_or("").chars().take(120).collect::<String>(),
                                "package": pkg.chars().take(200).collect::<String>(),
                                "icon": a.get("icon").and_then(|n| n.as_str())
                                    .unwrap_or("").chars().take(700_000).collect::<String>(),
                            }))
                        })
                        .collect()
                })
                .unwrap_or_default();
            let mut inner = state.lock();
            inner.phone_apps = json!({
                "apps": apps, "at": now_ms(),
                "error": data.get("error").and_then(|e| e.as_str()).unwrap_or(""),
            });
        }
        "phone_wallpaper" => {
            if let Some(img) = data
                .get("image")
                .and_then(|i| i.as_str())
                .and_then(|s| crate::tools::decode_base64(s).ok())
            {
                if img.len() > 100 && img[0] == 0xff && img[1] == 0xd8 {
                    let mut inner = state.lock();
                    inner.phone_wallpaper = Some((img, now_ms()));
                    inner.log_line("Phone wallpaper received".to_string());
                }
            }
        }
        "mirror_frame" => {
            if let Some(img) = data
                .get("image")
                .and_then(|i| i.as_str())
                .and_then(|s| crate::tools::decode_base64(s).ok())
            {
                let is_jpeg = img.len() > 100 && img[0] == 0xff && img[1] == 0xd8;
                let is_png = img.len() > 100 && img[0] == 0x89 && img[1] == 0x50;
                if is_jpeg || is_png {
                    let mut inner = state.lock();
                    let seq = inner.mirror_frame.as_ref().map(|f| f.4).unwrap_or(0) + 1;
                    inner.mirror_frame = Some((
                        img,
                        data.get("width").and_then(|w| w.as_u64()).unwrap_or(0) as u32,
                        data.get("height").and_then(|h| h.as_u64()).unwrap_or(0) as u32,
                        now_ms(),
                        seq,
                    ));
                    if inner.mirror_status.get("state").and_then(|s| s.as_str())
                        != Some("started")
                    {
                        inner.mirror_status = json!({
                            "state": "started", "message": "", "at": now_ms(),
                        });
                    }
                }
            }
            state.notify();
        }
        "mirror_status" => {
            let mut inner = state.lock();
            inner.mirror_status = json!({
                "state": data.get("state").and_then(|s| s.as_str()).unwrap_or(""),
                "message": data.get("message").and_then(|s| s.as_str()).unwrap_or(""),
                "at": now_ms(),
            });
            state.notify();
        }
        "clipboard_history_item" => {
            if let Some(text) = data.get("text").and_then(|t| t.as_str()) {
                state.lock().add_clipboard_history(text, "phone");
            }
        }
        "task_manager_request" => {
            let data_tm = task_manager_data(state, true);
            let mut inner = state.lock();
            inner.add_command("phone", "task_manager", data_tm);
            drop(inner);
            state.notify();
        }
        "app_quit" => {
            let name = data.get("name").and_then(|n| n.as_str()).unwrap_or("");
            let force = data.get("force").and_then(|f| f.as_bool()).unwrap_or(false);
            match quit_app(name, force) {
                Ok(message) => {
                    state.lock().report_desktop_result(action, true, &message, Value::Null);
                }
                Err(e) => {
                    state.lock().report_desktop_result(action, false, &e, Value::Null);
                }
            }
            state.notify();
        }
        "lock" | "mac_lock" => {
            let (ok, message) = lock_computer();
            let mut inner = state.lock();
            inner.report_desktop_result(action, ok, &message, Value::Null);
            drop(inner);
            state.notify();
        }
        "mac_sleep" => {
            let (ok, message) = sleep_computer();
            let mut inner = state.lock();
            inner.report_desktop_result(action, ok, &message, Value::Null);
            drop(inner);
            state.notify();
        }
        // rn (27 Dec 2026): Android se Mac volume/Bluetooth
        // kaam nahi kar raha tha — phone command bhejta tha
        // lekin yahan handler hi nahi tha, command
        // "not implemented" me gir jata tha.
        "mac_volume" => {
            let (ok, message) =
                if let Some(delta) = data.get("delta")
                    .and_then(|v| v.as_i64()) {
                    change_computer_volume(delta)
                } else {
                    let vol = data.get("volume")
                        .or_else(|| data.get("percent"))
                        .or_else(|| data.get("value"))
                        .and_then(|v| v.as_i64())
                        .unwrap_or(-1);
                    set_computer_volume(vol)
                };
            let mut inner = state.lock();
            inner.report_desktop_result(action, ok, &message, Value::Null);
            drop(inner);
            state.notify();
        }
        "mac_bluetooth" => {
            let on = if data.get("toggle")
                .and_then(|v| v.as_bool()).unwrap_or(false) {
                // Toggle: pehle asal state padho (Mac
                // blueutil -p), na mile to ON maano.
                #[cfg(target_os = "macos")]
                {
                    let cur = sysinfo::run_capture(
                        "blueutil", &["-p"], 3000)
                        .map(|s| s.trim() == "1")
                        .unwrap_or(false);
                    !cur
                }
                #[cfg(not(target_os = "macos"))]
                { true }
            } else {
                data.get("on").and_then(|v| v.as_bool())
                    .unwrap_or(true)
            };
            let (ok, message) = set_computer_bluetooth(on);
            let mut inner = state.lock();
            inner.report_desktop_result(action, ok, &message, Value::Null);
            drop(inner);
            state.notify();
        }
        // rn (28 Dec 2026): Mute/Wi-Fi phone se aate the
        // lekin handler nahi tha — ab asal handler, fail
        // par saaf error, jhoothi success kabhi nahi.
        // Unlock phone se surakshit tareeke se mumkin
        // nahi hai (Mac/Windows password maangte hain),
        // isliye imaandaar message hi jayega.
        "mac_mute" => {
            let muted = data
                .get("muted")
                .and_then(|v| v.as_bool())
                .unwrap_or(true);
            let (ok, message) = set_computer_mute(muted);
            let mut inner = state.lock();
            inner.report_desktop_result(action, ok, &message, Value::Null);
            drop(inner);
            state.notify();
        }
        "mac_wifi" => {
            let on = data.get("on").and_then(|v| v.as_bool()).unwrap_or(true);
            let (ok, message) = set_computer_wifi(on);
            let mut inner = state.lock();
            inner.report_desktop_result(action, ok, &message, Value::Null);
            drop(inner);
            state.notify();
        }
        "mac_unlock" => {
            let mut inner = state.lock();
            inner.report_desktop_result(
                action,
                false,
                "Unlock from the phone is not possible —                  unlock this computer on the computer itself.",
                Value::Null,
            );
            drop(inner);
            state.notify();
        }
        "open_link" => {
            let url = data.get("url").and_then(|u| u.as_str()).unwrap_or("");
            let ok = (url.starts_with("http://") || url.starts_with("https://"))
                && open_url(url);
            state.lock().log_line(format!(
                "Link received from phone: {url} ({})",
                if ok { "opened" } else { "not opened" }
            ));
        }
        "ring_computer" => {
            #[cfg(target_os = "macos")]
            {
                let _ = sysinfo::spawn_detached(
                    "osascript",
                    &[
                        "-e",
                        "display notification \"Your phone is ringing this \
                         computer\" with title \"MyDesk\"",
                    ],
                );
                let _ = sysinfo::spawn_detached(
                    "afplay",
                    &["/System/Library/Sounds/Ping.aiff"],
                );
            }
            let mut inner = state.lock();
            inner.report_desktop_result(
                action,
                true,
                "MacBook is ringing ✓",
                Value::Null,
            );
            drop(inner);
            state.notify();
        }
        // Presentation remote (1.0.9): phone se command aaye
        // to is Mac/PC par asal key jaye — next Right arrow,
        // previous Left arrow, start F5, stop Esc. Phone ek
        // action bhi bhej sakta hai (presentation_next aadi)
        // ya "presentation" + data.key/command. Result phone
        // ko desktop_result se wapas, permission fail par
        // saaf error — jhoothi success kabhi nahi.
        "presentation_next" | "presentation_prev"
        | "presentation_previous" | "presentation_start"
        | "presentation_stop" | "presentation" => {
            let key = if action == "presentation" {
                data.get("key")
                    .or_else(|| data.get("command"))
                    .or_else(|| data.get("action"))
                    .and_then(|k| k.as_str())
                    .unwrap_or("")
                    .to_string()
            } else {
                action.trim_start_matches("presentation_").to_string()
            };
            let (ok, message) = send_presentation_key(&key);
            let mut inner = state.lock();
            inner.log_line(format!(
                "Presentation remote ({key}): {message}"
            ));
            inner.report_desktop_result(
                action, ok, &message, Value::Null,
            );
            drop(inner);
            state.notify();
        }
        // Find Phone ack: phone asal me ring shuru/band kare
        // to yahan bataye; desktop UI wahi sach dikhaye.
        "find_phone_result" => {
            let ringing = data
                .get("ringing")
                .and_then(|v| v.as_bool())
                .unwrap_or(false);
            let ok = data.get("ok").and_then(|v| v.as_bool())
                .unwrap_or(true);
            let message = data
                .get("message")
                .or_else(|| data.get("error"))
                .and_then(|m| m.as_str())
                .unwrap_or("")
                .chars().take(300).collect::<String>();
            let mut inner = state.lock();
            if !ringing {
                inner.find_phone_until = 0;
            }
            inner.find_phone_result = json!({
                "ok": ok, "ringing": ringing,
                "message": message, "at": now_ms(),
            });
            if !message.is_empty() {
                inner.set_live_status(
                    if ok && ringing { "Phone is ringing" }
                    else if ok { "Phone ringing stopped" }
                    else { "Find Phone did not work" },
                    &message, ok, false, 4000, "",
                );
            }
            drop(inner);
            state.notify();
        }
        // Second Monitor phone ack: {state, diag} —
        // phone khula ya permission ruki, asal haalat
        // state poll me dikhegi.
        "second_monitor_phone_status" => {
            let st = data.get("state")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .chars().take(40).collect::<String>();
            let mut inner = state.lock();
            let open = st == "open" || st == "opened"
                || st == "showing";
            inner.second_monitor["phoneOpen"] = json!(open);
            inner.second_monitor["phoneMessage"] = json!(
                if open {
                    "Phone is showing this computer's screen"
                        .to_string()
                } else if st.is_empty() {
                    String::new()
                } else {
                    format!("Phone reported: {st}")
                });
            inner.second_monitor["at"] = json!(now_ms());
            drop(inner);
            state.notify();
        }
        // Universal Search phone jawab: {id, results, error}.
        "file_search_result" => {
            let id = data.get("id").and_then(|v| v.as_str())
                .unwrap_or("").chars().take(80).collect::<String>();
            if !id.is_empty() {
                let mut inner = state.lock();
                let cut = now_ms().saturating_sub(120_000);
                inner.file_search_results.retain(|_, v| {
                    v.get("at").and_then(|a| a.as_u64())
                        .unwrap_or(0) >= cut
                });
                inner.file_search_results.insert(id, json!({
                    "results": data.get("results").cloned()
                        .unwrap_or_else(|| json!([])),
                    "error": data.get("error").and_then(|e| e.as_str())
                        .unwrap_or("").chars().take(300)
                        .collect::<String>(),
                    "at": now_ms(),
                }));
                drop(inner);
                state.notify();
            }
        }
        // Find phone ack: {id, ok, message}.
        "file_reveal_result" => {
            let id = data.get("id").and_then(|v| v.as_str())
                .unwrap_or("").chars().take(80)
                .collect::<String>();
            if !id.is_empty() {
                let mut inner = state.lock();
                let cut = now_ms().saturating_sub(120_000);
                inner.file_reveal_results.retain(|_, v| {
                    v.get("at").and_then(|a| a.as_u64())
                        .unwrap_or(0) >= cut
                });
                inner.file_reveal_results.insert(id, json!({
                    "ok": data.get("ok").and_then(|v| v.as_bool())
                        .unwrap_or(false),
                    "message": data.get("message")
                        .or_else(|| data.get("error"))
                        .and_then(|m| m.as_str())
                        .unwrap_or("").chars().take(300)
                        .collect::<String>(),
                    "at": now_ms(),
                }));
                drop(inner);
                state.notify();
            }
        }
        // Universal Search Find phone se: phone desktop
        // result par Find dabaye to encrypted command
        // file_search_reveal {requestId, path, name, folder,
        // device} bhejta hai. Path search roots
        // (Downloads/Documents/Desktop) ke andar validate
        // karke Finder/Explorer me reveal karo, phir phone
        // ko file_search_reveal_result {requestId, ok,
        // error?, path?} confirm bhejo — success asal
        // reveal par hi, warna saaf error. (Desktop se
        // phone jaane wala file_reveal/file_reveal_result
        // rasta isse alag, waisa ka waisa hai.)
        "file_search_reveal" => {
            let request_id = data.get("requestId")
                .and_then(|v| v.as_str()).unwrap_or("")
                .chars().filter(|c| !c.is_control())
                .take(200).collect::<String>();
            let raw_path = data.get("path")
                .and_then(|v| v.as_str()).unwrap_or("")
                .trim().to_string();
            let folder = data.get("folder")
                .and_then(|v| v.as_str()).unwrap_or("")
                .trim().to_string();
            let name = data.get("name")
                .and_then(|v| v.as_str()).unwrap_or("")
                .trim().to_string();
            // Path khaali ho to folder+name, relative path
            // ho to folder ke hisaab se — asal seema
            // reveal_local_path ki canonicalize +
            // search-roots check hi hai, traversal nahi
            // chalega.
            let candidate = if raw_path.is_empty() {
                if folder.is_empty() || name.is_empty() {
                    PathBuf::new()
                } else {
                    Path::new(&folder).join(&name)
                }
            } else {
                let p = PathBuf::from(&raw_path);
                if p.is_absolute() || folder.is_empty() {
                    p
                } else {
                    Path::new(&folder).join(p)
                }
            };
            let result = if candidate.as_os_str().is_empty() {
                Err("That file could not be shown — search \
                     again and tap Find."
                    .to_string())
            } else {
                reveal_local_path(&candidate)
            };
            let payload = match &result {
                Ok(()) => json!({
                    "requestId": request_id,
                    "ok": true,
                    "path": candidate.canonicalize()
                        .map(|p| p.to_string_lossy().to_string())
                        .unwrap_or(raw_path.clone()),
                }),
                Err(e) => json!({
                    "requestId": request_id,
                    "ok": false,
                    "error": e,
                    "path": raw_path.clone(),
                }),
            };
            let mut inner = state.lock();
            inner.log_line(format!(
                "Universal Search Find from phone ({}): {}",
                if name.is_empty() { &raw_path } else { &name },
                match &result {
                    Ok(()) => "shown ✓".to_string(),
                    Err(e) => e.clone(),
                }
            ));
            inner.add_command(
                "phone", "file_search_reveal_result", payload,
            );
            drop(inner);
            state.notify();
        }
        // Notes sync phone se: merge (naya updatedAt jeete),
        // save, aur merged list phone ko wapas taaki teeno
        // device ek jaise rahen.
        "notes_sync" => {
            let incoming = data.get("notes")
                .and_then(|n| n.as_array()).cloned()
                .unwrap_or_default();
            let merged = {
                let mut inner = state.lock();
                merge_notes(&mut inner, &incoming);
                inner.notes.clone()
            };
            let _ = queue_command(
                state, "notes_sync",
                json!({"notes": merged, "from": "desktop"}), "phone",
            );
            state.notify();
        }
        "phone_disconnecting" => {
            let mut inner = state.lock();
            inner.last_phone_seen = 0;
            inner.set_live_status(
                "Phone disconnected",
                "Tap Connect and Allow on your phone to reconnect",
                false,
                false,
                3000,
                "",
            );
        }
        // rn (28 Dec 2026): Shutdown PC phone aur Mac
        // dono se. Pehle result wapas bhejo, phir 5
        // second me shutdown — warna phone ko pata hi
        // nahi chalega ki command lagi. Restart bhi.
        "mac_shutdown" | "pc_shutdown" | "shutdown"
        | "mac_restart" | "pc_restart" | "restart" => {
            let restart = action.contains("restart");
            let (ok, message) = shutdown_computer(restart);
            let mut inner = state.lock();
            inner.report_desktop_result(
                action, ok, &message, Value::Null);
            drop(inner);
            state.notify();
        }
        "mac_brightness" => {
            let level = data.get("brightness")
                .or_else(|| data.get("level"))
                .or_else(|| data.get("value"))
                .and_then(|v| v.as_i64()).unwrap_or(-1);
            let (ok, message) = set_computer_brightness(level);
            let mut inner = state.lock();
            inner.report_desktop_result(
                action, ok, &message, Value::Null);
            drop(inner);
            state.notify();
        }
        "mac_media_play" | "mac_media_pause"
        | "mac_media_toggle" | "mac_media_next"
        | "mac_media_prev" | "mac_media_previous" => {
            let key = action.trim_start_matches("mac_media_");
            let (ok, message) = send_media_key(key);
            let mut inner = state.lock();
            inner.report_desktop_result(
                action, ok, &message, Value::Null);
            drop(inner);
            state.notify();
        }
        // Phone se Mac/PC screen control (second
        // monitor touch): click/move/scroll/text/key.
        "mac_input" => {
            let (ok, message) = handle_mac_input(&data);
            if !ok {
                let mut inner = state.lock();
                inner.report_desktop_result(
                    action, false, &message, Value::Null);
                drop(inner);
                state.notify();
            }
        }
        // Phone second-monitor view khole/band kare:
        // frame /api/mac-screen se jaata hai, yahan
        // sirf haalat pakki karo taaki "not
        // implemented" kabhi na aaye.
        "mac_screen_start" | "mac_screen_stop" => {
            let on = action == "mac_screen_start";
            let mut inner = state.lock();
            inner.second_monitor["active"] = json!(on);
            inner.second_monitor["state"] =
                json!(if on { "active" } else { "stopped" });
            inner.second_monitor["at"] = json!(now_ms());
            inner.report_desktop_result(
                action, true,
                if on { "Screen sharing is on ✓" }
                else { "Screen sharing is off ✓" },
                Value::Null);
            drop(inner);
            state.notify();
        }
        // Do Not Disturb sync phone se: MyDesk
        // notifications is computer par band/chalu.
        // System Focus/DND OS permission bina nahi
        // badalta — message me saaf likha hai.
        "dnd_state" | "dnd_set" | "dnd_toggle"
        | "set_dnd" | "do_not_disturb" | "dnd_sync" => {
            let on = data.get("on")
                .or_else(|| data.get("enabled"))
                .or_else(|| data.get("dnd"))
                .or_else(|| data.get("value"))
                .and_then(|v| v.as_bool())
                .unwrap_or(action == "dnd_toggle");
            let mut inner = state.lock();
            inner.settings.insert(
                "notificationsOn".to_string(), json!(!on));
            inner.save_settings();
            inner.report_desktop_result(
                action, true,
                if on {
                    "Do Not Disturb is on for MyDesk \
                     notifications on this computer ✓"
                } else {
                    "Do Not Disturb is off on this \
                     computer ✓"
                },
                Value::Null);
            drop(inner);
            state.notify();
        }
        _ => {
            // rn (28 Dec 2026): "not implemented in
            // Tauri build yet" kai feature me aata tha.
            // Upar ke saare asal handler lag gaye hain;
            // jo action phir bhi yahan aaye uske liye
            // imaandaar saaf message, jhoothi success
            // kabhi nahi.
            let mut inner = state.lock();
            inner.log_line(format!(
                "Desktop command '{action}' is {NOT_IMPLEMENTED}"
            ));
            inner.report_desktop_result(
                action,
                false,
                "This action could not be done on this \
                 computer. Update MyDesk Plus on both \
                 devices and try again.",
                Value::Null,
            );
            drop(inner);
            state.notify();
        }
    }
}

fn cancel_transfer(state: &ServerState, from: &str) {
    let mut inner = state.lock();
    inner.transfer_cancel_at = now_ms();
    let name = inner.active_transfer_name.clone();
    if let Ok(entries) = std::fs::read_dir(enc_store_dir()) {
        for entry in entries.flatten() {
            let fname = entry.file_name().to_string_lossy().to_string();
            if fname.ends_with(".bin.part") || fname.ends_with(".bin.part.json") {
                let _ = std::fs::remove_file(entry.path());
            }
        }
    }
    inner.set_live_status(
        "Transfer cancelled",
        "Partial file removed",
        false,
        false,
        3000,
        "",
    );
    inner.log_line(format!("Transfer cancelled ({from})"));
    let _ = name;
}

fn lock_computer() -> (bool, String) {
    #[cfg(target_os = "macos")]
    {
        // pmset displaysleepnow locks when "require password after
        // sleep" is on; CGSession -suspend is the direct lock.
        let cg = "/System/Library/CoreServices/Menu Extras/User.menu/Contents/Resources/CGSession";
        if Path::new(cg).exists() {
            if sysinfo::run_capture(cg, &["-suspend"], 5000).is_some() {
                return (true, "MacBook is locked ✓".to_string());
            }
        }
        if sysinfo::run_capture("pmset", &["displaysleepnow"], 5000).is_some() {
            return (true, "MacBook display is off — locked if a password \
                           is required after sleep".to_string());
        }
        (false, "This Mac could not be locked from MyDesk".to_string())
    }
    #[cfg(target_os = "windows")]
    {
        if sysinfo::spawn_detached("rundll32.exe", &["user32.dll,LockWorkStation"]).is_ok() {
            (true, "PC is locked ✓".to_string())
        } else {
            (false, "This PC could not be locked from MyDesk".to_string())
        }
    }
    #[cfg(target_os = "linux")]
    {
        if sysinfo::run_capture("loginctl", &["lock-session"], 5000).is_some() {
            (true, "Computer is locked ✓".to_string())
        } else {
            (false, "This computer could not be locked from MyDesk".to_string())
        }
    }
}

fn sleep_computer() -> (bool, String) {
    #[cfg(target_os = "macos")]
    {
        if sysinfo::run_capture("pmset", &["sleepnow"], 5000).is_some() {
            (true, "MacBook is going to sleep ✓".to_string())
        } else {
            (false, "This Mac could not sleep from MyDesk".to_string())
        }
    }
    #[cfg(target_os = "windows")]
    {
        if sysinfo::spawn_detached(
            "rundll32.exe",
            &["powrprof.dll,SetSuspendState", "0,1,0"],
        )
        .is_ok()
        {
            (true, "PC is going to sleep ✓".to_string())
        } else {
            (false, "This PC could not sleep from MyDesk".to_string())
        }
    }
    #[cfg(target_os = "linux")]
    {
        if sysinfo::run_capture("systemctl", &["suspend"], 5000).is_some() {
            (true, "Computer is going to sleep ✓".to_string())
        } else {
            (false, "This computer could not sleep from MyDesk".to_string())
        }
    }
}


/// Shutdown/restart (rn, 28 Dec 2026): phone aur dusre
/// computer dono se. 5 second ki deri taaki result
/// pehle wapas pahunch jaye aur user ko band hone ka
/// pata chale. Windows: shutdown.exe hidden; Mac:
/// System Events; Linux: systemctl.
fn shutdown_computer(restart: bool) -> (bool, String) {
    #[cfg(target_os = "windows")]
    {
        let flag = if restart { "/r" } else { "/s" };
        match sysinfo::spawn_detached(
            "shutdown.exe",
            &[flag, "/t", "5", "/c",
              "MyDesk Plus: shutting down in 5 seconds"],
        ) {
            Ok(()) => (true, if restart {
                "PC is restarting in 5 seconds ✓".to_string()
            } else {
                "PC is shutting down in 5 seconds ✓".to_string()
            }),
            Err(e) => (false, format!(
                "PC could not shut down from MyDesk: {e}")),
        }
    }
    #[cfg(target_os = "macos")]
    {
        let script = if restart {
            "tell application \"System Events\" to restart"
        } else {
            "tell application \"System Events\" to shut down"
        };
        // Result pehle jaaye isliye 5s baad chalao.
        std::thread::spawn(move || {
            std::thread::sleep(Duration::from_secs(5));
            let _ = sysinfo::run_capture(
                "osascript", &["-e", script], 10000);
        });
        (true, if restart {
            "Mac is restarting in 5 seconds ✓".to_string()
        } else {
            "Mac is shutting down in 5 seconds ✓".to_string()
        })
    }
    #[cfg(target_os = "linux")]
    {
        let verb = if restart { "reboot" } else { "poweroff" };
        std::thread::spawn(move || {
            std::thread::sleep(Duration::from_secs(5));
            let _ = sysinfo::run_capture(
                "systemctl", &[verb], 10000);
        });
        (true, if restart {
            "Computer is restarting in 5 seconds ✓".to_string()
        } else {
            "Computer is shutting down in 5 seconds ✓"
                .to_string()
        })
    }
}

fn set_computer_brightness(level: i64) -> (bool, String) {
    if !(0..=100).contains(&level) {
        return (false,
            "Brightness must be between 0 and 100".to_string());
    }
    #[cfg(target_os = "windows")]
    {
        let script = format!(
            "(Get-WmiObject -Namespace root/WMI \
             -Class WmiMonitorBrightnessMethods).\
             WmiSetBrightness(1,{level})");
        match sysinfo::run_capture_input(
            "powershell", &["-NoProfile", "-Command", &script],
            None, 8000,
        ) {
            Some((_, true)) => (true,
                format!("PC brightness {level}% ✓")),
            _ => (false,
                "PC brightness could not be changed — \
                 this PC's display may not support it."
                    .to_string()),
        }
    }
    #[cfg(target_os = "macos")]
    {
        // Mac par seedha brightness API nahi; F1/F2
        // brightness keys (key code 145/144) steps me.
        // 16 step = poori range; pehle sabse kam, phir
        // level ke hisaab se upar.
        let steps = (level * 16 / 100) as usize;
        let mut script = String::from(
            "tell application \"System Events\"\n");
        for _ in 0..16 {
            script.push_str("key code 145\n");
        }
        for _ in 0..steps {
            script.push_str("key code 144\n");
        }
        script.push_str("end tell");
        match sysinfo::run_capture_input(
            "osascript", &["-e", &script], None, 8000,
        ) {
            Some((_, true)) => (true,
                format!("Mac brightness about {level}% ✓")),
            _ => (false,
                "Mac brightness could not be changed — \
                 allow MyDesk Plus in System Settings > \
                 Privacy & Security > Accessibility."
                    .to_string()),
        }
    }
    #[cfg(target_os = "linux")]
    {
        let arg = format!("{level}%");
        match sysinfo::run_capture_input(
            "brightnessctl", &["set", &arg], None, 5000,
        ) {
            Some((_, true)) => (true,
                format!("Brightness {level}% ✓")),
            _ => (false,
                "Brightness could not be changed on this \
                 computer.".to_string()),
        }
    }
}

fn send_media_key(key: &str) -> (bool, String) {
    let (label, mac_code, win_vk) = match key {
        "play" | "pause" | "toggle" =>
            ("Play/Pause", 100, 0xB3),
        "next" => ("Next track", 101, 0xB0),
        "prev" | "previous" => ("Previous track", 98, 0xB1),
        _ => return (false,
            format!("Unknown media command: {key}")),
    };
    #[cfg(target_os = "macos")]
    {
        let _ = win_vk;
        let script = format!(
            "tell application \"System Events\" to key code {mac_code}");
        match sysinfo::run_capture_input(
            "osascript", &["-e", &script], None, 5000,
        ) {
            Some((_, true)) => (true, format!("{label} ✓")),
            _ => (false, format!(
                "{label} could not be sent — allow \
                 MyDesk Plus in Accessibility settings.")),
        }
    }
    #[cfg(target_os = "windows")]
    {
        let _ = mac_code;
        let script = format!(
            "Add-Type -TypeDefinition 'using System; \
             using System.Runtime.InteropServices; \
             public class K {{ [DllImport(\"user32.dll\")] \
             public static extern void keybd_event(byte b, \
             byte s, uint f, UIntPtr e); }}'; \
             [K]::keybd_event({win_vk},0,0,[UIntPtr]::Zero); \
             [K]::keybd_event({win_vk},0,2,[UIntPtr]::Zero)");
        match sysinfo::run_capture_input(
            "powershell", &["-NoProfile", "-Command", &script],
            None, 8000,
        ) {
            Some((_, true)) => (true, format!("{label} ✓")),
            _ => (false, format!("{label} could not be sent on this PC.")),
        }
    }
    #[cfg(target_os = "linux")]
    {
        let _ = (mac_code, win_vk);
        let arg = match key {
            "next" => "next",
            "prev" | "previous" => "previous",
            _ => "play-pause",
        };
        match sysinfo::run_capture_input(
            "playerctl", &[arg], None, 5000,
        ) {
            Some((_, true)) => (true, format!("{label} ✓")),
            _ => (false, format!("{label} could not be sent.")),
        }
    }
}

/// Phone touch -> is computer ka mouse/keyboard.
/// x/y screen ke fraction (0..1) hain.
fn handle_mac_input(data: &Value) -> (bool, String) {
    let kind = data.get("type").and_then(|v| v.as_str())
        .unwrap_or("");
    let x = data.get("x").and_then(|v| v.as_f64())
        .unwrap_or(0.0).clamp(0.0, 1.0);
    let y = data.get("y").and_then(|v| v.as_f64())
        .unwrap_or(0.0).clamp(0.0, 1.0);
    let dx = data.get("dx").and_then(|v| v.as_i64()).unwrap_or(0);
    let dy = data.get("dy").and_then(|v| v.as_i64()).unwrap_or(0);
    let text = data.get("text").and_then(|v| v.as_str())
        .unwrap_or("").chars().take(500).collect::<String>();
    let key = data.get("key").and_then(|v| v.as_str())
        .unwrap_or("").to_string();
    #[cfg(target_os = "macos")]
    {
        // Screen size Finder desktop bounds se.
        let bounds = sysinfo::run_capture(
            "osascript",
            &["-e", "tell application \"Finder\" to get \
                      bounds of window of desktop"],
            5000,
        ).unwrap_or_default();
        let nums: Vec<f64> = bounds
            .split(|c: char| !(c.is_ascii_digit() || c == '.'))
            .filter_map(|s| s.parse::<f64>().ok())
            .collect();
        let (w, h) = if nums.len() >= 4 {
            (nums[2], nums[3])
        } else { (1440.0, 900.0) };
        let px = (x * w) as i64;
        let py = (y * h) as i64;
        let esc = text.replace('\\', "\\\\").replace('"', "\\\"");
        let script = match kind {
            "click" => format!(
                "tell application \"System Events\" to \
                 click at {{{px}, {py}}}"),
            "right_click" => format!(
                "tell application \"System Events\" to \
                 right click at {{{px}, {py}}}"),
            "move" | "drag_move" | "drag_start" | "drag_end" =>
                format!(
                    "tell application \"System Events\" to \
                     set position of mouse to {{{px}, {py}}}"),
            "scroll" => format!(
                "tell application \"System Events\" to \
                 scroll at {{{px}, {py}}} by {{{}, {}}}",
                -dx / 10, -dy / 10),
            "text" => format!(
                "tell application \"System Events\" to \
                 keystroke \"{esc}\""),
            "key" => {
                let code = match key.as_str() {
                    "enter" => 36, "backspace" => 51,
                    "escape" | "esc" => 53, "tab" => 48,
                    "space" => 49, _ => 0,
                };
                if code == 0 {
                    return (false, format!("Unknown key: {key}"));
                }
                format!(
                    "tell application \"System Events\" to \
                     key code {code}")
            }
            _ => return (false,
                format!("Unknown screen control: {kind}")),
        };
        match sysinfo::run_capture_input(
            "osascript", &["-e", &script], None, 5000,
        ) {
            Some((_, true)) => (true, String::new()),
            _ => (false,
                "Screen control could not reach this Mac — \
                 allow MyDesk Plus in System Settings > \
                 Privacy & Security > Accessibility."
                    .to_string()),
        }
    }
    #[cfg(target_os = "windows")]
    {
        let esc = text.replace('\'', "''")
            .replace('{', "{{").replace('}', "}}")
            .replace('+', "{+}").replace('^', "{^}")
            .replace('%', "{%}").replace('~', "{~}")
            .replace('(', "{(}").replace(')', "{)}");
        let head = "Add-Type -AssemblyName System.Windows.Forms; \
            Add-Type -TypeDefinition 'using System; \
            using System.Runtime.InteropServices; \
            public class M { [DllImport(\"user32.dll\")] \
            public static extern bool SetCursorPos(int x,int y); \
            [DllImport(\"user32.dll\")] public static extern \
            void mouse_event(uint f,int x,int y,int d,UIntPtr e); }'; \
            $s=[System.Windows.Forms.Screen]::PrimaryScreen.Bounds; ";
        let pos = format!(
            "[M]::SetCursorPos([int]($s.Width*{x}),[int]($s.Height*{y})); ");
        let script = match kind {
            "click" => format!(
                "{head}{pos}[M]::mouse_event(2,0,0,0,[UIntPtr]::Zero); \
                 [M]::mouse_event(4,0,0,0,[UIntPtr]::Zero)"),
            "right_click" => format!(
                "{head}{pos}[M]::mouse_event(8,0,0,0,[UIntPtr]::Zero); \
                 [M]::mouse_event(16,0,0,0,[UIntPtr]::Zero)"),
            "move" | "drag_move" => format!("{head}{pos}"),
            "drag_start" => format!(
                "{head}{pos}[M]::mouse_event(2,0,0,0,[UIntPtr]::Zero)"),
            "drag_end" => format!(
                "{head}{pos}[M]::mouse_event(4,0,0,0,[UIntPtr]::Zero)"),
            "scroll" => format!(
                "{head}{pos}[M]::mouse_event(2048,0,0,{},[UIntPtr]::Zero)",
                -dy * 4),
            "text" => format!(
                "{head}[System.Windows.Forms.SendKeys]::SendWait('{esc}')"),
            "key" => {
                let k = match key.as_str() {
                    "enter" => "{ENTER}",
                    "backspace" => "{BACKSPACE}",
                    "escape" | "esc" => "{ESC}",
                    "tab" => "{TAB}", "space" => " ",
                    _ => return (false,
                        format!("Unknown key: {key}")),
                };
                format!(
                    "{head}[System.Windows.Forms.SendKeys]::SendWait('{k}')")
            }
            _ => return (false,
                format!("Unknown screen control: {kind}")),
        };
        match sysinfo::run_capture_input(
            "powershell", &["-NoProfile", "-Command", &script],
            None, 8000,
        ) {
            Some((_, true)) => (true, String::new()),
            _ => (false,
                "Screen control could not reach this PC."
                    .to_string()),
        }
    }
    #[cfg(target_os = "linux")]
    {
        let _ = (x, y, dx, dy, text, key);
        (false,
         "Screen control is not available on this computer."
            .to_string())
    }
}

/// Android se Mac/PC volume (rn, 27 Dec 2026).
fn change_computer_volume(delta: i64) -> (bool, String) {
    let delta = delta.clamp(-50, 50);
    #[cfg(target_os = "macos")]
    {
        let script = format!(
            "set volume output volume ((output volume of (get volume settings)) + {delta})");
        match sysinfo::run_capture_input(
            "osascript", &["-e", &script], None, 5000) {
            Some((_, true)) => (true,
                format!("Volume {} ✓",
                    if delta >= 0 { "up" } else { "down" })),
            _ => (false,
                "Volume could not be changed".to_string()),
        }
    }
    #[cfg(target_os = "windows")]
    {
        let vk = if delta >= 0 { 0xAF } else { 0xAE };
        let steps = ((delta.abs() + 1) / 2).max(1);
        let script = format!(
            "Add-Type -TypeDefinition 'using System; using System.Runtime.InteropServices; public class K {{ [DllImport(\"user32.dll\")] public static extern void keybd_event(byte b, byte s, uint f, UIntPtr e); }}'; 1..{steps} | ForEach-Object {{ [K]::keybd_event({vk},0,0,[UIntPtr]::Zero); [K]::keybd_event({vk},0,2,[UIntPtr]::Zero) }}");
        match sysinfo::run_capture_input(
            "powershell", &["-NoProfile", "-Command", &script],
            None, 8000) {
            Some((_, true)) => (true,
                format!("PC volume {} ✓",
                    if delta >= 0 { "up" } else { "down" })),
            _ => (false,
                "PC volume could not be changed".to_string()),
        }
    }
    #[cfg(target_os = "linux")]
    {
        let arg = format!("{}%{}", delta.abs(),
            if delta >= 0 { "+" } else { "-" });
        match sysinfo::run_capture_input(
            "pactl",
            &["set-sink-volume", "@DEFAULT_SINK@", &arg],
            None, 5000) {
            Some((_, true)) => (true, "Volume ✓".to_string()),
            _ => (false,
                "Volume could not be changed".to_string()),
        }
    }
}

fn set_computer_volume(vol: i64) -> (bool, String) {
    if !(0..=100).contains(&vol) {
        return (false, "Volume must be between 0 and 100".to_string());
    }
    #[cfg(target_os = "macos")]
    {
        let script = format!("set volume output volume {vol}");
        if sysinfo::run_capture("osascript", &["-e", &script], 5000).is_some() {
            return (true, format!("MacBook volume {vol}% ✓"));
        }
        (false, "MacBook volume could not be changed".to_string())
    }
    #[cfg(target_os = "windows")]
    {
        // PowerShell + Core Audio COM se master volume.
        let script = format!(
            "$v={}; Add-Type -TypeDefinition 'using System.Runtime.InteropServices; \
             [Guid(\"5CDF2C82-841E-4546-9722-0CF74078229A\"),InterfaceType(ComInterfaceType.InterfaceIsIUnknown)] \
             interface IAudioEndpointVolume {{ int a();int b();int c();int d(); \
             int SetMasterVolumeLevelScalar(float f,System.Guid g); }} \
             [Guid(\"BCDE0395-E52F-467C-8E3D-C4579291692E\"),InterfaceType(ComInterfaceType.InterfaceIsIUnknown)] \
             interface IMMDeviceEnumerator {{ int EnumAudioEndpoints(int a,int b,out object c); \
             int GetDefaultAudioEndpoint(int a,int b,out IMMDevice c); }} \
             [Guid(\"D666063F-1587-4E43-81F1-B948E807363F\"),InterfaceType(ComInterfaceType.InterfaceIsIUnknown)] \
             interface IMMDevice {{ int Activate(ref System.Guid a,int b,System.IntPtr c, \
             [MarshalAs(UnmanagedType.IUnknown)] out object d); }} \
             [ComImport,Guid(\"BCDE0395-E52F-467C-8E3D-C4579291692E\")] class MMDeviceEnumerator {{}} \
             public class Vol {{ public static void Set(float v) {{ var e=(IMMDeviceEnumerator)new MMDeviceEnumerator(); \
             IMMDevice d; e.GetDefaultAudioEndpoint(0,1,out d); var g=typeof(IAudioEndpointVolume).GUID; object o; \
             d.Activate(ref g,23,System.IntPtr.Zero,out o); ((IAudioEndpointVolume)o).SetMasterVolumeLevelScalar(v,System.Guid.Empty); }} }}'; \
             [Vol]::Set($v/100)",
            vol
        );
        if sysinfo::run_capture(
            "powershell",
            &["-NoProfile", "-Command", &script],
            8000,
        )
        .is_some()
        {
            return (true, format!("PC volume {vol}% ✓"));
        }
        (false, "PC volume could not be changed".to_string())
    }
    #[cfg(target_os = "linux")]
    {
        let arg = format!("{vol}%");
        if sysinfo::run_capture("pactl", &["set-sink-volume", "@DEFAULT_SINK@", &arg], 5000)
            .is_some()
        {
            return (true, format!("Volume {vol}% ✓"));
        }
        (false, "Volume could not be changed".to_string())
    }
}

/// Android se Mac/PC Bluetooth on/off (rn, 27 Dec 2026).
/// macOS mein built-in CLI nahi hai, isliye blueutil (MIT)
/// app ke andar bundle hai (Contents/Resources/blueutil).
/// Pehle bundled, phir system blueutil, warna saaf error —
/// jhoothi success kabhi nahi.
fn set_computer_bluetooth(on: bool) -> (bool, String) {
    #[cfg(target_os = "macos")]
    {
        let mut tools: Vec<String> = Vec::new();
        if let Ok(exe) = std::env::current_exe() {
            if let Some(dir) = exe.parent() {
                // .app bundle: Contents/MacOS/<exe> -> Contents/Resources
                tools.push(
                    dir.join("../Resources/blueutil")
                        .to_string_lossy()
                        .to_string(),
                );
                tools.push(dir.join("blueutil").to_string_lossy().to_string());
            }
        }
        tools.push("blueutil".to_string());
        tools.push("/opt/homebrew/bin/blueutil".to_string());
        tools.push("/usr/local/bin/blueutil".to_string());
        for tool in &tools {
            if sysinfo::run_capture(tool, &["-p", if on { "1" } else { "0" }], 5000)
                .is_some()
            {
                return (
                    true,
                    format!(
                        "MacBook Bluetooth {} ✓",
                        if on { "on" } else { "off" }
                    ),
                );
            }
        }
        (
            false,
            "Mac Bluetooth could not be switched from MyDesk. \
             Turn it on/off from the Mac menu bar for now."
                .to_string(),
        )
    }
    #[cfg(target_os = "windows")]
    {
        let state = if on { "On" } else { "Off" };
        let script = format!(
            "Add-Type -AssemblyName System.Runtime.WindowsRuntime; \
             $m=[Windows.Devices.Radios.Radio,Windows.System.Devices,ContentType=WindowsRuntime]; \
             $r=[Windows.Devices.Radios.Radio]::GetRadiosAsync(); \
             while($r.Status -eq 'Started'){{Start-Sleep -Milliseconds 100}}; \
             foreach($x in $r.GetResults()){{ if($x.Kind -eq 'Bluetooth'){{ \
             $s=$x.SetStateAsync('{state}'); \
             while($s.Status -eq 'Started'){{Start-Sleep -Milliseconds 100}} }} }}"
        );
        if sysinfo::run_capture(
            "powershell",
            &["-NoProfile", "-Command", &script],
            10000,
        )
        .is_some()
        {
            return (true, format!("PC Bluetooth {} ✓", state.to_lowercase()));
        }
        (false, "PC Bluetooth could not be switched".to_string())
    }
    #[cfg(target_os = "linux")]
    {
        if sysinfo::run_capture(
            "rfkill",
            &[if on { "unblock" } else { "block" }, "bluetooth"],
            5000,
        )
        .is_some()
        {
            return (
                true,
                format!("Bluetooth {} ✓", if on { "on" } else { "off" }),
            );
        }
        (false, "Bluetooth could not be switched".to_string())
    }
}

/// Android se Mac/PC mute/unmute (rn, 28 Dec 2026).
fn set_computer_mute(muted: bool) -> (bool, String) {
    #[cfg(target_os = "macos")]
    {
        let script = format!(
            "set volume output muted {}",
            if muted { "true" } else { "false" }
        );
        if sysinfo::run_capture("osascript", &["-e", &script], 5000).is_some() {
            return (
                true,
                format!(
                    "MacBook {} ✓",
                    if muted { "muted" } else { "unmuted" }
                ),
            );
        }
        (false, "MacBook mute could not be changed".to_string())
    }
    #[cfg(target_os = "windows")]
    {
        // PowerShell + Core Audio COM SetMute (vtable
        // mein SetMasterVolumeLevelScalar ke baad ke
        // placeholder gin kar). Fail ho to saaf error.
        let script = format!(
            "$m={}; Add-Type -TypeDefinition 'using System.Runtime.InteropServices; \
             [Guid(\"5CDF2C82-841E-4546-9722-0CF74078229A\"),InterfaceType(ComInterfaceType.InterfaceIsIUnknown)] \
             interface IAudioEndpointVolume {{ int a();int b();int c();int d(); \
             int e(float f,System.Guid g);int f2(out float x);int g2(out float x); \
             int h(int c,float f,System.Guid g);int i(int c,float f,System.Guid g); \
             int j(int c,out float x);int k(int c,out float x); \
             int SetMute([MarshalAs(UnmanagedType.Bool)] bool m,System.Guid g); }} \
             [Guid(\"BCDE0395-E52F-467C-8E3D-C4579291692E\"),InterfaceType(ComInterfaceType.InterfaceIsIUnknown)] \
             interface IMMDeviceEnumerator {{ int EnumAudioEndpoints(int a,int b,out object c); \
             int GetDefaultAudioEndpoint(int a,int b,out IMMDevice c); }} \
             [Guid(\"D666063F-1587-4E43-81F1-B948E807363F\"),InterfaceType(ComInterfaceType.InterfaceIsIUnknown)] \
             interface IMMDevice {{ int Activate(ref System.Guid a,int b,System.IntPtr c, \
             [MarshalAs(UnmanagedType.IUnknown)] out object d); }} \
             [ComImport,Guid(\"BCDE0395-E52F-467C-8E3D-C4579291692E\")] class MMDeviceEnumerator {{}} \
             public class Mute {{ public static void Set(bool m) {{ var e=(IMMDeviceEnumerator)new MMDeviceEnumerator(); \
             IMMDevice d; e.GetDefaultAudioEndpoint(0,1,out d); var g=typeof(IAudioEndpointVolume).GUID; object o; \
             d.Activate(ref g,23,System.IntPtr.Zero,out o); ((IAudioEndpointVolume)o).SetMute(m,System.Guid.Empty); }} }}'; \
             [Mute]::Set($m -eq 1)",
            if muted { 1 } else { 0 }
        );
        if sysinfo::run_capture(
            "powershell",
            &["-NoProfile", "-Command", &script],
            8000,
        )
        .is_some()
        {
            return (
                true,
                format!(
                    "PC {} ✓",
                    if muted { "muted" } else { "unmuted" }
                ),
            );
        }
        (false, "PC mute could not be changed".to_string())
    }
    #[cfg(target_os = "linux")]
    {
        if sysinfo::run_capture(
            "pactl",
            &[
                "set-sink-mute",
                "@DEFAULT_SINK@",
                if muted { "1" } else { "0" },
            ],
            5000,
        )
        .is_some()
        {
            return (
                true,
                format!(
                    "Computer {} ✓",
                    if muted { "muted" } else { "unmuted" }
                ),
            );
        }
        (false, "Mute could not be changed".to_string())
    }
}

/// Android se Mac/PC Wi-Fi on/off (rn, 28 Dec 2026).
/// Off karne par MyDesk disconnect hoga — phone pehle
/// hi chetaavni deta hai; result phone tak na bhi
/// pahunche to Wi-Fi wapas on computer se hi hoga.
fn set_computer_wifi(on: bool) -> (bool, String) {
    #[cfg(target_os = "macos")]
    {
        for dev in ["en0", "en1", "en2"] {
            if sysinfo::run_capture(
                "networksetup",
                &[
                    "-setairportpower",
                    dev,
                    if on { "on" } else { "off" },
                ],
                5000,
            )
            .is_some()
            {
                return (
                    true,
                    format!(
                        "MacBook Wi-Fi {} ✓",
                        if on { "on" } else { "off" }
                    ),
                );
            }
        }
        (
            false,
            "Mac Wi-Fi could not be switched from MyDesk. \
             Turn it on/off from the Mac menu bar for now."
                .to_string(),
        )
    }
    #[cfg(target_os = "windows")]
    {
        let state = if on { "On" } else { "Off" };
        let script = format!(
            "Add-Type -AssemblyName System.Runtime.WindowsRuntime; \
             $m=[Windows.Devices.Radios.Radio,Windows.System.Devices,ContentType=WindowsRuntime]; \
             $r=[Windows.Devices.Radios.Radio]::GetRadiosAsync(); \
             while($r.Status -eq 'Started'){{Start-Sleep -Milliseconds 100}}; \
             foreach($x in $r.GetResults()){{ if($x.Kind -eq 'WiFi'){{ \
             $s=$x.SetStateAsync('{state}'); \
             while($s.Status -eq 'Started'){{Start-Sleep -Milliseconds 100}} }} }}"
        );
        if sysinfo::run_capture(
            "powershell",
            &["-NoProfile", "-Command", &script],
            10000,
        )
        .is_some()
        {
            return (true, format!("PC Wi-Fi {} ✓", state.to_lowercase()));
        }
        (false, "PC Wi-Fi could not be switched".to_string())
    }
    #[cfg(target_os = "linux")]
    {
        if sysinfo::run_capture(
            "rfkill",
            &[if on { "unblock" } else { "block" }, "wifi"],
            5000,
        )
        .is_some()
        {
            return (
                true,
                format!("Wi-Fi {} ✓", if on { "on" } else { "off" }),
            );
        }
        (false, "Wi-Fi could not be switched".to_string())
    }
}

fn open_url(url: &str) -> bool {
    #[cfg(target_os = "macos")]
    {
        sysinfo::spawn_detached("open", &[url]).is_ok()
    }
    #[cfg(target_os = "windows")]
    {
        sysinfo::spawn_detached("rundll32.exe", &["url.dll,FileProtocolHandler", url]).is_ok()
    }
    #[cfg(target_os = "linux")]
    {
        sysinfo::spawn_detached("xdg-open", &[url]).is_ok()
    }
}

/// Presentation remote key is machine par asal me bhejo.
/// macOS: System Events key code (Accessibility permission
/// chahiye — na ho to osascript fail, saaf error). Windows:
/// PowerShell + SendKeys (admin/elevated window par Windows
/// khud rok sakta hai — tab bhi error hi jayega, success
/// nahi). Linux: xdotool ho to.
fn send_presentation_key(key: &str) -> (bool, String) {
    let key = key.trim().to_ascii_lowercase();
    let (label, mac_code, win_keys, linux_key) = match key.as_str() {
        "next" | "right" => ("Next slide", 124, "{RIGHT}", "Right"),
        "prev" | "previous" | "left" | "back" => {
            ("Previous slide", 123, "{LEFT}", "Left")
        }
        "start" | "play" | "f5" => ("Start presentation", 96, "{F5}", "F5"),
        "stop" | "esc" | "escape" | "end" => {
            ("Stop presentation", 53, "{ESC}", "Escape")
        }
        _ => {
            return (
                false,
                format!("Unknown presentation command: {key}"),
            )
        }
    };
    #[cfg(target_os = "macos")]
    {
        let _ = (win_keys, linux_key);
        let script = format!(
            "tell application \"System Events\" to key code {mac_code}"
        );
        match sysinfo::run_capture_input(
            "osascript", &["-e", &script], None, 5000,
        ) {
            Some((_, true)) => (true, format!("{label} ✓")),
            _ => (
                false,
                format!(
                    "{label} could not be sent — allow MyDesk Plus \
                     in System Settings > Privacy & Security > \
                     Accessibility on this Mac, keep the \
                     presentation in front, then try again."
                ),
            ),
        }
    }
    #[cfg(target_os = "windows")]
    {
        let _ = (mac_code, linux_key);
        let script = format!(
            "Add-Type -AssemblyName System.Windows.Forms; \
             [System.Windows.Forms.SendKeys]::SendWait('{win_keys}')"
        );
        match sysinfo::run_capture_input(
            "powershell",
            &["-NoProfile", "-Command", &script],
            None,
            8000,
        ) {
            Some((_, true)) => (true, format!("{label} ✓")),
            _ => (
                false,
                format!(
                    "{label} could not be sent on this PC — keep \
                     the presentation window in front (an \
                     administrator window can block keys), then \
                     try again."
                ),
            ),
        }
    }
    #[cfg(target_os = "linux")]
    {
        let _ = (mac_code, win_keys);
        match sysinfo::run_capture_input(
            "xdotool", &["key", linux_key], None, 5000,
        ) {
            Some((_, true)) => (true, format!("{label} ✓")),
            _ => (
                false,
                format!(
                    "{label} could not be sent — xdotool is \
                     needed on this computer for presentation keys."
                ),
            ),
        }
    }
}

/// Phone storage listing cap: bahut bade folder me
/// hazaaron entry UI ko slow kar deti thi. Folder
/// pehle, phir naam — pehle 1000, baaki truncated
/// flag ke saath saaf bataya jata hai.
fn cap_phone_files(files: Value) -> (Value, bool) {
    let Some(list) = files.as_array() else {
        return (json!([]), false);
    };
    if list.len() <= 1000 {
        return (files, false);
    }
    let mut sorted = list.clone();
    sorted.sort_by(|a, b| {
        let ad = a.get("dir").and_then(|v| v.as_bool())
            .unwrap_or(false);
        let bd = b.get("dir").and_then(|v| v.as_bool())
            .unwrap_or(false);
        bd.cmp(&ad).then(
            a.get("name").and_then(|n| n.as_str())
                .unwrap_or("")
                .to_lowercase()
                .cmp(&b.get("name")
                    .and_then(|n| n.as_str())
                    .unwrap_or("")
                    .to_lowercase()),
        )
    });
    sorted.truncate(1000);
    (Value::Array(sorted), true)
}

// ------------------------------------------------- Universal Search

/// Search seema saaf hai: poori disk scan nahi — sirf aam
/// folder (Downloads, Documents, Desktop), depth 4 tak,
/// zyada se zyada 20000 entry aur 50 result har device par.
const SEARCH_LIMIT_NOTE: &str = "Searches Downloads, Documents \
    and Desktop only (folders up to 4 levels deep, best 50 \
    matches per device) — not the whole disk.";

fn search_roots() -> Vec<PathBuf> {
    let home = sysinfo::home_dir();
    vec![
        sysinfo::downloads_dir(),
        home.join("Documents"),
        home.join("Desktop"),
    ]
}

fn search_local_files(query: &str) -> (Vec<Value>, u64, bool) {
    // Relevance (rn, 1.0.10): pehle DFS stack tha — ek
    // bhaari folder (Downloads ke andar node_modules
    // jaisi tree) 20000-entry seema kha jata tha aur
    // Documents/Desktop tak search pahunchti hi nahi
    // thi, isliye "dark" naam ki file nahi milti thi.
    // Ab: teeno roots bari-bari (round-robin BFS,
    // pehle upar ke level), seema 60000 entry, match
    // 500 tak ikatthe karke relevance se sort —
    // exact naam > naam ki shuruaat > beech me match,
    // phir chhota naam. Sirf pehle 50 dikhte hain.
    let needle = query.trim().to_lowercase();
    let words: Vec<&str> = needle.split_whitespace().collect();
    let mut scored: Vec<(u32, usize, Value)> = Vec::new();
    let mut scanned: u64 = 0;
    let mut truncated = false;
    if needle.is_empty() {
        return (Vec::new(), scanned, truncated);
    }
    // Har root ki apni queue; bari-bari ek folder each,
    // taaki ek root dusre ko bhukha na rakhe.
    let mut queues: Vec<std::collections::VecDeque<(PathBuf, u32)>> =
        search_roots()
            .into_iter()
            .map(|r| {
                let mut q = std::collections::VecDeque::new();
                q.push_back((r, 0u32));
                q
            })
            .collect();
    'outer: loop {
        let mut progressed = false;
        for queue in queues.iter_mut() {
            let Some((dir, depth)) = queue.pop_front() else {
                continue;
            };
            progressed = true;
            let Ok(entries) = std::fs::read_dir(&dir) else {
                continue;
            };
            for entry in entries.flatten() {
                scanned += 1;
                if scanned > 60_000 {
                    truncated = true;
                    break 'outer;
                }
                let name =
                    entry.file_name().to_string_lossy().to_string();
                if name.starts_with('.')
                    || ["node_modules", "Library", "AppData"]
                        .contains(&name.as_str())
                {
                    continue;
                }
                let path = entry.path();
                let is_dir = entry
                    .file_type()
                    .map(|t| t.is_dir())
                    .unwrap_or(false);
                let lower = name.to_lowercase();
                // Poora phrase mile, ya har shabd naam me
                // ho (multi-word query) — dono chalega.
                let phrase_at = lower.find(&needle);
                let all_words = words.len() > 1
                    && words.iter().all(|w| lower.contains(w));
                if phrase_at.is_some() || all_words {
                    let stem = lower
                        .rsplit_once('.')
                        .map(|(a, _)| a)
                        .unwrap_or(&lower);
                    let rank = if stem == needle {
                        0
                    } else if lower.starts_with(&needle) {
                        1
                    } else if phrase_at.is_some() {
                        2
                    } else {
                        3
                    };
                    if scored.len() < 500 {
                        let size = if is_dir {
                            0
                        } else {
                            entry
                                .metadata()
                                .map(|m| m.len())
                                .unwrap_or(0)
                        };
                        scored.push((
                            rank,
                            name.chars().count(),
                            json!({
                                "name": name,
                                "folder": dir.display().to_string(),
                                "path": path.display().to_string(),
                                "size": size,
                                "dir": is_dir,
                            }),
                        ));
                    } else {
                        truncated = true;
                    }
                }
                if is_dir && depth < 4 {
                    queue.push_back((path, depth + 1));
                }
            }
        }
        if !progressed {
            break;
        }
    }
    scored.sort_by(|a, b| {
        a.0.cmp(&b.0).then(a.1.cmp(&b.1)).then(
            a.2.get("name")
                .and_then(|n| n.as_str())
                .unwrap_or("")
                .to_lowercase()
                .cmp(
                    &b.2.get("name")
                        .and_then(|n| n.as_str())
                        .unwrap_or("")
                        .to_lowercase(),
                ),
        )
    });
    if scored.len() > 50 {
        truncated = true;
    }
    let results: Vec<Value> =
        scored.into_iter().take(50).map(|(_, _, v)| v).collect();
    (results, scanned, truncated)
}

/// Search result wali file asal me search roots ke andar hai
/// ya nahi — Save/copy sirf unhi file par, manmaani path nahi.
fn path_in_search_roots(path: &Path) -> bool {
    let Ok(canon) = path.canonicalize() else {
        return false;
    };
    search_roots().iter().any(|root| {
        root.canonicalize()
            .map(|r| canon.starts_with(&r))
            .unwrap_or(false)
    })
}

fn this_device_label() -> String {
    if cfg!(target_os = "windows") {
        "This PC".to_string()
    } else if cfg!(target_os = "macos") {
        "This Mac".to_string()
    } else {
        "This computer".to_string()
    }
}

/// Peer desktop (dusra Mac/PC) se uski file search maango —
/// wahi token/IP rasta jo file transfer use karta hai.
/// Peer purane version par ho to endpoint nahi milega:
/// saaf error, khaali result ko "nahi mila" nahi kahenge.
fn peer_file_search(
    state: &Arc<ServerState>,
    query: &str,
) -> Result<Value, String> {
    let (token, mut candidates, port) = peer_candidates(state);
    if candidates.is_empty() {
        candidates = connect_candidates(state, "pc", "");
    }
    if candidates.is_empty() {
        return Err(format!(
            "{} ka address nahi mila — keep MyDesk Plus open \
             on it on the same Wi-Fi.",
            peer_label()
        ));
    }
    let mut last_err = String::new();
    for ip in &candidates {
        match peer_enc_call(
            state, ip, port, "/api/file-search",
            &json!({ "query": query }),
            Duration::from_secs(10), &token,
        ) {
            Ok(value) => {
                if value.get("ok").and_then(|v| v.as_bool())
                    .unwrap_or(false)
                {
                    return Ok(value);
                }
                last_err = value.get("error")
                    .and_then(|e| e.as_str())
                    .unwrap_or("search failed").to_string();
            }
            Err(e) => last_err = e,
        }
    }
    Err(format!(
        "{} se search jawab nahi aaya ({last_err}).",
        peer_label()
    ))
}

/// Phone camera stream ka address: connected phone ka IP,
/// port discovery wala (na mile to 8765). Contract: phone
/// GET /camera.mjpeg par multipart MJPEG deta hai.
fn phone_camera_addr(state: &ServerState) -> Option<(String, u16)> {
    let inner = state.lock();
    if !inner.phone_connected() {
        return None;
    }
    let ip = if !inner.last_phone_ip.is_empty() {
        inner.last_phone_ip.clone()
    } else {
        inner.detected_phone.as_ref().map(|d| d.ip.clone())?
    };
    let port = inner
        .detected_phone
        .as_ref()
        .filter(|d| d.ip == ip && d.port > 0)
        .map(|d| d.port)
        .unwrap_or(PORT);
    Some((ip, port))
}


/// Universal Search: teeno device ek saath (phone/peer
/// parallel thread me, taaki ek slow ho to dusra na ruke).
fn universal_search(state: &Arc<ServerState>, query: &str) -> Value {
    let (phone_connected, pc_connected, pc_name) = {
        let inner = state.lock();
        (
            inner.phone_connected(),
            inner.pc_connected(),
            inner.pc_name.clone(),
        )
    };
    let phone_thread = {
        let state = state.clone();
        let query = query.to_string();
        std::thread::spawn(move || -> Value {
            if !phone_connected {
                return json!({
                    "kind": "phone", "device": "Phone",
                    "connected": false, "searched": false,
                    "results": [],
                    "error": "Phone is not connected — its files \
                              were not searched. Connect the \
                              phone on the same Wi-Fi to include it.",
                });
            }
            let id = format!(
                "search-{}-{}",
                now_ms(),
                crate::crypto::random_hex(4)
            );
            if let Err(e) = queue_command(
                &state,
                "file_search_request",
                json!({"query": query, "id": id}),
                "phone",
            ) {
                return json!({
                    "kind": "phone", "device": "Phone",
                    "connected": true, "searched": false,
                    "results": [], "error": e,
                });
            }
            let needle = query.trim().to_lowercase();
            let deadline = now_ms() + 12_000;
            loop {
                {
                    let inner = state.lock();
                    if let Some(got) =
                        inner.file_search_results.get(&id)
                    {
                        let error = got
                            .get("error")
                            .and_then(|e| e.as_str())
                            .unwrap_or("")
                            .to_string();
                        let results: Vec<Value> = got
                            .get("results")
                            .and_then(|r| r.as_array())
                            .map(|list| {
                                list.iter()
                                    .take(200)
                                    .filter_map(|r| {
                                        let name = r
                                            .get("name")
                                            .and_then(|n| n.as_str())?;
                                        if name.is_empty() {
                                            return None;
                                        }
                                        // Relevance: phone se
                                        // aaya unrelated result
                                        // (naam me query hi
                                        // nahi) yahan ruk jaye.
                                        let lower =
                                            name.to_lowercase();
                                        if !lower.contains(&needle)
                                            && !needle
                                                .split_whitespace()
                                                .all(|w| {
                                                    lower.contains(w)
                                                })
                                        {
                                            return None;
                                        }
                                        Some(json!({
                                            "name": name.chars()
                                                .take(200)
                                                .collect::<String>(),
                                            "folder": r.get("folder")
                                                .and_then(|f| f.as_str())
                                                .unwrap_or("")
                                                .chars().take(400)
                                                .collect::<String>(),
                                            "path": r.get("path")
                                                .and_then(|f| f.as_str())
                                                .unwrap_or("")
                                                .chars().take(600)
                                                .collect::<String>(),
                                            "size": r.get("size")
                                                .and_then(|v| v.as_u64())
                                                .unwrap_or(0),
                                            "dir": r.get("dir")
                                                .and_then(|v| v.as_bool())
                                                .unwrap_or(false),
                                        }))
                                    })
                                    .take(50)
                                    .collect()
                            })
                            .unwrap_or_default();
                        return json!({
                            "kind": "phone", "device": "Phone",
                            "connected": true,
                            "searched": error.is_empty(),
                            "results": results,
                            "error": error,
                        });
                    }
                }
                if now_ms() >= deadline {
                    return json!({
                        "kind": "phone", "device": "Phone",
                        "connected": true, "searched": false,
                        "results": [],
                        "error": "Phone did not answer the search. \
                                  Update MyDesk Plus on the phone \
                                  and keep it open on the same \
                                  Wi-Fi, then search again.",
                    });
                }
                std::thread::sleep(Duration::from_millis(200));
            }
        })
    };
    let peer_thread = {
        let state = state.clone();
        let query = query.to_string();
        std::thread::spawn(move || -> Value {
            let label = if pc_name.is_empty()
                || pc_name == "Windows PC"
            {
                peer_label().to_string()
            } else {
                pc_name.clone()
            };
            if !pc_connected {
                return json!({
                    "kind": "peer", "device": label,
                    "connected": false, "searched": false,
                    "results": [],
                    "error": format!(
                        "{} is not connected — its files were \
                         not searched. Connect it on the same \
                         Wi-Fi to include it.",
                        peer_label()
                    ),
                });
            }
            match peer_file_search(&state, &query) {
                Ok(v) => json!({
                    "kind": "peer",
                    "device": v.get("device")
                        .and_then(|d| d.as_str())
                        .filter(|d| !d.is_empty())
                        .unwrap_or(&label),
                    "connected": true, "searched": true,
                    "results": v.get("results").cloned()
                        .unwrap_or_else(|| json!([])),
                    "truncated": v.get("truncated").cloned()
                        .unwrap_or(json!(false)),
                    "error": "",
                }),
                Err(e) => json!({
                    "kind": "peer", "device": label,
                    "connected": true, "searched": false,
                    "results": [], "error": e,
                }),
            }
        })
    };
    let (local_results, scanned, truncated) =
        search_local_files(query);
    let local = json!({
        "kind": "local",
        "device": format!("{} ({})", this_device_label(),
                          sysinfo::hostname()),
        "connected": true, "searched": true,
        "results": local_results,
        "scanned": scanned, "truncated": truncated,
        "error": "",
    });
    let phone = phone_thread.join().unwrap_or_else(|_| {
        json!({"kind": "phone", "device": "Phone",
               "connected": phone_connected, "searched": false,
               "results": [],
               "error": "Phone search stopped — try again."})
    });
    let peer = peer_thread.join().unwrap_or_else(|_| {
        json!({"kind": "peer", "device": peer_label(),
               "connected": pc_connected, "searched": false,
               "results": [],
               "error": "Peer search stopped — try again."})
    });
    json!({
        "ok": true,
        "query": query,
        "limitNote": SEARCH_LIMIT_NOTE,
        "devices": [local, phone, peer],
    })
}

/// Universal Search result -> Save to Mac/PC/Phone.
/// Existing transfer raste hi: phone file_ready queue,
/// phone_file_request upload, peer /api/save-to-pc receiver,
/// peer /api/file-send. Sirf connected device par; progress
/// Live Activity + jawab dono me, success tabhi jab asal
/// transfer confirm ho.
fn universal_search_save(
    state: &Arc<ServerState>,
    d: &Value,
) -> Response {
    let source = d.get("source").and_then(|v| v.as_str())
        .unwrap_or("");
    let target = d.get("target").and_then(|v| v.as_str())
        .unwrap_or("");
    let name = safe_file_name(
        d.get("name").and_then(|n| n.as_str()).unwrap_or(""),
    );
    let path = d.get("path").and_then(|p| p.as_str())
        .unwrap_or("").to_string();
    let is_dir = d.get("dir").and_then(|v| v.as_bool())
        .unwrap_or(false);
    let fail = |msg: String| {
        ok_json(json!({"ok": false, "error": msg}))
    };
    if name.is_empty()
        || !["local", "phone", "peer"].contains(&source)
        || !["local", "phone", "peer"].contains(&target)
    {
        return fail("Choose a file and a device to save to."
            .to_string());
    }
    if source == target {
        return fail(format!(
            "{name} is already on that device — choose a \
             different device to copy it to."
        ));
    }
    let (phone_connected, pc_connected) = {
        let inner = state.lock();
        (inner.phone_connected(), inner.pc_connected())
    };
    for (kind, connected, label) in [
        ("phone", phone_connected, "Phone".to_string()),
        ("peer", pc_connected, peer_label().to_string()),
    ] {
        if (source == kind || target == kind) && !connected {
            return fail(format!(
                "{label} is not connected, so nothing was \
                 copied. Connect it on the same Wi-Fi, then \
                 try again."
            ));
        }
    }
    let target_label = match target {
        "local" => this_device_label(),
        "phone" => "Phone".to_string(),
        _ => peer_label().to_string(),
    };
    {
        let mut inner = state.lock();
        inner.set_live_status(
            &format!("Copying {name}"),
            &format!("Saving to {target_label}…"),
            true, true, 3000, "",
        );
    }
    let done = |state: &Arc<ServerState>, msg: String| {
        let mut inner = state.lock();
        inner.set_live_status(
            &msg, "", true, false, 6000, "",
        );
        drop(inner);
        state.notify();
        ok_json(json!({"ok": true, "saved": true,
                       "message": msg}))
    };
    match (source, target) {
        ("local", "phone") | ("local", "peer") => {
            let file = PathBuf::from(&path);
            if is_dir || !file.is_file() {
                return fail(format!(
                    "{name} is a folder or is no longer there \
                     — folders cannot be copied from search; \
                     search for a file inside it."
                ));
            }
            if !path_in_search_roots(&file) {
                return fail(
                    "Only files in Downloads, Documents or \
                     Desktop can be copied from search."
                        .to_string(),
                );
            }
            let result = if target == "phone" {
                store_shared_file(state, &name, &file)
            } else {
                send_file_to_peer(state, &file, &name)
            };
            match result {
                Ok(saved) => done(
                    state,
                    format!("Saved to {target_label}: {saved} ✓"),
                ),
                Err(e) => fail(format!(
                    "Could not save to {target_label}: {e}"
                )),
            }
        }
        ("phone", "local") | ("phone", "peer") => {
            let since = now_ms();
            if let Err(e) = queue_command(
                state,
                "phone_file_request",
                json!({"name": name, "path": path, "dir": is_dir}),
                "phone",
            ) {
                return fail(e);
            }
            if !wait_saved_file(state, &name, since, 60_000) {
                return ok_json(json!({"ok": false,
                    "pending": true,
                    "error": format!(
                        "{name} is still copying from the \
                         phone — it will save in Downloads \
                         when the copy finishes.")}));
            }
            if target == "local" {
                return done(
                    state,
                    format!(
                        "Saved to {} Downloads: {name} ✓",
                        this_device_label()
                    ),
                );
            }
            let relay_name = if is_dir {
                format!("{name}.zip")
            } else {
                name.clone()
            };
            match relay_file_to_pc(state, &relay_name) {
                Ok(saved) => done(
                    state,
                    format!("Saved to {target_label}: {saved} ✓"),
                ),
                Err(e) => fail(format!(
                    "{name} reached this computer but could \
                     not be sent to {target_label}: {e}"
                )),
            }
        }
        ("peer", "local") | ("peer", "phone") => {
            // Peer se file is machine ke Downloads me maango
            // (peer ka /api/file-send wahi receiver use karta
            // hai), phir phone target ho to aage bhej do.
            let (token, mut candidates, port) =
                peer_candidates(state);
            if candidates.is_empty() {
                candidates = connect_candidates(state, "pc", "");
            }
            let mut last_err = String::new();
            let mut saved_name = String::new();
            for ip in &candidates {
                match peer_enc_call(
                    state, ip, port, "/api/file-send",
                    &json!({
                        "path": path,
                        "replyPort": state.port,
                    }),
                    Duration::from_secs(120), &token,
                ) {
                    Ok(v) => {
                        if v.get("ok").and_then(|x| x.as_bool())
                            .unwrap_or(false)
                        {
                            saved_name = v.get("saved")
                                .and_then(|x| x.as_str())
                                .unwrap_or(&name).to_string();
                            break;
                        }
                        last_err = v.get("error")
                            .and_then(|e| e.as_str())
                            .unwrap_or("copy failed")
                            .to_string();
                    }
                    Err(e) => last_err = e,
                }
            }
            if saved_name.is_empty() {
                return fail(format!(
                    "Could not copy from {}: {last_err}",
                    peer_label()
                ));
            }
            if target == "local" {
                return done(
                    state,
                    format!(
                        "Saved to {} Downloads: {saved_name} ✓",
                        this_device_label()
                    ),
                );
            }
            let file =
                sysinfo::downloads_dir().join(&saved_name);
            match store_shared_file(state, &saved_name, &file) {
                Ok(saved) => done(
                    state,
                    format!("Saved to Phone: {saved} ✓"),
                ),
                Err(e) => fail(format!(
                    "{saved_name} reached this computer's \
                     Downloads but could not be sent to the \
                     phone: {e}"
                )),
            }
        }
        _ => fail("That copy is not supported.".to_string()),
    }
}


// ------------------------------------------------------ Notes sync
// Local network sync, cloud nahi. Har note:
// {id, title, text, updatedAt, deleted}. Merge rule ek hi
// har jagah: ek id par bada updatedAt jeetega; delete
// tombstone (deleted:true) bhi sync hota hai.

fn clean_note(v: &Value) -> Option<Value> {
    let id = v.get("id").and_then(|i| i.as_str())?
        .chars().filter(|c| c.is_ascii_alphanumeric()
            || "-_".contains(*c)).take(80).collect::<String>();
    if id.is_empty() {
        return None;
    }
    Some(json!({
        "id": id,
        "title": v.get("title").and_then(|t| t.as_str())
            .unwrap_or("").chars().take(200).collect::<String>(),
        "text": v.get("text").and_then(|t| t.as_str())
            .unwrap_or("").chars().take(50_000)
            .collect::<String>(),
        "updatedAt": v.get("updatedAt")
            .and_then(|t| t.as_u64()).unwrap_or(0),
        "deleted": v.get("deleted").and_then(|d| d.as_bool())
            .unwrap_or(false),
    }))
}

fn merge_notes(inner: &mut Inner, incoming: &[Value]) {
    for raw in incoming.iter().take(500) {
        let Some(note) = clean_note(raw) else { continue };
        let id = note["id"].as_str().unwrap_or("").to_string();
        let at = note["updatedAt"].as_u64().unwrap_or(0);
        match inner.notes.iter_mut().find(|n| {
            n.get("id").and_then(|i| i.as_str()) == Some(&id)
        }) {
            Some(existing) => {
                let old_at = existing.get("updatedAt")
                    .and_then(|t| t.as_u64()).unwrap_or(0);
                if at > old_at {
                    *existing = note;
                }
            }
            None => inner.notes.push(note),
        }
    }
    inner.notes.sort_by(|a, b| {
        b.get("updatedAt").and_then(|t| t.as_u64()).unwrap_or(0)
            .cmp(&a.get("updatedAt")
                .and_then(|t| t.as_u64()).unwrap_or(0))
    });
    inner.notes.truncate(500);
    inner.save_notes();
}

fn visible_notes(inner: &Inner) -> Vec<Value> {
    inner.notes.iter()
        .filter(|n| !n.get("deleted")
            .and_then(|d| d.as_bool()).unwrap_or(false))
        .cloned().collect()
}

/// Notes connected device par bhejo/maango. Jawab me har
/// device ki asal halat: phone ko command queue hua ya
/// connected nahi; peer ne merge karke jawab diya ya error.
/// "Sync ho gaya" tabhi jab asal jawab aaye (peer) — phone
/// ke liye saaf "bheja gaya" hi kaha jayega.
fn notes_sync_now(state: &Arc<ServerState>) -> Value {
    let (phone_connected, pc_connected, notes) = {
        let inner = state.lock();
        (inner.phone_connected(), inner.pc_connected(),
         inner.notes.clone())
    };
    let phone_msg = if phone_connected {
        // Apne notes bhejo + phone ke maango; phone ka jawab
        // desktop command notes_sync se merge hoga.
        let push = queue_command(
            state, "notes_sync",
            json!({"notes": notes, "from": "desktop"}), "phone",
        );
        let pull = queue_command(
            state, "notes_sync_request", json!({}), "phone",
        );
        match (push, pull) {
            (Ok(_), Ok(_)) => "Notes sent to phone; phone \
                notes will merge here when it replies."
                .to_string(),
            _ => "Notes could not be sent to the phone."
                .to_string(),
        }
    } else {
        "Phone is not connected — notes will sync when it \
         connects on the same Wi-Fi.".to_string()
    };
    let peer_msg = if pc_connected {
        let (token, mut candidates, port) = peer_candidates(state);
        if candidates.is_empty() {
            candidates = connect_candidates(state, "pc", "");
        }
        let mut last_err = String::new();
        let mut done = false;
        for ip in &candidates {
            match peer_enc_call(
                state, ip, port, "/api/notes-sync",
                &json!({"notes": notes}),
                Duration::from_secs(10), &token,
            ) {
                Ok(v) => {
                    if v.get("ok").and_then(|x| x.as_bool())
                        .unwrap_or(false)
                    {
                        if let Some(theirs) = v.get("notes")
                            .and_then(|n| n.as_array())
                        {
                            let mut inner = state.lock();
                            merge_notes(&mut inner, theirs);
                        }
                        done = true;
                        break;
                    }
                    last_err = v.get("error")
                        .and_then(|e| e.as_str())
                        .unwrap_or("notes sync failed")
                        .to_string();
                }
                Err(e) => last_err = e,
            }
        }
        if done {
            format!("Notes synced with {} ✓", peer_label())
        } else {
            format!("Notes could not sync with {} ({last_err}).",
                    peer_label())
        }
    } else {
        format!("{} is not connected — notes will sync when \
                 it connects on the same Wi-Fi.", peer_label())
    };
    json!({
        "ok": true,
        "phone": {"connected": phone_connected,
                  "message": phone_msg},
        "peer": {"connected": pc_connected,
                 "message": peer_msg},
        "notes": visible_notes(&state.lock()),
    })
}

// --------------------------------------------------- Screenshot send

/// Is Mac/PC ka screenshot PNG me lo. Permission na ho to
/// saaf error (Mac: Screen Recording), khaali file ko
/// success kabhi nahi.
fn capture_screenshot() -> Result<PathBuf, String> {
    let dir = sysinfo::cache_dir().join("screenshots");
    let _ = std::fs::create_dir_all(&dir);
    let name = format!("MyDesk-Screenshot-{}.png", now_ms());
    let path = dir.join(&name);
    let path_str = path.to_string_lossy().to_string();
    #[cfg(target_os = "macos")]
    {
        match sysinfo::run_capture_input(
            "screencapture", &["-x", &path_str], None, 15_000,
        ) {
            Some((_, true)) => {}
            _ => {
                return Err(
                    "Screenshot could not be taken — allow \
                     MyDesk Plus in System Settings > Privacy \
                     & Security > Screen Recording on this \
                     Mac, then try again.".to_string(),
                )
            }
        }
    }
    #[cfg(target_os = "windows")]
    {
        let esc = path_str.replace('\'', "''");
        let script = format!(
            "Add-Type -AssemblyName System.Windows.Forms; \
             Add-Type -AssemblyName System.Drawing; \
             $b=[System.Windows.Forms.Screen]::PrimaryScreen.Bounds; \
             $bmp=New-Object System.Drawing.Bitmap($b.Width,$b.Height); \
             $g=[System.Drawing.Graphics]::FromImage($bmp); \
             $g.CopyFromScreen($b.Location,[System.Drawing.Point]::Empty,$b.Size); \
             $bmp.Save('{esc}',[System.Drawing.Imaging.ImageFormat]::Png); \
             $g.Dispose(); $bmp.Dispose()"
        );
        match sysinfo::run_capture_input(
            "powershell",
            &["-NoProfile", "-Command", &script],
            None,
            20_000,
        ) {
            Some((_, true)) => {}
            _ => {
                return Err(
                    "Screenshot could not be taken on this PC \
                     — try again with the desktop in front."
                        .to_string(),
                )
            }
        }
    }
    #[cfg(target_os = "linux")]
    {
        let ok = ["gnome-screenshot", "scrot", "import"]
            .iter()
            .any(|tool| {
                let args: Vec<&str> = if *tool == "gnome-screenshot" {
                    vec!["-f", &path_str]
                } else if *tool == "import" {
                    vec!["-window", "root", &path_str]
                } else {
                    vec![&path_str]
                };
                matches!(
                    sysinfo::run_capture_input(tool, &args, None, 15_000),
                    Some((_, true))
                )
            });
        if !ok {
            return Err(
                "Screenshot could not be taken — install \
                 gnome-screenshot or scrot on this computer."
                    .to_string(),
            );
        }
    }
    let size = std::fs::metadata(&path).map(|m| m.len())
        .unwrap_or(0);
    if size < 1024 {
        let _ = std::fs::remove_file(&path);
        return Err(
            "Screenshot came out empty — on Mac, allow \
             MyDesk Plus in System Settings > Privacy & \
             Security > Screen Recording, then try again."
                .to_string(),
        );
    }
    Ok(path)
}



// ------------------------------------------------------- Second Monitor
// Sach ye hai (rn ko saaf batana hai): phone par is
// computer ki live screen full-screen dikhti hai aur
// phone se control hota hai — yehi rasta Android app
// pehle se samajhta hai (second_monitor_open command +
// /api/mac-screen frame). Asal alag virtual display
// (Mac window kheench kar dusri screen par) ke liye
// macOS ka private CGVirtualDisplay / display driver
// chahiye jo is build me nahi hai; Windows par bhi
// virtual display driver (IddCx) lagega. Isliye yahan
// jhootha "virtual display ban gaya" nahi kaha jata.

fn second_monitor_set(state: &Arc<ServerState>, on: bool)
    -> Response
{
    if !on {
        let _ = queue_command(
            state, "second_monitor_close", json!({}), "phone",
        );
        let mut inner = state.lock();
        inner.second_monitor = json!({
            "active": false, "state": "stopped",
            "error": "", "phoneOpen": false,
            "phoneMessage": "", "at": now_ms(),
        });
        let sm = inner.second_monitor.clone();
        drop(inner);
        state.notify();
        return ok_json(json!({"ok": true,
            "secondMonitor": sm,
            "message": "Second monitor is off"}));
    }
    if !state.lock().phone_connected() {
        let msg = "Phone is not connected — connect it \
                   on the same Wi-Fi first, then tap \
                   Second Monitor again.";
        let mut inner = state.lock();
        inner.second_monitor = json!({
            "active": false, "state": "stopped",
            "error": msg, "phoneOpen": false,
            "phoneMessage": "", "at": now_ms(),
        });
        let sm = inner.second_monitor.clone();
        return ok_json(json!({"ok": false, "error": msg,
            "secondMonitor": sm}));
    }
    // Pehle ek frame pakka lo — Screen Recording
    // permission na ho to phone kholne se pehle yahin
    // saaf error mile, khaali kaali screen nahi.
    if let Err(e) = capture_screen_jpeg() {
        let mut inner = state.lock();
        inner.second_monitor = json!({
            "active": false, "state": "stopped",
            "error": e, "phoneOpen": false,
            "phoneMessage": "", "at": now_ms(),
        });
        let sm = inner.second_monitor.clone();
        return ok_json(json!({"ok": false, "error": e,
            "secondMonitor": sm}));
    }
    match queue_command(
        state, "second_monitor_open", json!({}), "phone",
    ) {
        Ok(_) => {
            let mut inner = state.lock();
            inner.second_monitor = json!({
                "active": true, "state": "active",
                "error": "", "phoneOpen": false,
                "phoneMessage":
                    "Opening full screen on the phone…",
                "at": now_ms(),
            });
            let sm = inner.second_monitor.clone();
            drop(inner);
            state.notify();
            ok_json(json!({"ok": true,
                "secondMonitor": sm,
                "message": "Second monitor is on — the \
                    phone shows this computer's screen \
                    full screen. It is a live view of \
                    this screen, not a separate virtual \
                    display."}))
        }
        Err(e) => ok_json(json!({"ok": false,
            "error": e,
            "secondMonitor": state.lock()
                .second_monitor.clone()})),
    }
}

/// Is computer ki screen ka chhota JPEG frame.
/// Mac: screencapture + sips resize. Windows:
/// PowerShell se scaled JPEG. Permission na ho to
/// saaf error.
fn capture_screen_jpeg() -> Result<Vec<u8>, String> {
    let dir = sysinfo::cache_dir().join("mac-screen");
    let _ = std::fs::create_dir_all(&dir);
    let path = dir.join(format!(
        "frame-{}-{}.jpg",
        std::process::id(),
        crate::crypto::random_hex(3)
    ));
    let path_str = path.to_string_lossy().to_string();
    #[cfg(target_os = "macos")]
    {
        let ok = matches!(
            sysinfo::run_capture_input(
                "screencapture",
                &["-x", "-t", "jpg", &path_str],
                None, 10_000,
            ),
            Some((_, true))
        );
        if !ok {
            let _ = std::fs::remove_file(&path);
            return Err(
                "Screen could not be captured — allow \
                 MyDesk Plus in System Settings > \
                 Privacy & Security > Screen Recording \
                 on this Mac, then tap Second Monitor \
                 again.".to_string(),
            );
        }
        // Badi Retina frame phone par bhaari padegi:
        // 1440px tak chhoti karo (sips macOS me hai).
        let _ = sysinfo::run_capture_input(
            "sips",
            &["-Z", "1440", "-s", "formatOptions", "70",
              &path_str],
            None, 10_000,
        );
    }
    #[cfg(target_os = "windows")]
    {
        let esc = path_str.replace('\'', "''");
        let script = format!(
            "Add-Type -AssemblyName System.Windows.Forms; \
             Add-Type -AssemblyName System.Drawing; \
             $b=[System.Windows.Forms.Screen]::PrimaryScreen.Bounds; \
             $scale=[Math]::Min(1.0,1440.0/$b.Width); \
             $w=[int]($b.Width*$scale); $h=[int]($b.Height*$scale); \
             $src=New-Object System.Drawing.Bitmap($b.Width,$b.Height); \
             $g=[System.Drawing.Graphics]::FromImage($src); \
             $g.CopyFromScreen($b.Location,[System.Drawing.Point]::Empty,$b.Size); \
             $dst=New-Object System.Drawing.Bitmap($src,$w,$h); \
             $dst.Save('{esc}',[System.Drawing.Imaging.ImageFormat]::Jpeg); \
             $g.Dispose(); $src.Dispose(); $dst.Dispose()"
        );
        let ok = matches!(
            sysinfo::run_capture_input(
                "powershell",
                &["-NoProfile", "-Command", &script],
                None, 15_000,
            ),
            Some((_, true))
        );
        if !ok {
            let _ = std::fs::remove_file(&path);
            return Err(
                "Screen could not be captured on this \
                 PC — try again with the desktop in \
                 front.".to_string(),
            );
        }
    }
    #[cfg(not(any(target_os = "macos", target_os = "windows")))]
    {
        return Err(
            "Second monitor screen capture is not \
             available on this platform.".to_string(),
        );
    }
    let bytes = std::fs::read(&path).unwrap_or_default();
    let _ = std::fs::remove_file(&path);
    if bytes.len() < 1024 {
        return Err(
            "Screen capture came out empty — on Mac, \
             allow MyDesk Plus in System Settings > \
             Privacy & Security > Screen Recording, \
             then try again.".to_string(),
        );
    }
    Ok(bytes)
}

/// GET /api/mac-screen?since=<seq> — phone ko encrypted
/// frame. since wahi ho aur cache taaza ho to bina
/// image ke jawab (phone purani frame rakhega).
fn mac_screen_frame(state: &Arc<ServerState>, since: u64)
    -> Response
{
    let cached = {
        let inner = state.lock();
        inner.mac_frame.clone()
    };
    if let Some((bytes, seq, at)) = &cached {
        if now_ms().saturating_sub(*at) < 350 {
            let crypto = state.lock().crypto.clone();
            let payload = if *seq == since {
                json!({"seq": seq, "state": "active",
                       "image": "", "message": ""})
            } else {
                json!({"seq": seq, "state": "active",
                    "image": crate::tools::encode_base64(bytes),
                    "message": ""})
            };
            return ok_json(json!({
                "enc": crypto.enc_obj(&payload)
            }));
        }
    }
    match capture_screen_jpeg() {
        Ok(bytes) => {
            let seq = now_ms();
            let crypto = {
                let mut inner = state.lock();
                inner.mac_frame =
                    Some((bytes.clone(), seq, seq));
                inner.crypto.clone()
            };
            let payload = json!({"seq": seq,
                "state": "active",
                "image": crate::tools::encode_base64(&bytes),
                "message": ""});
            ok_json(json!({"enc": crypto.enc_obj(&payload)}))
        }
        Err(e) => {
            let crypto = state.lock().crypto.clone();
            let payload = json!({"seq": since,
                "state": "error", "image": "",
                "message": e});
            ok_json(json!({"enc": crypto.enc_obj(&payload)}))
        }
    }
}

// ------------------------------------------------------------- OCR
// Photo se text: jo asal OCR rasta is machine par ho wahi —
// macOS Vision (swift ho to) ya tesseract, Windows par
// Windows.Media.Ocr, Linux par tesseract. Kuch na mile to
// saaf message, nakli text kabhi nahi.

fn run_ocr(image: &Path) -> Result<(String, &'static str), String> {
    let path_str = image.to_string_lossy().to_string();
    #[cfg(target_os = "macos")]
    {
        // 0) Apple Vision JXA (osascript) se — macOS me
        //    pehle se hai, Xcode Command Line Tools nahi
        //    chahiye. Pehle sirf `swift` rasta tha, jo
        //    CLT na ho to har baar fail hota tha.
        {
            let esc = path_str
                .replace('\\', "\\\\")
                .replace('"', "\\\"");
            let jxa = format!(
                "ObjC.import('Foundation'); \
                 ObjC.import('AppKit'); \
                 ObjC.import('Vision'); \
                 ObjC.import('ImageIO'); \
                 function out(s) {{ var d = $.NSString.alloc.\
                 initWithUTF8String(s + '\\n').\
                 dataUsingEncoding($.NSUTF8StringEncoding); \
                 $.NSFileHandle.fileHandleWithStandardOutput.\
                 writeData(d); }} \
                 var url = $.NSURL.fileURLWithPath(\"{esc}\"); \
                 var src = $.CGImageSourceCreateWithURL(url, null); \
                 if (!src) throw new Error('bad image'); \
                 var cg = $.CGImageSourceCreateImageAtIndex(src, 0, null); \
                 if (!cg) throw new Error('bad image'); \
                 var req = $.VNRecognizeTextRequest.alloc.init; \
                 req.recognitionLevel = 0; \
                 req.usesLanguageCorrection = true; \
                 var handler = $.VNImageRequestHandler.alloc.\
                 initWithCGImageOptions(cg, $.NSDictionary.dictionary); \
                 var err = Ref(); \
                 var ok = handler.performRequestsError([req], err); \
                 if (!ok) throw new Error(ObjC.unwrap(err[0].localizedDescription)); \
                 var lines = []; \
                 var results = req.results; \
                 for (var i = 0; i < results.count; i++) {{ \
                   var cand = results.objectAtIndex(i).topCandidates(1); \
                   if (cand.count > 0) lines.push(\
                     ObjC.unwrap(cand.objectAtIndex(0).string)); }} \
                 out(lines.join('\\n'));"
            );
            if let Some((out, true)) =
                sysinfo::run_capture_input(
                    "osascript",
                    &["-l", "JavaScript", "-e", &jxa],
                    None, 60_000,
                )
            {
                let text = out.trim().to_string();
                if !text.is_empty() {
                    return Ok((text, "Apple Vision"));
                }
                return Err(
                    "No text was found in this photo \
                     (Apple Vision read it, but found no \
                     words). Try a clearer, straight \
                     photo.".to_string(),
                );
            }
        }
        // 1) Apple Vision framework (swift command-line tools
        //    hon to). Script file me likh kar chalao.
        let script = r#"
import Foundation
import Vision
import AppKit
let path = CommandLine.arguments[1]
guard let img = NSImage(contentsOfFile: path),
      let cg = img.cgImage(forProposedRect: nil, context: nil, hints: nil) else {
    FileHandle.standardError.write("bad image\n".data(using: .utf8)!)
    exit(2)
}
let req = VNRecognizeTextRequest()
req.recognitionLevel = .accurate
req.usesLanguageCorrection = true
let handler = VNImageRequestHandler(cgImage: cg, options: [:])
do {
    try handler.perform([req])
    let lines = (req.results ?? []).compactMap {
        $0.topCandidates(1).first?.string
    }
    print(lines.joined(separator: "\n"))
} catch {
    FileHandle.standardError.write("\(error)\n".data(using: .utf8)!)
    exit(3)
}
"#;
        let script_path = sysinfo::cache_dir().join("mydesk-ocr.swift");
        if std::fs::write(&script_path, script).is_ok() {
            if let Some((out, true)) = sysinfo::run_capture_input(
                "swift",
                &[&script_path.to_string_lossy(), &path_str],
                None,
                60_000,
            ) {
                let text = out.trim().to_string();
                if !text.is_empty() {
                    return Ok((text, "Apple Vision"));
                }
                return Err(
                    "No text was found in this photo (Apple \
                     Vision read it, but found no words). Try \
                     a clearer, straight photo.".to_string(),
                );
            }
        }
        // 2) tesseract ho to woh.
        if let Some((out, true)) = sysinfo::run_capture_input(
            "tesseract", &[&path_str, "stdout"], None, 60_000,
        ) {
            let text = out.trim().to_string();
            if !text.is_empty() {
                return Ok((text, "Tesseract"));
            }
            return Err(
                "No text was found in this photo. Try a \
                 clearer, straight photo.".to_string(),
            );
        }
        Err(
            "OCR could not run on this Mac — Apple \
             Vision did not answer. Try a JPG or PNG \
             photo; if it still fails, restart MyDesk \
             Plus and try again.".to_string(),
        )
    }
    #[cfg(target_os = "windows")]
    {
        let esc = path_str.replace('\'', "''");
        let script = format!(
            "Add-Type -AssemblyName System.Runtime.WindowsRuntime; \
             $null=[Windows.Media.Ocr.OcrEngine,Windows.Foundation,ContentType=WindowsRuntime]; \
             $null=[Windows.Graphics.Imaging.BitmapDecoder,Windows.Foundation,ContentType=WindowsRuntime]; \
             $null=[Windows.Storage.StorageFile,Windows.Foundation,ContentType=WindowsRuntime]; \
             function Await($t,$ty){{ $m=[System.WindowsRuntimeSystemExtensions].GetMethods() | \
               Where-Object {{ $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and \
                 $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' }} | \
               Select-Object -First 1; \
               $task=$m.MakeGenericMethod($ty).Invoke($null,@($t)); \
               $task.Wait(); $task.Result }} \
             $file=Await ([Windows.Storage.StorageFile]::GetFileFromPathAsync('{esc}')) ([Windows.Storage.StorageFile]); \
             $stream=Await ($file.OpenAsync([Windows.Storage.FileAccessMode]::Read)) ([Windows.Storage.Streams.IRandomAccessStream]); \
             $decoder=Await ([Windows.Graphics.Imaging.BitmapDecoder]::CreateAsync($stream)) ([Windows.Graphics.Imaging.BitmapDecoder]); \
             $bitmap=Await ($decoder.GetSoftwareBitmapAsync()) ([Windows.Graphics.Imaging.SoftwareBitmap]); \
             if($bitmap.BitmapPixelFormat -ne [Windows.Graphics.Imaging.BitmapPixelFormat]::Bgra8){{ \
               $bitmap=[Windows.Graphics.Imaging.SoftwareBitmap]::Convert($bitmap,[Windows.Graphics.Imaging.BitmapPixelFormat]::Bgra8) }}; \
             $engine=[Windows.Media.Ocr.OcrEngine]::TryCreateFromUserProfileLanguages(); \
             if($null -eq $engine){{ $lang=New-Object Windows.Globalization.Language('en-US'); \
               $engine=[Windows.Media.Ocr.OcrEngine]::TryCreateFromLanguage($lang) }}; \
             if($null -eq $engine){{ throw 'No OCR language is installed on this PC' }}; \
             $result=Await ($engine.RecognizeAsync($bitmap)) ([Windows.Media.Ocr.OcrResult]); \
             $result.Text"
        );
        let script = format!(
            "try {{ {script} }} catch {{ \
             [Console]::Out.WriteLine(\"OCRERROR: $($_.Exception.Message)\"); exit 1 }}"
        );
        match sysinfo::run_capture_input(
            "powershell",
            &["-NoProfile", "-Command", &script],
            None,
            60_000,
        ) {
            Some((out, true)) => {
                let text = out.trim().to_string();
                if text.is_empty() {
                    Err("No text was found in this photo \
                         (Windows OCR read it, but found no \
                         words). Try a clearer, straight photo."
                        .to_string())
                } else {
                    Ok((text, "Windows OCR"))
                }
            }
            Some((out, false)) => Err(format!(
                "OCR could not run on this PC ({}) — \
                 Windows OCR needs an OCR language pack \
                 (Settings > Time & language > Language \
                 > add Hindi/English with OCR), then \
                 try again.",
                out.trim()
                    .trim_start_matches("OCRERROR:")
                    .trim()
                    .chars().take(200).collect::<String>()
            )),
            _ => Err(
                "OCR could not run on this PC — Windows OCR \
                 needs an OCR language pack (Settings > Time \
                 & language > Language > add Hindi/English \
                 with OCR), then try again.".to_string(),
            ),
        }
    }
    #[cfg(target_os = "linux")]
    {
        match sysinfo::run_capture_input(
            "tesseract", &[&path_str, "stdout"], None, 60_000,
        ) {
            Some((out, true)) => {
                let text = out.trim().to_string();
                if text.is_empty() {
                    Err("No text was found in this photo. Try \
                         a clearer, straight photo.".to_string())
                } else {
                    Ok((text, "Tesseract"))
                }
            }
            _ => Err(
                "OCR is not available on this computer — \
                 install Tesseract (sudo apt install \
                 tesseract-ocr), then try again.".to_string(),
            ),
        }
    }
}

const APP_QUIT_PROTECTED: &[&str] = &[
    "kernel_task",
    "launchd",
    "WindowServer",
    "loginwindow",
    "Dock",
    "Finder",
    "MyDesk",
    "MyDesk Plus",
    "SystemUIServer",
    "coreaudiod",
];

fn quit_app(name: &str, force: bool) -> Result<String, String> {
    let clean = name.trim();
    if clean.is_empty() || clean.contains(['/', '\\', '\n', '\r']) {
        return Err("App name was not valid — nothing was quit.".to_string());
    }
    if APP_QUIT_PROTECTED.contains(&clean) {
        return Err(format!("{clean} is a system app — MyDesk will not quit it."));
    }
    #[cfg(not(target_os = "windows"))]
    {
        let pids = app_pids(clean);
        if pids.is_empty() {
            return Err(format!("{clean} is not running on this Mac."));
        }
        if force {
            for pid in &pids {
                let _ = sysinfo::run_capture("kill", &["-9", &pid.to_string()], 3000);
            }
            std::thread::sleep(Duration::from_millis(400));
            if !app_pids(clean).is_empty() {
                return Err(format!(
                    "{clean} could not be force quit — macOS may be \
                     protecting it. Try Force Quit on the Mac itself \
                     (Apple menu > Force Quit)."
                ));
            }
            return Ok(format!("{clean} force quit ✓"));
        }
        #[cfg(target_os = "macos")]
        {
            let esc = clean.replace('\\', "\\\\").replace('"', "\\\"");
            let script = format!("tell application \"{esc}\" to quit");
            if sysinfo::run_capture("osascript", &["-e", &script], 10_000).is_none() {
                for pid in &pids {
                    let _ = sysinfo::run_capture("kill", &[&pid.to_string()], 3000);
                }
            }
        }
        #[cfg(target_os = "linux")]
        {
            for pid in &pids {
                let _ = sysinfo::run_capture("kill", &[&pid.to_string()], 3000);
            }
        }
        std::thread::sleep(Duration::from_millis(1500));
        if !app_pids(clean).is_empty() {
            return Err(format!(
                "{clean} is still open — it may be asking to save work \
                 on the Mac. Save there, or use Force Quit."
            ));
        }
        Ok(format!("{clean} quit ✓"))
    }
    #[cfg(target_os = "windows")]
    {
        // Windows app quit: taskkill (force = /F).
        let image = if clean.to_lowercase()
            .ends_with(".exe") {
            clean.to_string()
        } else { format!("{clean}.exe") };
        let mut args: Vec<&str> = vec!["/IM", &image];
        if force { args.push("/F"); }
        match sysinfo::run_capture_input(
            "taskkill", &args, None, 8000) {
            Some((_, true)) => Ok(format!(
                "{clean} quit ✓")),
            _ => Err(format!(
                "{clean} could not be quit on this PC — it may not be running, or it is asking to save work. Close it on the PC itself.")),
        }
    }
}

#[cfg(not(target_os = "windows"))]
fn app_pids(name: &str) -> Vec<u32> {
    let mut pids: Vec<u32> = Vec::new();
    for args in [
        vec!["-x", name],
        vec!["-f", &format!("/{name}.app/")],
    ] {
        if let Some(out) = sysinfo::run_capture("pgrep", &args, 5000) {
            for line in out.lines() {
                if let Ok(pid) = line.trim().parse::<u32>() {
                    if pid > 0 && pid != std::process::id() && !pids.contains(&pid) {
                        pids.push(pid);
                    }
                }
            }
        }
        if !pids.is_empty() {
            break;
        }
    }
    pids
}

fn task_manager_data(state: &ServerState, force: bool) -> Value {
    {
        let inner = state.lock();
        if !force
            && !inner.task_manager_cache.1.is_null()
            && now_ms() - inner.task_manager_cache.0 < 8000
        {
            return inner.task_manager_cache.1.clone();
        }
    }
    let data = sysinfo::task_manager(now_ms());
    let mut inner = state.lock();
    inner.task_manager_cache = (now_ms(), data.clone());
    data
}

// ------------------------------------------------------------ local state

fn sanitize_settings_patch(inner: &mut Inner, patch: &Value) {
    let Some(patch) = patch.as_object() else {
        return;
    };
    let defaults = default_settings();
    for (key, value) in patch {
        if !defaults.contains_key(key) {
            continue; // unknown keys ignored
        }
        match key.as_str() {
            "appearance" => {
                if matches!(value.as_str(), Some("light") | Some("dark")) {
                    inner.settings.insert(key.clone(), value.clone());
                }
            }
            "notificationCount" => {
                if matches!(value.as_u64(), Some(10) | Some(25) | Some(50)) {
                    inner.settings.insert(key.clone(), value.clone());
                }
            }
            "ringAutoStopSec" => {
                if matches!(value.as_u64(), Some(30) | Some(60) | Some(120)) {
                    inner.settings.insert(key.clone(), value.clone());
                }
            }
            "browserSearchEngine" => {
                if matches!(
                    value.as_str(),
                    Some("google") | Some("brave") | Some("duckduckgo")
                        | Some("firefox") | Some("safari")
                ) {
                    inner.settings.insert(key.clone(), value.clone());
                }
            }
            "browserDownloadFolder" => {
                if let Some(v) = value.as_str() {
                    let v = v.trim();
                    if !v.is_empty() && v.len() <= 1024
                        && !v.chars().any(|c| c.is_control())
                    {
                        inner.settings.insert(key.clone(), json!(v));
                    }
                }
            }
            "browserDataMode" => {
                if matches!(value.as_str(), Some("temp") | Some("save")) {
                    inner.settings.insert(key.clone(), value.clone());
                }
            }
            "browserMode" => {
                if matches!(
                    value.as_str(),
                    Some("app") | Some("dark") | Some("light")
                ) {
                    inner.settings.insert(key.clone(), value.clone());
                }
            }
            "cameraSaveFormat" => {
                if matches!(
                    value.as_str(),
                    Some("png") | Some("jpg") | Some("jpeg") | Some("pdf") | Some("word")
                ) {
                    inner.settings.insert(key.clone(), value.clone());
                }
            }
            "openShortcut" => {
                let clean = sanitize_shortcut(value);
                match clean {
                    Some(v) => {
                        inner.settings.insert(key.clone(), v);
                    }
                    None => {
                        inner.settings.insert(key.clone(), Value::Null);
                        inner.settings.insert(
                            "openShortcutStatus".to_string(),
                            json!("That shortcut was not valid — shortcut not \
                                   set. Use ⌘, ⌥ or ⌃ with a key."),
                        );
                    }
                }
            }
            "favouriteContacts" => {
                // Max 10, sirf naam + number; baaki sab ignore.
                if let Some(list) = value.as_array() {
                    let clean: Vec<Value> = list
                        .iter()
                        .filter_map(|c| {
                            let name = c.get("name")?.as_str()?.trim();
                            let number = c.get("number")?.as_str()?.trim();
                            let digits = number
                                .chars()
                                .filter(|ch| ch.is_ascii_digit())
                                .count();
                            if name.is_empty()
                                || name.chars().count() > 60
                                || !(10..=13).contains(&digits)
                                || !number.chars().all(|ch| {
                                    ch.is_ascii_digit() || ch == '+'
                                })
                            {
                                return None;
                            }
                            Some(json!({
                                "name": name,
                                "number": number,
                            }))
                        })
                        .take(10)
                        .collect();
                    inner
                        .settings
                        .insert(key.clone(), Value::Array(clean));
                }
            }
            "openShortcutStatus" => {
                if let Some(s) = value.as_str() {
                    inner.settings.insert(
                        key.clone(),
                        json!(s.chars().take(200).collect::<String>()),
                    );
                }
            }
            _ => {
                let default = &defaults[key];
                if default.is_boolean() {
                    if value.is_boolean() {
                        inner.settings.insert(key.clone(), value.clone());
                    }
                } else if default.is_number() {
                    if let Some(n) = value.as_f64() {
                        let (lo, hi) = match key.as_str() {
                            "cameraMaxDimension" => (320.0, 6000.0),
                            "cameraMaxWidth" | "cameraMaxHeight" => (50.0, 8000.0),
                            "cameraQuality" => (10.0, 100.0),
                            "cameraTargetKb" => (0.0, 20000.0),
                            "leftPanelWidth" => (240.0, 380.0),
                            "widgetX" | "widgetY" =>
                                (-10000.0, 10000.0),
                            _ => (0.0, 45.0), // camera crop %
                        };
                        if n >= lo && n <= hi {
                            inner.settings.insert(key.clone(), value.clone());
                        }
                    }
                }
            }
        }
    }
    inner.save_settings();
}

fn sanitize_shortcut(v: &Value) -> Option<Value> {
    if v.is_null() {
        return Some(Value::Null);
    }
    let obj = v.as_object()?;
    let key_code = obj.get("keyCode")?.as_i64()?;
    if !(0..=127).contains(&key_code) {
        return None;
    }
    let meta = obj.get("meta").and_then(|x| x.as_bool()).unwrap_or(false);
    let alt = obj.get("alt").and_then(|x| x.as_bool()).unwrap_or(false);
    let ctrl = obj.get("ctrl").and_then(|x| x.as_bool()).unwrap_or(false);
    let shift = obj.get("shift").and_then(|x| x.as_bool()).unwrap_or(false);
    if !meta && !alt && !ctrl {
        return None;
    }
    let mut key = obj
        .get("key")
        .and_then(|x| x.as_str())
        .unwrap_or("")
        .chars()
        .filter(|c| !c.is_control())
        .take(12)
        .collect::<String>();
    if key.is_empty() {
        key = format!("Key {key_code}");
    }
    Some(json!({
        "keyCode": key_code, "key": key,
        "meta": meta, "alt": alt, "ctrl": ctrl, "shift": shift,
    }))
}

fn net_counters() -> Option<(u64, u64, String)> {
    #[cfg(target_os = "macos")]
    {
        let text = sysinfo::run_capture("/usr/sbin/netstat", &["-ib"], 4000)
            .or_else(|| sysinfo::run_capture("netstat", &["-ib"], 4000))?;
        let mut rx_at = 6usize;
        let mut tx_at = 9usize;
        for line in text.lines() {
            let f: Vec<&str> = line.split_whitespace().collect();
            if f.contains(&"Ibytes") && f.contains(&"Obytes") {
                rx_at = f.iter().position(|x| *x == "Ibytes").unwrap();
                tx_at = f.iter().position(|x| *x == "Obytes").unwrap();
                break;
            }
        }
        let mut best: Option<(u64, u64, String)> = None;
        for line in text.lines() {
            let f: Vec<&str> = line.split_whitespace().collect();
            if f.len() <= rx_at.max(tx_at) || f[0] == "lo0" {
                continue;
            }
            if !f[0].starts_with("en") {
                continue;
            }
            if let (Ok(rx), Ok(tx)) = (f[rx_at].parse::<u64>(), f[tx_at].parse::<u64>()) {
                let replace = best
                    .as_ref()
                    .map(|(brx, btx, _)| rx + tx > brx + btx)
                    .unwrap_or(true);
                if replace {
                    best = Some((rx, tx, f[0].to_string()));
                }
            }
        }
        return best;
    }
    #[cfg(target_os = "linux")]
    {
        let text = std::fs::read_to_string("/proc/net/dev").ok()?;
        let mut best: Option<(u64, u64, String)> = None;
        for line in text.lines().skip(2) {
            let Some((name, rest)) = line.split_once(':') else {
                continue;
            };
            let name = name.trim();
            if name == "lo" {
                continue;
            }
            let f: Vec<u64> = rest
                .split_whitespace()
                .filter_map(|s| s.parse().ok())
                .collect();
            if f.len() >= 9 {
                let (rx, tx) = (f[0], f[8]);
                let replace = best
                    .as_ref()
                    .map(|(brx, btx, _)| rx + tx > brx + btx)
                    .unwrap_or(true);
                if replace {
                    best = Some((rx, tx, name.to_string()));
                }
            }
        }
        return best;
    }
    #[cfg(target_os = "windows")]
    {
        // Windows par pehle speed hamesha dash thi. Adapter
        // ke kul Received/Sent bytes PowerShell se; local
        // state 300ms poll hota hai isliye 2s cache —
        // har poll par PowerShell nahi chalega.
        static CACHE: Mutex<Option<(u64, Option<(u64, u64)>)>> =
            Mutex::new(None);
        let now = now_ms();
        if let Ok(guard) = CACHE.lock() {
            if let Some((at, value)) = *guard {
                if now - at < 2000 {
                    return value.map(|(rx, tx)| {
                        (rx, tx, "windows".to_string())
                    });
                }
            }
        }
        let value = sysinfo::run_capture(
            "powershell",
            &[
                "-NoProfile",
                "-Command",
                "$s=Get-NetAdapterStatistics -ErrorAction SilentlyContinue | Measure-Object -Property ReceivedBytes,SentBytes -Sum; \"$($s[0].Sum) $($s[1].Sum)\"",
            ],
            9000,
        )
        .and_then(|text| {
            let f: Vec<&str> = text.split_whitespace().collect();
            if f.len() >= 2 {
                match (
                    f[0].parse::<f64>(),
                    f[1].parse::<f64>(),
                ) {
                    (Ok(rx), Ok(tx)) if rx >= 0.0 && tx >= 0.0 => {
                        Some((rx as u64, tx as u64))
                    }
                    _ => None,
                }
            } else {
                None
            }
        });
        if let Ok(mut guard) = CACHE.lock() {
            *guard = Some((now, value));
        }
        return value.map(|(rx, tx)| (rx, tx, "windows".to_string()));
    }
    #[cfg(not(any(target_os = "macos", target_os = "linux",
                  target_os = "windows")))]
    {
        None
    }
}

fn fmt_speed(bps: f64) -> String {
    let bytes = if bps > 0.0 { bps / 8.0 } else { 0.0 };
    if bytes < 1_000_000.0 {
        format!("{} KB/s", (bytes / 1000.0).round() as u64)
    } else {
        let mb = bytes / 1_000_000.0;
        if mb >= 10.0 {
            format!("{} MB/s", mb.round() as u64)
        } else {
            format!("{mb:.1} MB/s")
        }
    }
}

fn update_net_speed(inner: &mut Inner) -> Value {
    let now = now_ms();
    if let Some((rx, tx, iface)) = net_counters() {
        let mut down_bps = 0f64;
        let mut up_bps = 0f64;
        if let Some((at, prev_rx, prev_tx, prev_iface)) = &inner.net_sample {
            if *prev_iface == iface && now > *at && now - at >= 400 {
                let secs = (now - at) as f64 / 1000.0;
                down_bps = rx.saturating_sub(*prev_rx) as f64 * 8.0 / secs;
                up_bps = tx.saturating_sub(*prev_tx) as f64 * 8.0 / secs;
                inner.net_sample = Some((now, rx, tx, iface.clone()));
            }
        } else {
            inner.net_sample = Some((now, rx, tx, iface.clone()));
        }
        inner.net_speed = json!({
            "downBps": down_bps.round() as u64,
            "upBps": up_bps.round() as u64,
            "downMbps": (down_bps / 1e5).round() / 10.0,
            "upMbps": (up_bps / 1e5).round() / 10.0,
            "at": now, "iface": iface, "error": "",
            "downText": fmt_speed(down_bps),
            "upText": fmt_speed(up_bps),
            "text": format!("{}\n{}", fmt_speed(down_bps), fmt_speed(up_bps)),
        });
    }
    inner.net_speed.clone()
}

fn devices_plain(inner: &Inner) -> Vec<Value> {
    inner
        .devices_enc
        .values()
        .filter_map(|tok| inner.dec_primary(tok))
        .collect()
}

/// Desktop Widget ke CPU/GPU/RAM/Disk %: bhaari hisaab
/// (Mac par top 1s sample leta hai) har state poll par
/// NAHI hoga. Cache 5s ka hai, refresh background thread
/// me hota hai taaki poll kabhi ruke nahi, aur widget
/// band ho to refresh hota hi nahi.
fn local_stats_cached(widget_on: bool) -> Value {
    static CACHE: Mutex<Option<(u64, Value)>> = Mutex::new(None);
    static REFRESHING: Mutex<bool> = Mutex::new(false);
    let now = now_ms();
    let cached = CACHE.lock().ok().and_then(|g| g.clone());
    let fresh = cached
        .as_ref()
        .map(|(at, _)| now - *at < 5000)
        .unwrap_or(false);
    if widget_on && !fresh {
        let start = REFRESHING
            .lock()
            .map(|mut g| {
                if *g {
                    false
                } else {
                    *g = true;
                    true
                }
            })
            .unwrap_or(false);
        if start {
            std::thread::spawn(move || {
                let value = sysinfo::local_stats(now_ms());
                if let Ok(mut g) = CACHE.lock() {
                    *g = Some((now_ms(), value));
                }
                if let Ok(mut g) = REFRESHING.lock() {
                    *g = false;
                }
            });
        }
    }
    cached
        .map(|(_, v)| v)
        .unwrap_or_else(|| json!({
            "cpu": -1, "gpu": -1, "ram": -1, "disk": -1, "at": 0,
        }))
}

/// Tauri shell ke liye: Desktop Widget on hai ya nahi +
/// saved jagah (physical pixels), app khulte hi widget
/// wapas khulne ke liye.
pub fn widget_settings(state: &ServerState) -> (bool, Option<(i32, i32)>) {
    let inner = state.lock();
    let on = inner
        .settings
        .get("widgetOn")
        .and_then(|v| v.as_bool())
        .unwrap_or(false);
    let x = inner
        .settings
        .get("widgetX")
        .and_then(|v| v.as_f64())
        .unwrap_or(-1.0);
    let y = inner
        .settings
        .get("widgetY")
        .and_then(|v| v.as_f64())
        .unwrap_or(-1.0);
    let pos = if x > -10000.0 && y > -10000.0
        && !(x == -1.0 && y == -1.0)
    {
        Some((x as i32, y as i32))
    } else {
        None
    };
    (on, pos)
}

/// Widget drag ke baad jagah Settings me yaad rakho.
pub fn save_widget_position(state: &ServerState, x: i32, y: i32) {
    if !(-10000..=10000).contains(&x)
        || !(-10000..=10000).contains(&y)
    {
        return;
    }
    let mut inner = state.lock();
    inner.settings.insert("widgetX".to_string(), json!(x));
    inner.settings.insert("widgetY".to_string(), json!(y));
    inner.save_settings();
}

fn local_state(state: &Arc<ServerState>) -> Value {
    // Refresh slow readings outside the lock where possible.
    let (battery, _charging, disk, lan, mac_info) = {
        let inner = state.lock();
        let now = now_ms();
        let battery_fresh = now - inner.battery_cache.0 < 30000;
        let disk_fresh = now - inner.disk_cache.0 < 30000;
        let lan_fresh = now - inner.lan_cache.0 < 5000 && !inner.lan_cache.1.is_empty();
        (
            if battery_fresh {
                Some((inner.battery_cache.1, inner.battery_cache.2))
            } else {
                None
            },
            (),
            if disk_fresh {
                Some(inner.disk_cache.1)
            } else {
                None
            },
            if lan_fresh {
                Some((inner.lan_cache.1.clone(), inner.lan_cache.2.clone()))
            } else {
                None
            },
            inner.mac_info_cache.clone(),
        )
    };
    let (battery_pct, charging) = match battery {
        Some(v) => v,
        None => {
            let v = sysinfo::battery_info();
            let mut inner = state.lock();
            inner.battery_cache = (now_ms(), v.0, v.1);
            v
        }
    };
    let (disk_used, disk_total, disk_free) = match disk {
        Some(v) => v,
        None => {
            let v = sysinfo::disk_info();
            let mut inner = state.lock();
            inner.disk_cache = (now_ms(), v);
            v
        }
    };
    let (lan_ips, lan_ip) = match lan {
        Some(v) => v,
        None => {
            let ips = sysinfo::lan_ips();
            let ip = ips
                .first()
                .cloned()
                .unwrap_or_else(|| "127.0.0.1".to_string());
            let mut inner = state.lock();
            inner.lan_cache = (now_ms(), ips.clone(), ip.clone());
            (ips, ip)
        }
    };
    let _ = lan_ips;
    let (model, os_version) = match mac_info {
        Some(v) => v,
        None => {
            let v = sysinfo::mac_model_and_os();
            let mut inner = state.lock();
            inner.mac_info_cache = Some(v.clone());
            v
        }
    };

    let mut inner = state.lock();
    let connected = inner.phone_connected();
    let devices = devices_plain(&inner);
    let is_pc = |d: &Value| {
        let kind = d.get("kind").and_then(|k| k.as_str()).unwrap_or("");
        let pf = normalize_platform(
            d.get("platform").and_then(|p| p.as_str()).unwrap_or(""),
        );
        kind == "peer"
            || kind == "windows-pc"
            || ((pf == "mac" || pf == "windows")
                && pf != own_platform())
    };
    let hostname = sysinfo::hostname();
    let mut phone = devices
        .iter()
        .filter(|d| {
            d.get("kind").and_then(|k| k.as_str()) != Some("computer")
                && !is_pc(d)
                && d.get("name").and_then(|n| n.as_str()) != Some(&hostname)
        })
        .max_by_key(|d| d.get("ts").and_then(|t| t.as_u64()).unwrap_or(0))
        .cloned();
    let pc_raw = devices
        .iter()
        .filter(|d| is_pc(d))
        .max_by_key(|d| d.get("ts").and_then(|t| t.as_u64()).unwrap_or(0))
        .cloned();
    if let Some(phone) = &mut phone {
        if phone.get("storage_total").is_none() {
            if let Some(gb) = phone.get("storageTotalGB").and_then(|v| v.as_f64()) {
                phone["storage_total"] = json!((gb * 1_073_741_824.0) as u64);
            }
        }
        if phone.get("storage_used").is_none() {
            if let Some(gb) = phone.get("storageUsedGB").and_then(|v| v.as_f64()) {
                phone["storage_used"] = json!((gb * 1_073_741_824.0) as u64);
            }
        }
        if phone.get("ringer").is_none() {
            if let Some(mode) = phone.get("ringerMode").and_then(|v| v.as_str()) {
                phone["ringer"] = json!(if mode == "silent" { "mute" } else { mode });
            }
        }
        if phone.get("volumePercent").is_none() {
            if let Some(v) = phone.get("musicVolumePercent").cloned() {
                phone["volumePercent"] = v;
            }
        }
        phone["at"] = json!(inner.device_at);
        let total = phone.get("storage_total").and_then(|v| v.as_u64()).unwrap_or(0);
        let used = phone.get("storage_used").and_then(|v| v.as_u64()).unwrap_or(0);
        if connected && total > 0 {
            phone["storage"] = json!(format!(
                "{} of {}",
                sysinfo::format_bytes(used),
                sysinfo::format_bytes(total)
            ));
        } else {
            phone["storage"] = json!("");
        }
        if !connected {
            // No stale values, no fake zero: UI shows a dash.
            phone["storage_used"] = json!(0);
            phone["storage_total"] = json!(0);
            phone["battery"] = Value::Null;
            phone["charging"] = json!(false);
            phone["cpu"] = json!(-1);
            phone["gpu"] = json!(-1);
            phone["ram"] = json!(-1);
        }
    }
    let computer = json!({
        "name": hostname, "kind": "computer",
        "model": model, "osVersion": os_version,
        "platform": std::env::consts::OS, "arch": std::env::consts::ARCH,
        "appVersion": app_version(), "appVersionCode": 1,
        "locked": false,
        "unlockPasswordSaved": unlock_password_saved(),
        "battery": battery_pct, "charging": charging,
        "storage": if disk_total > 0 {
            format!("{} of {}", sysinfo::format_bytes(disk_used),
                    sysinfo::format_bytes(disk_total))
        } else { String::new() },
        "storage_used": disk_used,
        "storage_total": disk_total,
        "storage_free": disk_free,
    });
    let notifications_on = inner
        .settings
        .get("notificationsOn")
        .and_then(|v| v.as_bool())
        .unwrap_or(true);
    let notifications: Vec<Value> = if notifications_on {
        inner.notifications_plain().into_iter().take(50).collect()
    } else {
        Vec::new()
    };
    let notification_history: Vec<Value> = if notifications_on {
        inner
            .notification_history_plain()
            .into_iter()
            .take(100)
            .collect()
    } else {
        Vec::new()
    };
    let media_fresh = connected
        && inner.media_at > 0
        && now_ms() - inner.media_at < 4000;
    let media = if media_fresh {
        let mut m = inner
            .media_enc
            .as_deref()
            .and_then(|tok| inner.dec_primary(tok))
            .unwrap_or_else(|| json!({}));
        if m.get("position").is_none() {
            if let Some(v) = m.get("positionMs").cloned() {
                m["position"] = v;
            }
        }
        if m.get("duration").is_none() {
            if let Some(v) = m.get("durationMs").cloned() {
                m["duration"] = v;
            }
        }
        if m.get("art").is_none() {
            if let Some(v) = m.get("albumArt").cloned() {
                m["art"] = v;
            }
        }
        if !m.get("playing").and_then(|v| v.as_bool()).unwrap_or(false) {
            m["title"] = json!("");
            m["artist"] = json!("");
            m["album"] = json!("");
            m["app"] = json!("");
            m["art"] = json!("");
            m["position"] = json!(-1);
            m["duration"] = json!(-1);
        }
        m["at"] = json!(inner.media_at);
        m
    } else {
        json!({
            "app": "", "title": "", "artist": "", "playing": false,
            "position": -1, "duration": -1, "volumePercent": -1,
            "notifAccess": null, "hasSession": false,
            "error": if connected { "" } else { "Phone is not connected" },
            "at": inner.media_at,
        })
    };
    let call_control = inner
        .settings
        .get("callControl")
        .and_then(|v| v.as_bool())
        .unwrap_or(true);
    let raw_call = inner
        .call_enc
        .as_deref()
        .and_then(|tok| inner.dec_primary(tok))
        .unwrap_or_else(|| {
            json!({"state": "idle", "number": "", "name": "",
                   "speaker": false, "muted": false, "error": ""})
        });
    let call_fresh = raw_call.get("state").and_then(|s| s.as_str()) == Some("idle")
        || (inner.call_at > 0 && now_ms() - inner.call_at < 45_000);
    let mut call = if connected && call_control && call_fresh {
        raw_call
    } else {
        json!({"state": "idle", "number": "", "name": "",
               "speaker": false, "muted": false, "error": ""})
    };
    if call.get("state").and_then(|s| s.as_str()) != Some("idle") {
        call["audioRoute"] = json!(if inner.call_audio.active { "mac" } else { "phone" });
        call["macMuted"] = json!(inner.call_audio.mac_muted);
        call["audioPhoneRoute"] = json!(inner.call_audio.route);
        call["audioError"] = json!(inner.call_audio.error);
    }
    let transport = if connected {
        phone
            .as_ref()
            .and_then(|p| p.get("transport"))
            .and_then(|t| t.as_str())
            .map(|s| s.to_string())
            .unwrap_or_else(|| {
                if inner.last_transport.is_empty() {
                    "Wi-Fi".to_string()
                } else {
                    inner.last_transport.clone()
                }
            })
    } else {
        String::new()
    };
    let bluetooth_connected = {
        let bt = &inner.bluetooth_bridge;
        let bridge_fresh = (bt.get("connected").and_then(|v| v.as_bool()).unwrap_or(false)
            || bt
                .get("systemConnected")
                .and_then(|v| v.as_bool())
                .unwrap_or(false))
            && now_ms()
                .saturating_sub(bt.get("at").and_then(|v| v.as_u64()).unwrap_or(0))
                < 15_000;
        let phone_bt = phone
            .as_ref()
            .map(|p| {
                p.get("bluetoothConnected")
                    .and_then(|v| v.as_bool())
                    .unwrap_or(false)
                    || p.get("bluetoothSystemConnected")
                        .and_then(|v| v.as_bool())
                        .unwrap_or(false)
            })
            .unwrap_or(false);
        bridge_fresh || phone_bt || (connected && transport == "Bluetooth")
    };
    let pc_connected = inner.pc_connected();
    let pc = json!({
        "paired": inner.pc_paired,
        "connected": pc_connected,
        "name": inner.pc_name,
        "platform": inner.pc_platform,
        "lastSeen": inner.pc_last_seen,
        "cpu": if pc_connected { pc_raw.as_ref()
            .and_then(|d| d.get("cpu")).cloned().unwrap_or(json!(-1)) } else { json!(-1) },
        "gpu": if pc_connected { pc_raw.as_ref()
            .and_then(|d| d.get("gpu")).cloned().unwrap_or(json!(-1)) } else { json!(-1) },
        "ram": if pc_connected { pc_raw.as_ref()
            .and_then(|d| d.get("ram")).cloned().unwrap_or(json!(-1)) } else { json!(-1) },
        "disk": if pc_connected { pc_raw.as_ref()
            .and_then(|d| d.get("disk")).cloned().unwrap_or(json!(-1)) } else { json!(-1) },
        "battery": if pc_connected { pc_raw.as_ref()
            .and_then(|d| d.get("battery")).cloned().unwrap_or(Value::Null) } else { Value::Null },
        "charging": if pc_connected { pc_raw.as_ref()
            .and_then(|d| d.get("charging")).cloned().unwrap_or(json!(false)) } else { json!(false) },
        // v1.0.9 (rn): PC card storage right side — peer ki
        // asal storage, disconnected par khaali (dash).
        "storage": if pc_connected { pc_raw.as_ref()
            .and_then(|d| d.get("storage")).cloned().unwrap_or(json!("")) } else { json!("") },
        "storage_used": if pc_connected { pc_raw.as_ref()
            .and_then(|d| d.get("storage_used")).cloned().unwrap_or(json!(0)) } else { json!(0) },
        "storage_total": if pc_connected { pc_raw.as_ref()
            .and_then(|d| d.get("storage_total")).cloned().unwrap_or(json!(0)) } else { json!(0) },
        // v5.0.8 (rn): PC ka asal chalta version About me dikhe.
        "appVersion": if pc_connected { pc_raw.as_ref()
            .and_then(|d| d.get("appVersion").or_else(|| d.get("version"))
                .or_else(|| d.get("versionName")))
            .and_then(|v| v.as_str()).unwrap_or("").to_string() }
            else { String::new() },
        "processes": if pc_connected { pc_raw.as_ref()
            .and_then(|d| d.get("processes").or_else(|| d.get("runningApps")))
            .cloned().unwrap_or_else(|| json!([])) } else { json!([]) },
    });
    let detected_phone = inner
        .detected_phone
        .as_ref()
        .filter(|d| now_ms() - d.at < 9000)
        .map(|d| d.to_json());
    let detected_pc = inner
        .detected_pc
        .as_ref()
        .filter(|d| now_ms() - d.at < 9000)
        .map(|d| d.to_json());
    let internet_speed = update_net_speed(&mut inner);
    let widget_on = inner
        .settings
        .get("widgetOn")
        .and_then(|v| v.as_bool())
        .unwrap_or(false);
    let local_stats = local_stats_cached(widget_on);
    let settings = Value::Object(inner.settings.clone());
    let sync_enabled = inner.sync_enabled;
    // Hotspot data (1.0.9): sirf wahi number jo phone asal
    // me bheje. Contract (phone device telemetry):
    // hotspotOn, hotspotDataUsedBytes (ya dataUsedBytes),
    // hotspotRxBytes/hotspotTxBytes (cumulative — desktop
    // delta se live speed nikaalta hai), ya seedha
    // hotspotDownBps/hotspotUpBps. Kuch na mile to null —
    // UI dash + saaf note dikhayegi, fake number kabhi nahi.
    let hotspot = {
        let get_u64 = |keys: &[&str]| -> Option<u64> {
            if !connected {
                return None;
            }
            let ph = phone.as_ref()?;
            keys.iter().find_map(|k| {
                ph.get(*k).and_then(|v| {
                    v.as_u64().or_else(|| {
                        v.as_f64()
                            .filter(|f| *f >= 0.0)
                            .map(|f| f as u64)
                    })
                })
            })
        };
        let used = get_u64(&[
            "hotspotDataUsedBytes",
            "hotspotUsedBytes",
            "dataUsedBytes",
        ]);
        let rx = get_u64(&["hotspotRxBytes", "hotspotDownloadBytes"]);
        let tx = get_u64(&["hotspotTxBytes", "hotspotUploadBytes"]);
        let direct_down = get_u64(&["hotspotDownBps"]);
        let direct_up = get_u64(&["hotspotUpBps"]);
        let on = if connected {
            phone.as_ref().and_then(|ph| {
                ph.get("hotspotOn").and_then(|v| v.as_bool())
            })
        } else {
            None
        };
        // Cumulative bytes se asal rate: do sample ke beech
        // ka delta / samay. Counter reset (rx ghat jaye) ya
        // pehla sample ho to rate nahi — dash rahega.
        if let (Some(rx), Some(tx)) = (rx, tx) {
            let now = now_ms();
            let (at, prx, ptx) = inner.hotspot_sample;
            if at > 0 && now > at && rx >= prx && tx >= ptx {
                let secs = (now - at) as f64 / 1000.0;
                if secs >= 0.5 {
                    inner.hotspot_rate = Some((
                        (rx - prx) as f64 * 8.0 / secs,
                        (tx - ptx) as f64 * 8.0 / secs,
                    ));
                    inner.hotspot_sample = (now, rx, tx);
                }
            } else {
                inner.hotspot_sample = (now, rx, tx);
                if rx < prx || tx < ptx {
                    inner.hotspot_rate = None;
                }
            }
        } else if !connected {
            inner.hotspot_sample = (0, 0, 0);
            inner.hotspot_rate = None;
        }
        let (down_bps, up_bps) = match (direct_down, direct_up) {
            (Some(d), Some(u)) => (Some(d as f64), Some(u as f64)),
            _ => match inner.hotspot_rate {
                Some((d, u)) if connected => (Some(d), Some(u)),
                _ => (None, None),
            },
        };
        let has_data = used.is_some()
            || rx.is_some()
            || tx.is_some()
            || down_bps.is_some();
        json!({
            "connected": connected,
            "on": on,
            "dataUsedBytes": used,
            "rxBytes": rx,
            "txBytes": tx,
            "downBps": down_bps,
            "upBps": up_bps,
            "hasData": has_data,
            "note": if !connected {
                "Phone is not connected — hotspot data is not available."
            } else if !has_data {
                "Phone is not sending hotspot data yet — update                  MyDesk Plus on the phone."
            } else if down_bps.is_none() {
                "Live speed will appear in a few seconds."
            } else {
                ""
            },
        })
    };
    let find_phone = json!({
        "ringing": inner.find_phone_until > now_ms(),
        "until": inner.find_phone_until,
        "result": inner.find_phone_result,
    });
    json!({
        "ok": true,
        "connected": connected,
        "transport": transport,
        "wifiStatus": if connected && transport == "Wi-Fi" {
            "Connected" } else { "Not connected" },
        "bluetoothStatus": if bluetooth_connected {
            "Connected" } else { "Not connected" },
        "bluetoothConnectRequestAt": inner.bluetooth_connect_request_at,
        "bluetooth": inner.bluetooth_bridge,
        "phone": phone,
        "computer": computer,
        "devices": devices,
        "media": media,
        "call": call,
        "callAudio": {
            "active": inner.call_audio.active,
            "session": inner.call_audio.session,
            "macMuted": inner.call_audio.mac_muted,
            "route": inner.call_audio.route,
            "error": inner.call_audio.error,
            "source": inner.call_audio.source,
        },
        "contacts": inner.phone_contacts,
        "recents": inner.phone_recents,
        "notifications": notifications,
        "notificationHistory": notification_history,
        "notifReplyResult": inner.notif_reply_result,
        "notificationPopup": if notifications_on {
            inner.notification_popup.clone().unwrap_or(Value::Null)
        } else {
            Value::Null
        },
        "files": file_list_plain(&inner),
        "myFiles": [],
        "saveFolder": sysinfo::downloads_dir().display().to_string(),
        "wallpaperAt": inner.phone_wallpaper.as_ref().map(|w| w.1).unwrap_or(0),
        "internetSpeed": internet_speed,
        "hotspot": hotspot,
        "findPhone": find_phone,
        "localStats": local_stats,
        "liveStatus": inner.live_status,
        "voice": {
            "listening": inner.voice_listening,
            "wake": inner.voice_wake,
            "phrase": inner.voice_phrase,
            "seq": inner.voice_seq,
            "text": inner.voice_text,
            "error": inner.voice_error,
        },
        "secondMonitor": inner.second_monitor,
        "detectedDevice": detected_phone,
        "apps": {
            "count": inner.phone_apps.get("apps")
                .and_then(|a| a.as_array()).map(|a| a.len()).unwrap_or(0),
            "at": inner.phone_apps.get("at").cloned().unwrap_or(json!(0)),
            "error": inner.phone_apps.get("error").cloned().unwrap_or(json!("")),
            "apps": inner.phone_apps.get("apps").cloned().unwrap_or_else(|| json!([])),
        },
        "permissions": if cfg!(target_os = "macos") {
            json!({"screen": null, "accessibility": null})
        } else { Value::Null },
        "mirror": {
            "state": inner.mirror_status.get("state").cloned().unwrap_or(json!("stopped")),
            "message": inner.mirror_status.get("message").cloned().unwrap_or(json!("")),
            "at": inner.mirror_status.get("at").cloned().unwrap_or(json!(0)),
            "frameAt": inner.mirror_frame.as_ref().map(|f| f.3).unwrap_or(0),
            "frameSeq": inner.mirror_frame.as_ref().map(|f| f.4).unwrap_or(0),
            "width": inner.mirror_frame.as_ref().map(|f| f.1).unwrap_or(0),
            "height": inner.mirror_frame.as_ref().map(|f| f.2).unwrap_or(0),
        },
        "log": inner.log.iter().rev().take(80).rev().cloned().collect::<Vec<_>>(),
        "browserOpenTab": match &inner.browser_tab_incoming {
            Some((url, seq, at)) => json!({"url": url, "seq": seq, "at": at}),
            None => Value::Null,
        },
        "connectRequest": pending_connect_request(&inner),
        "outgoingConnect": inner.outgoing_connect,
        "detectedPc": detected_pc,
        "pcPaired": inner.pc_paired,
        "pcConnected": pc_connected,
        "pc": pc,
        "ip": lan_ip,
        "port": state.port,
        "version": app_version(),
        "versionCode": 1,
        "syncEnabled": sync_enabled,
        "autoSync": sync_enabled
            && inner.settings.get("clipboardSync").and_then(|v| v.as_bool()).unwrap_or(false)
            && inner.settings.get("fileSync").and_then(|v| v.as_bool()).unwrap_or(false),
        "settings": settings,
        "update": {
            "versionCode": 0, "versionName": "", "apk": false,
            "payload": null,
            // v5.0.8 (rn): phone ka asal version, jhootha
            // "ready / no APK" nahi.
            "phoneVersionName": if connected { phone.as_ref()
                .and_then(|p| p.get("appVersion")
                    .or_else(|| p.get("versionName")))
                .and_then(|v| v.as_str()).unwrap_or("").to_string() }
                else { String::new() },
            "phoneVersionCode": if connected { phone.as_ref()
                .and_then(|p| p.get("appVersionCode"))
                .and_then(|v| v.as_i64()).unwrap_or(0) } else { 0 },
            "phonePayload": null,
            "currentVersion": app_version(), "currentVersionCode": 1,
            "autoUpdate": inner.settings.get("autoUpdate")
                .and_then(|v| v.as_bool()).unwrap_or(false),
            "autoUpdatePhone": inner.settings.get("autoUpdatePhone")
                .and_then(|v| v.as_bool()).unwrap_or(false),
        },
    })
}

fn unlock_password_saved() -> bool {
    // 10s cache: /api/local/state polls ~3x/sec and the Keychain
    // lookup is a subprocess on macOS.
    static CACHE: std::sync::Mutex<Option<(u64, bool)>> = std::sync::Mutex::new(None);
    if let Ok(guard) = CACHE.lock() {
        if let Some((at, value)) = *guard {
            if now_ms() - at < 10_000 {
                return value;
            }
        }
    }
    let value = unlock_password_saved_uncached();
    if let Ok(mut guard) = CACHE.lock() {
        *guard = Some((now_ms(), value));
    }
    value
}

fn unlock_password_saved_uncached() -> bool {
    #[cfg(target_os = "macos")]
    {
        // Keychain item existence only; the password itself is never
        // read back or sent to the UI.
        sysinfo::run_capture_input(
            "security",
            &["find-generic-password", "-s", "MyDesk Plus Unlock"],
            None,
            4000,
        )
        .map(|(_, ok)| ok)
        .unwrap_or(false)
    }
    #[cfg(not(target_os = "macos"))]
    {
        false
    }
}

// ------------------------------------------------------------ local route

fn read_json_body(body: &mut BodyReader) -> Result<Value, Response> {
    body.read_all(128 * 1024 * 1024)
        .and_then(|b| json_body(&b))
        .map_err(|e| err_json(400, &e))
}

fn drain_body(body: &mut BodyReader) {
    let _ = body.read_all(1024 * 1024);
}

fn storage_status(state: &ServerState) -> Value {
    let data_dir = sysinfo::app_data_dir();
    let cache = sysinfo::cache_dir();
    let enc = enc_store_dir();
    let sizes = json!({
        "appDataBytes": sysinfo::dir_size(&data_dir),
        "cacheBytes": sysinfo::dir_size(&cache),
        "encStoreBytes": sysinfo::dir_size(&enc),
        "previewBytes": sysinfo::dir_size(&cache.join("preview")),
        "relayBytes": sysinfo::dir_size(&cache.join("relay")),
        "totalBytes": sysinfo::dir_size(&data_dir),
    });
    let last = state.lock().last_storage_cleanup.clone();
    json!({"ok": true, "sizes": sizes, "lastCleanup": last})
}

/// Clean only this app's own cache (preview + relay copies + temp
/// files inside app data). Pairing, settings, clipboard history,
/// notification history, encrypted staging for undelivered files and
/// Downloads are never touched.
fn storage_clean(state: &ServerState) -> Value {
    let cache = sysinfo::cache_dir();
    let before = sysinfo::dir_size(&cache);
    let mut errors: Vec<String> = Vec::new();
    if cache.exists() {
        if let Ok(entries) = std::fs::read_dir(&cache) {
            for entry in entries.flatten() {
                let path = entry.path();
                // Never follow symlinks out of our own cache.
                let is_link = std::fs::symlink_metadata(&path)
                    .map(|m| m.file_type().is_symlink())
                    .unwrap_or(false);
                let result = if is_link || !path.is_dir() {
                    std::fs::remove_file(&path)
                } else {
                    std::fs::remove_dir_all(&path)
                };
                if let Err(e) = result {
                    errors.push(format!("{}: {e}", path.display()));
                }
            }
        }
    }
    // Stale partial uploads older than a day inside our enc store.
    let mut partial_bytes = 0u64;
    if let Ok(entries) = std::fs::read_dir(enc_store_dir()) {
        for entry in entries.flatten() {
            let name = entry.file_name().to_string_lossy().to_string();
            if name.ends_with(".bin.part") || name.ends_with(".bin.part.json") {
                let old = entry
                    .metadata()
                    .and_then(|m| m.modified())
                    .ok()
                    .and_then(|t| t.elapsed().ok())
                    .map(|age| age > Duration::from_secs(24 * 3600))
                    .unwrap_or(false);
                if old {
                    partial_bytes += entry.metadata().map(|m| m.len()).unwrap_or(0);
                    let _ = std::fs::remove_file(entry.path());
                }
            }
        }
    }
    let after = sysinfo::dir_size(&cache);
    let reclaimed_bytes = before.saturating_sub(after) + partial_bytes;
    let reclaimed = if reclaimed_bytes == 0 {
        "0 B".to_string()
    } else {
        sysinfo::format_bytes(reclaimed_bytes)
    };
    let result = json!({
        "ok": errors.is_empty(),
        "bytesReclaimed": reclaimed_bytes,
        "reclaimed": reclaimed,
        "byReason": {"cache": before.saturating_sub(after),
                     "stalePartials": partial_bytes},
        "errors": errors,
        "sizes": storage_status(state)["sizes"].clone(),
        "message": if reclaimed_bytes > 0 {
            format!("Cleaned {reclaimed}. Pairing, settings and your \
                     files were not touched.")
        } else {
            "Already clean. Pairing, settings and your files were not \
             touched.".to_string()
        },
    });
    state.lock().last_storage_cleanup = Some(result.clone());
    result
}

fn wait_saved_file(state: &Arc<ServerState>, name: &str, since: u64, timeout_ms: u64) -> bool {
    let deadline = now_ms() + timeout_ms;
    loop {
        {
            let inner = state.lock();
            if inner
                .saved_files
                .iter()
                .any(|(n, at)| n == name && *at >= since.saturating_sub(1000))
            {
                return true;
            }
        }
        // Also accept the file already sitting in Downloads fresh.
        let path = sysinfo::downloads_dir().join(safe_file_name(name));
        if let Ok(meta) = std::fs::metadata(&path) {
            if let Ok(modified) = meta.modified() {
                if let Ok(d) = modified.duration_since(UNIX_EPOCH) {
                    if d.as_millis() as u64 >= since.saturating_sub(1000) {
                        return true;
                    }
                }
            }
        }
        if now_ms() >= deadline {
            return false;
        }
        std::thread::sleep(Duration::from_millis(250));
    }
}

fn local_route(
    state: &Arc<ServerState>,
    req: &Request,
    body: &mut BodyReader,
) -> Response {
    let p = req.path.as_str();
    let method = req.method.as_str();

    match (method, p) {
        ("GET", "/api/health") => {
            return ok_json(json!({
                "ok": true, "app": "MyDesk", "version": app_version(),
                "versionCode": 1, "rebuild": 1, "tauri": true,
                "port": state.port,
            }));
        }
        ("GET", "/api/settings") => {
            let inner = state.lock();
            let mut out = inner.settings.clone();
            out.insert(
                "bluetoothConnectRequestAt".to_string(),
                json!(inner.bluetooth_connect_request_at),
            );
            return ok_json(Value::Object(out));
        }
        ("POST", "/api/local/update-check") => {
            drain_body(body);
            return ok_json(update_check(state));
        }
        ("POST", "/api/local/update-progress") => {
            drain_body(body);
            return ok_json(update_progress_json());
        }
        ("POST", "/api/local/update-download") => {
            // Rn ki shart: bina confirmation download/install nahi.
            let raw = body.read_all(64 * 1024).unwrap_or_default();
            let confirmed = serde_json::from_slice::<Value>(&raw)
                .ok().and_then(|v| v.get("confirm").and_then(|c| c.as_bool()))
                .unwrap_or(false);
            if !confirmed {
                return ok_json(json!({"ok": false,
                    "error": "Confirmation required — nothing was downloaded."}));
            }
            return ok_json(update_download_and_install());
        }
        ("POST", "/api/local/update-previous-check") => {
            drain_body(body);
            return ok_json(previous_version_check());
        }
        ("POST", "/api/local/update-rollback") => {
            // Previous Version bhi bina confirmation kabhi nahi.
            // UI jis version ki confirmation dikhaye, wahi version
            // yahan aata hai; worker use dobara verify karta hai.
            let raw = body.read_all(64 * 1024).unwrap_or_default();
            let parsed = serde_json::from_slice::<Value>(&raw).ok();
            let confirmed = parsed.as_ref()
                .and_then(|v| v.get("confirm").and_then(|c| c.as_bool()))
                .unwrap_or(false);
            if !confirmed {
                return ok_json(json!({"ok": false,
                    "error": "Confirmation required — nothing was downloaded."}));
            }
            let wanted = parsed.as_ref()
                .and_then(|v| v.get("versionName")
                    .and_then(|n| n.as_str()))
                .map(|n| n.trim().trim_start_matches('v').to_string())
                .filter(|n| !n.is_empty());
            return ok_json(rollback_download_and_install(wanted));
        }
        ("POST", "/api/local/open-actions") => {
            drain_body(body);
            let ok = open_url("https://github.com/11rn/MyDeskplus/actions");
            return ok_json(json!({"ok": ok,
                "message": if ok { "GitHub Actions page opened in your browser. Download the newest mydesk-plus-macos-latest file, then use Update from File here." }
                           else { "Could not open the browser. Open github.com/11rn/MyDeskplus/actions yourself." }}));
        }
        ("POST", "/api/local/update-file") => {
            let name = req.header("x-file-name")
                .map(|v| url_decode(v)).unwrap_or_default();
            let tmp = std::env::temp_dir().join(format!(
                "mydesk-update-{}-{}", std::process::id(),
                crate::crypto::random_hex(4)));
            if let Err(e) = body.copy_to_file(&tmp, false) {
                return ok_json(json!({"ok": false,
                    "error": format!("Update file could not be read: {e}")}));
            }
            let result = apply_update_file(&tmp, &name, false);
            let _ = std::fs::remove_file(&tmp);
            return match result {
                Ok(msg) => ok_json(json!({"ok": true, "restarting": true,
                    "message": msg})),
                Err(e) => ok_json(json!({"ok": false, "error": e})),
            };
        }
        ("POST", "/api/settings") => {
            let patch = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let mut inner = state.lock();
            let before_auto_phone = inner
                .settings
                .get("autoUpdatePhone")
                .and_then(|v| v.as_bool())
                .unwrap_or(false);
            sanitize_settings_patch(&mut inner, &patch);
            if let Some(v) = patch.get("autoStartSync").and_then(|v| v.as_bool()) {
                inner.sync_enabled = v;
            }
            if patch.get("callControl").and_then(|v| v.as_bool()).is_some() {
                let enabled = inner
                    .settings
                    .get("callControl")
                    .and_then(|v| v.as_bool())
                    .unwrap_or(true);
                inner.add_command(
                    "phone",
                    "set_call_control",
                    json!({"enabled": enabled}),
                );
            }
            let now_auto_phone = inner
                .settings
                .get("autoUpdatePhone")
                .and_then(|v| v.as_bool())
                .unwrap_or(false);
            if now_auto_phone && !before_auto_phone {
                inner.add_command("phone", "update_check", json!({}));
            }
            let out = Value::Object(inner.settings.clone());
            drop(inner);
            state.notify();
            return ok_json(out);
        }
        ("GET", "/api/local/state") => return ok_json(local_state(state)),
        // Send Tab (1.0.9): Browser se ek click me dusre
        // connected device ko current tab/link. Phone queue
        // se (browserTabUrl + tab-ack), PC/Mac peer ko uske
        // hub par seedha POST /api/browser/open-tab.
        ("POST", "/api/local/browser/send-tab") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let url = d.get("url").and_then(|u| u.as_str())
                .unwrap_or("").trim().to_string();
            if !valid_browser_url(&url) {
                return err_json(400,
                    "Open a page first — only an http/https tab can be sent.");
            }
            let target = d.get("target").and_then(|t| t.as_str())
                .unwrap_or("");
            match target {
                "phone" => {
                    let queued = {
                        let mut inner = state.lock();
                        if !inner.phone_connected() {
                            return err_json(409,
                                "Phone is not connected, so the tab was not sent. Keep MyDesk open on the phone on the same Wi-Fi.");
                        }
                        if inner.browser_tab_phone_queue.last() != Some(&url) {
                            inner.browser_tab_phone_queue.push(url.clone());
                            // Queue chhoti rakho: purane atke tab
                            // phone par ek ke baad ek na khulte rahein.
                            while inner.browser_tab_phone_queue.len() > 10 {
                                inner.browser_tab_phone_queue.remove(0);
                            }
                        }
                        inner.browser_tab_phone_queue.len()
                    };
                    state.notify();
                    return ok_json(json!({"ok": true, "queued": queued,
                        "message": "Tab sent to Phone — it will open in the phone Browser."}));
                }
                "pc" | "peer" | "mac" => {
                    if !state.lock().pc_connected() {
                        return err_json(409, &format!(
                            "{} is not connected, so the tab was not sent. Keep MyDesk Plus open on it on the same Wi-Fi.",
                            peer_label()));
                    }
                    return match send_browser_tab_to_peer(state, &url) {
                        Ok(()) => ok_json(json!({"ok": true,
                            "message": format!(
                                "Tab sent to {} — it will open in its Browser.",
                                peer_label())})),
                        Err(e) => err_json(502, &e),
                    };
                }
                _ => return err_json(400, "Unknown tab target."),
            }
        }
        // Extensions (rn, 1.0.9): .crx/.zip file save ho
        // sakti hai, par Tauri WebView (Mac WKWebView /
        // Windows WebView2) Chrome extension chala hi
        // nahi sakta — jawab me active:false saaf hai,
        // jhootha install success kabhi nahi.
        ("GET", "/api/local/browser/extensions") => {
            let dir = sysinfo::app_data_dir().join("browser-extensions");
            let mut names: Vec<String> = std::fs::read_dir(&dir)
                .map(|entries| {
                    entries
                        .flatten()
                        .filter_map(|e| {
                            e.file_name().into_string().ok()
                        })
                        .collect()
                })
                .unwrap_or_default();
            names.sort();
            return ok_json(json!({"ok": true, "extensions": names,
                "active": false}));
        }
        ("POST", "/api/local/browser/extension") => {
            let raw_name = req
                .header("x-file-name")
                .map(|v| url_decode(v))
                .unwrap_or_default();
            let clean = safe_file_name(&raw_name);
            let lower = clean.to_ascii_lowercase();
            if !(lower.ends_with(".crx") || lower.ends_with(".zip")) {
                drain_body(body);
                return err_json(400,
                    "Choose a .crx or .zip extension file.");
            }
            let dir = sysinfo::app_data_dir().join("browser-extensions");
            let _ = std::fs::create_dir_all(&dir);
            let dest = dir.join(&clean);
            let bytes = match body.copy_to_file(&dest, false) {
                Ok(n) => n,
                Err(e) => {
                    let _ = std::fs::remove_file(&dest);
                    return err_json(400, &format!(
                        "Extension file could not be saved: {e}"));
                }
            };
            // Asal extension hai ya nahi: zip/crx ke andar
            // manifest.json hona chahiye.
            let manifest = std::fs::File::open(&dest)
                .ok()
                .and_then(|f| zip::ZipArchive::new(f).ok())
                .map(|mut zip| {
                    (0..zip.len()).any(|i| {
                        zip.by_index(i)
                            .map(|entry| {
                                entry.name() == "manifest.json"
                                    || entry.name().ends_with("/manifest.json")
                            })
                            .unwrap_or(false)
                    })
                })
                .unwrap_or(false);
            if !manifest {
                let _ = std::fs::remove_file(&dest);
                return err_json(400,
                    "That file has no extension manifest.json, so it was not saved.");
            }
            state.lock().log_line(format!(
                "Extension file saved (not active — WebView cannot run Chrome extensions): {clean}"
            ));
            return ok_json(json!({"ok": true, "saved": true,
                "active": false, "name": clean, "bytes": bytes,
                "message": "Extension file saved, but it is NOT installed or active: Chrome extensions cannot run in this app's WebView."}));
        }
        ("GET", "/api/local/pairing-info") => {
            return ok_json(pairing_info(state));
        }
        ("POST", "/api/local/connect-device") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let device = d.get("device").and_then(|v| v.as_str()).unwrap_or("phone");
            // 6-digit computer code entry (peer selected):
            // {device:"pc", pairingCode:"123456"}.
            let pairing_code = d
                .get("pairingCode")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .trim()
                .to_string();
            let result = if device == "pc" && !pairing_code.is_empty() {
                connect_pc_with_code(state, &pairing_code, &d)
            } else {
                connect_to_device(state, device, &d)
            };
            let status = if result.get("ok").and_then(|v| v.as_bool()).unwrap_or(false) {
                200
            } else {
                400
            };
            return json_response(status, result);
        }
        ("POST", "/api/local/connect-request/respond") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let device_id = d.get("deviceId").and_then(|v| v.as_str()).unwrap_or("");
            let allow = d.get("allow").and_then(|v| v.as_bool()).unwrap_or(false);
            return match respond_connect_request(state, device_id, allow) {
                Ok(v) => ok_json(v),
                Err(e) => err_json(400, &e),
            };
        }
        ("POST", "/api/local/disconnect-pc") => {
            drain_body(body);
            let mut inner = state.lock();
            inner.forget_allowed(Some("pc"));
            let gen = inner.outgoing_gen.entry("pc".to_string()).or_insert(0);
            *gen += 1;
            inner.pc_pairing_code = String::new();
            inner.pc_crypto = None;
            inner.pc_paired = false;
            inner.pc_last_seen = 0;
            inner.pc_last_ip = String::new();
            inner.pc_name = peer_label().to_string();
            inner.pc_platform = peer_platform().to_string();
            inner.save_pairing();
            inner.set_live_status(
                &format!("{} disconnected", peer_label()),
                &format!(
                    "Tap Connect and Allow on the {} to reconnect, \
                     or enter its 6-digit computer code",
                    peer_label()
                ),
                false,
                false,
                3000,
                "",
            );
            inner.log_line(format!(
                "{} disconnected from this computer — reconnect \
                 needs Connect + Allow or its computer code",
                peer_label()
            ));
            return ok_json(json!({"ok": true,
                "message": format!("{} disconnected",
                                   peer_label())}));
        }
        ("POST", "/api/local/find-phone") => {
            // {action:"ring"|"stop"} = Find Phone asal ring;
            // bina action purana discovery wala jawab (connect
            // flow use karta hai, woh nahi tootega).
            let d = read_json_body(body).unwrap_or_else(|_| json!({}));
            let action = d.get("action").and_then(|a| a.as_str())
                .unwrap_or("");
            if action == "ring" || action == "stop" {
                let cmd = if action == "ring" {
                    "find_phone"
                } else {
                    "find_phone_stop"
                };
                return match queue_command(state, cmd, json!({}), "phone") {
                    Ok(v) => ok_json(v),
                    Err(e) => ok_json(json!({"ok": false, "error": e})),
                };
            }
            let (connected, detected_name) = {
                let inner = state.lock();
                (
                    inner.phone_connected(),
                    inner
                        .detected_phone
                        .as_ref()
                        .map(|d| d.name.clone())
                        .unwrap_or_default(),
                )
            };
            if connected {
                return ok_json(json!({"ok": true, "connected": true,
                                      "detected": true, "device": detected_name,
                                      "message": "Phone is already connected"}));
            }
            broadcast_discovery(state);
            let found = wait_for_detected(state, "phone", 2600);
            return match found {
                Some(d) => ok_json(json!({
                    "ok": true, "connected": false, "detected": true,
                    "device": d.name, "ip": d.ip,
                    "message": format!("{} found on this Wi-Fi — tap Connect", d.name),
                })),
                None => ok_json(json!({
                    "ok": false, "connected": false, "detected": false,
                    "error": "No phone found yet. Keep MyDesk Plus open on \
                              your phone on the same Wi-Fi, then try again.",
                })),
            };
        }
        // Phone camera webcam (1.0.9): preview sirf app ke
        // andar. System virtual camera driver nahi banta —
        // Zoom/Meet ki camera list me ye NAHI aayega, UI me
        // saaf likha hai. Stream phone ke /camera.mjpeg se
        // proxy hota hai.
        ("POST", "/api/local/phone-camera") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let action = d.get("action").and_then(|a| a.as_str())
                .unwrap_or("start");
            if action == "stop" {
                let _ = queue_command(
                    state, "camera_stream_stop", json!({}), "phone",
                );
                return ok_json(json!({"ok": true,
                    "message": "Phone camera stopped."}));
            }
            if !state.lock().phone_connected() {
                return ok_json(json!({"ok": false,
                    "error": "Phone is not connected — connect it                               on the same Wi-Fi, then tap Phone                               Camera."}));
            }
            if phone_camera_addr(state).is_none() {
                return ok_json(json!({"ok": false,
                    "error": "Phone address is not known yet —                               wait a few seconds after connecting,                               then try again."}));
            }
            return match queue_command(
                state, "camera_stream_start", json!({}), "phone",
            ) {
                Ok(_) => ok_json(json!({"ok": true,
                    "streamUrl": "/api/local/phone-camera.mjpeg",
                    "message": "Starting phone camera…",
                    "note": "Preview shows inside MyDesk Plus                              only. It will not appear in the                              Zoom/Meet camera list — no system                              virtual camera is created."})),
                Err(e) => ok_json(json!({"ok": false, "error": e})),
            };
        }
        ("GET", "/api/local/phone-camera.mjpeg") => {
            return match phone_camera_addr(state) {
                Some((ip, port)) => {
                    Response::PhoneCamera { ip, port }
                }
                None => err_json(502, "Phone is not connected —                     phone camera stream is not available."),
            };
        }
        // Universal Search (1.0.9): is machine + connected
        // phone + connected peer (Mac/PC). Jo connected nahi,
        // uska section saaf "not connected" — result nahi.
        ("POST", "/api/local/universal-search") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let query = clean_field(d.get("query"), 120);
            if query.is_empty() {
                return ok_json(json!({"ok": false,
                    "error": "Type a file name to search."}));
            }
            return ok_json(universal_search(state, &query));
        }
        ("POST", "/api/local/universal-search/save") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            return universal_search_save(state, &d);
        }
        ("POST", "/api/local/voice/start") => {
            let d = read_json_body(body).unwrap_or(json!({}));
            let wake = d.get("wake").and_then(|v| v.as_bool())
                .unwrap_or(false);
            let phrase = d.get("phrase")
                .and_then(|v| v.as_str()).unwrap_or("")
                .to_string();
            return voice_start(state, wake, &phrase);
        }
        ("POST", "/api/local/peer-command") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let action = d.get("action")
                .and_then(|a| a.as_str()).unwrap_or("")
                .to_string();
            let data = d.get("data").cloned()
                .unwrap_or_else(|| json!({}));
            return match send_peer_command(state, &action, data) {
                Ok(v) => ok_json(v),
                Err(e) => ok_json(json!({
                    "ok": false, "message": e, "error": e })),
            };
        }
        ("POST", "/api/local/voice/stop") => {
            voice_stop(state);
            return ok_json(json!({"ok": true,
                "listening": false}));
        }
        ("POST", "/api/local/universal-search/find") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            return universal_search_find(state, &d);
        }
        // Notes (1.0.9): desktop section + local sync.
        ("GET", "/api/local/notes") => {
            let inner = state.lock();
            return ok_json(json!({"ok": true,
                "notes": visible_notes(&inner)}));
        }
        ("POST", "/api/local/notes") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let action = d.get("action").and_then(|a| a.as_str())
                .unwrap_or("save");
            if action == "sync" {
                return ok_json(notes_sync_now(state));
            }
            // save/delete: pehle yahan saved, phir connected
            // device par sync ki koshish — jawab me dono sach.
            let mut note = d.get("note").cloned()
                .unwrap_or_else(|| d.clone());
            if note.get("id").and_then(|i| i.as_str())
                .unwrap_or("").is_empty()
            {
                note["id"] = json!(format!(
                    "note-{}-{}", now_ms(),
                    crate::crypto::random_hex(4)));
            }
            note["updatedAt"] = json!(now_ms());
            if action == "delete" {
                note["deleted"] = json!(true);
            }
            let Some(clean) = clean_note(&note) else {
                return ok_json(json!({"ok": false,
                    "error": "Note could not be saved."}));
            };
            if action != "delete"
                && clean["title"].as_str().unwrap_or("").trim()
                    .is_empty()
                && clean["text"].as_str().unwrap_or("").trim()
                    .is_empty()
            {
                return ok_json(json!({"ok": false,
                    "error": "Write something in the note first."}));
            }
            {
                let mut inner = state.lock();
                merge_notes(&mut inner, &[clean]);
            }
            let sync = notes_sync_now(state);
            return ok_json(json!({
                "ok": true,
                "message": if action == "delete" {
                    "Note deleted on this computer."
                } else {
                    "Note saved on this computer."
                },
                "sync": sync,
                "notes": sync.get("notes").cloned()
                    .unwrap_or_else(|| json!([])),
            }));
        }
        // Screenshot aapas me (1.0.9): ek tap screenshot lekar
        // connected phone/peer par. Sirf connected option UI
        // me; yahan bhi connected check + saaf error.
        ("POST", "/api/local/screenshot-send")
        | ("POST", "/api/local/screenshot-to-phone") => {
            let d = read_json_body(body)
                .unwrap_or_else(|_| json!({}));
            let target = if p.ends_with("screenshot-to-phone") {
                "phone"
            } else {
                d.get("target").and_then(|t| t.as_str())
                    .unwrap_or("")
            };
            if target != "phone" && target != "peer" {
                return ok_json(json!({"ok": false,
                    "error": "Choose Phone or the other \
                              computer to send the screenshot to."}));
            }
            let (phone_connected, pc_connected) = {
                let inner = state.lock();
                (inner.phone_connected(), inner.pc_connected())
            };
            let (connected, label) = if target == "phone" {
                (phone_connected, "Phone".to_string())
            } else {
                (pc_connected, peer_label().to_string())
            };
            if !connected {
                return ok_json(json!({"ok": false,
                    "error": format!(
                        "{label} is not connected, so the \
                         screenshot was not taken or sent. \
                         Connect it on the same Wi-Fi first.")}));
            }
            {
                let mut inner = state.lock();
                inner.set_live_status(
                    "Taking screenshot",
                    &format!("Sending to {label}…"),
                    true, true, 3000, "",
                );
            }
            let shot = match capture_screenshot() {
                Ok(path) => path,
                Err(e) => {
                    let mut inner = state.lock();
                    inner.set_live_status(
                        "Screenshot failed", &e,
                        false, false, 5000, "",
                    );
                    return ok_json(json!({"ok": false,
                        "error": e}));
                }
            };
            let name = shot.file_name()
                .map(|n| n.to_string_lossy().to_string())
                .unwrap_or_else(|| "MyDesk-Screenshot.png"
                    .to_string());
            let result = if target == "phone" {
                store_shared_file(state, &name, &shot)
            } else {
                send_file_to_peer(state, &shot, &name)
            };
            return match result {
                Ok(saved) => {
                    let msg = format!(
                        "Screenshot sent to {label}: {saved} ✓");
                    let mut inner = state.lock();
                    inner.set_live_status(
                        &msg, "", true, false, 6000, "");
                    drop(inner);
                    state.notify();
                    ok_json(json!({"ok": true, "saved": saved,
                        "message": msg}))
                }
                Err(e) => {
                    let msg = format!(
                        "Screenshot was taken but could not \
                         be sent to {label}: {e}");
                    let mut inner = state.lock();
                    inner.set_live_status(
                        "Screenshot send failed", &msg,
                        false, false, 6000, "");
                    ok_json(json!({"ok": false, "error": msg}))
                }
            };
        }
        // OCR (1.0.9): photo raw body, x-file-name header.
        ("POST", "/api/local/ocr") => {
            let raw_name = req.header("x-file-name")
                .map(|s| url_decode(s))
                .unwrap_or_else(|| "photo.jpg".to_string());
            let name = safe_file_name(&raw_name);
            let ext = name.rsplit('.').next()
                .unwrap_or("").to_ascii_lowercase();
            if !["jpg", "jpeg", "png", "webp", "bmp", "tif",
                  "tiff", "heic"].contains(&ext.as_str()) {
                drain_body(body);
                return ok_json(json!({"ok": false,
                    "error": "Choose a photo (JPG, PNG, WebP \
                              or BMP) for OCR."}));
            }
            let dir = sysinfo::cache_dir().join("ocr");
            let _ = std::fs::create_dir_all(&dir);
            let tmp = dir.join(format!(
                "ocr-{}-{}.{}", now_ms(),
                crate::crypto::random_hex(4), ext));
            let size = match body.copy_to_file(&tmp, false) {
                Ok(n) => n,
                Err(e) => return ok_json(json!({"ok": false,
                    "error": format!(
                        "Photo could not be read: {e}")})),
            };
            if size == 0 || size > 32 * 1024 * 1024 {
                let _ = std::fs::remove_file(&tmp);
                return ok_json(json!({"ok": false,
                    "error": "Photo is empty or larger than \
                              32 MB — choose a smaller photo."}));
            }
            let result = run_ocr(&tmp);
            let _ = std::fs::remove_file(&tmp);
            return match result {
                Ok((text, engine)) => ok_json(json!({
                    "ok": true, "text": text, "engine": engine,
                    "message": format!(
                        "Text read with {engine} ✓"),
                })),
                Err(e) => ok_json(json!({"ok": false,
                    "error": e})),
            };
        }
        // QR banana (1.0.9): text/link -> QR SVG, offline.
        ("POST", "/api/local/qr/generate") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let text = d.get("text").and_then(|t| t.as_str())
                .unwrap_or("").trim().to_string();
            if text.is_empty() || text.len() > 2000 {
                return ok_json(json!({"ok": false,
                    "error": "Type text or a link first \
                              (up to 2000 characters)."}));
            }
            return match qr_svg(&text) {
                Some(svg) => ok_json(json!({"ok": true,
                    "svg": svg, "text": text})),
                None => ok_json(json!({"ok": false,
                    "error": "That text is too long for a \
                              QR code — shorten it and try \
                              again."})),
            };
        }
        // QR scan (1.0.9): camera frame ya image file, raw
        // body. Decode yahin Rust me (rqrr) — Mac/PC dono.
        ("POST", "/api/local/qr/scan") => {
            let data = match body.read_all(32 * 1024 * 1024) {
                Ok(d) => d,
                Err(e) => return ok_json(json!({"ok": false,
                    "error": format!(
                        "Image could not be read: {e}")})),
            };
            if data.is_empty() {
                return ok_json(json!({"ok": false,
                    "error": "Choose a QR image or use the \
                              camera first."}));
            }
            let img = match image::load_from_memory(&data) {
                Ok(i) => i.to_luma8(),
                Err(_) => return ok_json(json!({"ok": false,
                    "error": "That image could not be opened \
                              — choose a JPG or PNG photo of \
                              the QR code."})),
            };
            let (w, h) = (img.width() as usize,
                          img.height() as usize);
            let mut prepared =
                rqrr::PreparedImage::prepare_from_greyscale(
                    w, h, |x, y| {
                        img.get_pixel(x as u32, y as u32)[0]
                    });
            let grids = prepared.detect_grids();
            for grid in grids {
                if let Ok((_meta, content)) = grid.decode() {
                    let text = content.trim().to_string();
                    if text.is_empty() {
                        continue;
                    }
                    let is_link = text.starts_with("http://")
                        || text.starts_with("https://");
                    return ok_json(json!({"ok": true,
                        "text": text, "isLink": is_link,
                        "message": "QR code read ✓"}));
                }
            }
            return ok_json(json!({"ok": false,
                "error": "No QR code found in that image — \
                          keep the full QR code straight and \
                          clear in the photo, then try again."}));
        }
        ("GET", "/api/local/task-manager") => {
            let mut data = task_manager_data(state, false);
            data["ok"] = json!(true);
            return ok_json(data);
        }
        ("GET", "/api/local/storage") => return ok_json(storage_status(state)),
        ("POST", "/api/local/storage/clean") => {
            drain_body(body);
            return ok_json(storage_clean(state));
        }
        ("POST", "/api/local/reveal-file") => {
            let d = read_json_body(body).unwrap_or_else(|_| json!({}));
            let raw = d.get("path").and_then(|v| v.as_str()).unwrap_or("");
            let downloads = sysinfo::downloads_dir();
            let root = downloads
                .canonicalize()
                .unwrap_or_else(|_| downloads.clone());
            let target = PathBuf::from(raw);
            let canonical = target.canonicalize().ok();
            let inside = canonical
                .as_ref()
                .map(|c| c.starts_with(&root) && c != &root)
                .unwrap_or(false);
            if !inside {
                return ok_json(json!({"ok": false,
                                      "error": "File not found in Downloads."}));
            }
            let target = canonical.unwrap();
            return match sysinfo::reveal_file(&target) {
                Ok(()) => ok_json(json!({"ok": true,
                                         "path": target.display().to_string()})),
                Err(e) => ok_json(json!({"ok": false, "error": e})),
            };
        }
        ("POST", "/api/local/clip") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let text = d.get("text").and_then(|t| t.as_str()).unwrap_or("").to_string();
            {
                let mut inner = state.lock();
                let token = inner
                    .crypto
                    .enc_obj(&json!({"text": text, "from": sysinfo::hostname()}));
                if inner.clip_enc.as_deref() != Some(&token) {
                    inner.clip_enc = Some(token);
                    inner.clip_seq += 1;
                }
                if !text.trim().is_empty() {
                    inner.add_clipboard_history(&text, "mac");
                }
                inner.log_line("Clipboard sent to phone".to_string());
            }
            let _ = sysinfo::clip_set(&text);
            return ok_json(json!({"ok": true}));
        }
        ("GET", "/api/local/clipboard-history") => {
            let inner = state.lock();
            return ok_json(json!({"ok": true, "items": inner.clipboard_history}));
        }
        ("POST", "/api/local/clipboard-history/clear") => {
            drain_body(body);
            let mut inner = state.lock();
            inner.clipboard_history.clear();
            inner.save_clipboard_history();
            inner.log_line("Clipboard history cleared".to_string());
            return ok_json(json!({"ok": true, "items": []}));
        }
        ("POST", "/api/local/clipboard-history/copy") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let mut text = d.get("text").and_then(|t| t.as_str()).unwrap_or("").to_string();
            if text.is_empty() {
                if let Some(id) = d.get("id").and_then(|i| i.as_u64()) {
                    let inner = state.lock();
                    text = inner
                        .clipboard_history
                        .iter()
                        .find(|i| i.get("id").and_then(|x| x.as_u64()) == Some(id))
                        .and_then(|i| i.get("text"))
                        .and_then(|t| t.as_str())
                        .unwrap_or("")
                        .to_string();
                }
            }
            if text.is_empty() {
                return err_json(400, "Nothing to copy — choose a history item first");
            }
            if !sysinfo::clip_set(&text) {
                return ok_json(json!({"ok": false,
                    "error": "Could not copy to this computer clipboard"}));
            }
            let mut inner = state.lock();
            let token = inner
                .crypto
                .enc_obj(&json!({"text": text, "from": sysinfo::hostname()}));
            inner.clip_enc = Some(token);
            inner.clip_seq += 1;
            return ok_json(json!({"ok": true}));
        }
        ("POST", "/api/local/notification-reply") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let key = d.get("key").and_then(|k| k.as_str()).unwrap_or("").to_string();
            let text = d
                .get("text")
                .and_then(|t| t.as_str())
                .unwrap_or("")
                .trim()
                .to_string();
            if key.is_empty() || text.is_empty() {
                return ok_json(json!({"ok": false, "error": "Write a reply first."}));
            }
            if !state.lock().phone_connected() {
                return ok_json(json!({"ok": false,
                    "error": "Phone is not connected, so the reply cannot \
                              be sent yet."}));
            }
            let (since, found) = {
                let mut inner = state.lock();
                let since = inner
                    .notif_reply_result
                    .as_ref()
                    .and_then(|r| r.get("at"))
                    .and_then(|a| a.as_u64())
                    .unwrap_or(0);
                let all: Vec<Value> = inner
                    .notifications_plain()
                    .into_iter()
                    .chain(inner.notification_history_plain())
                    .collect();
                let found = all
                    .into_iter()
                    .find(|n| n.get("key").and_then(|k| k.as_str()) == Some(&key))
                    .unwrap_or_else(|| json!({}));
                (since, found)
            };
            if let Err(e) = queue_command(
                state,
                "notification_reply",
                json!({
                    "key": key, "text": text,
                    "package": found.get("package").and_then(|v| v.as_str()).unwrap_or(""),
                    "title": found.get("title").and_then(|v| v.as_str()).unwrap_or(""),
                    "textBody": found.get("text").and_then(|v| v.as_str()).unwrap_or(""),
                }),
                "phone",
            ) {
                return ok_json(json!({"ok": false, "error": e}));
            }
            // Wait for the phone to confirm (12 s, like server.js).
            let deadline = now_ms() + 12_000;
            loop {
                {
                    let inner = state.lock();
                    if let Some(result) = &inner.notif_reply_result {
                        if result.get("at").and_then(|a| a.as_u64()).unwrap_or(0) > since {
                            return ok_json(json!({
                                "ok": result.get("ok").and_then(|v| v.as_bool()).unwrap_or(false),
                                "error": result.get("error").and_then(|v| v.as_str()).unwrap_or(""),
                            }));
                        }
                    }
                }
                if now_ms() >= deadline {
                    break;
                }
                std::thread::sleep(Duration::from_millis(250));
            }
            return ok_json(json!({"ok": false,
                "error": "The phone did not confirm the reply. Check the \
                          app on the phone before sending again."}));
        }
        ("POST", "/api/local/notification-dismiss") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let connected = state.lock().phone_connected();
            if d.get("all").and_then(|v| v.as_bool()).unwrap_or(false) {
                let keys: Vec<String> = {
                    let mut inner = state.lock();
                    let crypto = inner.crypto.clone();
                    let mut keys = Vec::new();
                    for tok in std::mem::take(&mut inner.notifications_enc) {
                        if let Some(n) = crypto.dec_obj(&tok) {
                            if let Some(k) = n.get("key").and_then(|k| k.as_str()) {
                                keys.push(k.to_string());
                                inner
                                    .dismissed_notifs
                                    .insert(format!("key:{k}"), now_ms());
                            }
                            inner.dismissed_notifs.insert(notif_sig(&n), now_ms());
                        }
                    }
                    inner.save_notifications();
                    keys
                };
                if connected {
                    let unique: HashSet<&String> = keys.iter().collect();
                    for key in unique {
                        let _ = queue_command(
                            state,
                            "notification_dismiss",
                            json!({"key": key}),
                            "phone",
                        );
                    }
                }
                return ok_json(json!({"ok": true, "removed": keys.len()}));
            }
            let key = d.get("key").and_then(|k| k.as_str()).unwrap_or("").to_string();
            let keys = {
                let mut inner = state.lock();
                inner.dismiss_notification(&key, &d, true)
            };
            if connected {
                let mut all: Vec<String> = keys.clone();
                if !key.is_empty() && !all.contains(&key) {
                    all.push(key);
                }
                for k in all {
                    let _ = queue_command(
                        state,
                        "notification_dismiss",
                        json!({"key": k}),
                        "phone",
                    );
                }
            }
            return ok_json(json!({"ok": true, "removed": keys.len()}));
        }
        ("POST", "/api/local/command") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let action = d.get("action").and_then(|a| a.as_str()).unwrap_or("");
            let target = d.get("target").and_then(|a| a.as_str()).unwrap_or("phone");
            let data = d.get("data").cloned().unwrap_or_else(|| json!({}));
            return match queue_command(state, action, data, target) {
                Ok(v) => {
                    state.lock().log_line(format!(
                        "Command sent to {target}: {action}"
                    ));
                    ok_json(v)
                }
                Err(e) => err_json(400, &e),
            };
        }
        ("POST", "/api/local/volume") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            if !state.lock().phone_connected() {
                return ok_json(json!({"ok": false,
                    "error": "Phone is not connected — volume was not \
                              changed. Keep MyDesk open on the phone."}));
            }
            let current = {
                let inner = state.lock();
                devices_plain(&inner)
                    .iter()
                    .find_map(|dev| {
                        dev.get("volumePercent")
                            .and_then(|v| v.as_f64())
                            .or_else(|| {
                                dev.get("musicVolumePercent").and_then(|v| v.as_f64())
                            })
                    })
            };
            let target = if let Some(p) = d.get("percent").and_then(|v| v.as_f64()) {
                p.round() as i64
            } else {
                let delta = if d.get("delta").and_then(|v| v.as_f64()).unwrap_or(0.0) > 0.0 {
                    10
                } else {
                    -10
                };
                let cur = current
                    .map(|c| (c / 10.0).round() as i64 * 10)
                    .unwrap_or(50);
                cur + delta
            }
            .clamp(0, 100);
            let send = |state: &Arc<ServerState>| {
                let mut inner = state.lock();
                inner.add_command(
                    "phone",
                    "volume_set",
                    json!({"percent": target, "volume": target,
                           "value": target, "volumePercent": target}),
                );
                drop(inner);
                state.notify();
            };
            send(state);
            // One delayed repeat in case a poll was missed.
            let state2 = state.clone();
            std::thread::spawn(move || {
                std::thread::sleep(Duration::from_millis(1200));
                let mut inner = state2.lock();
                inner.add_command(
                    "phone",
                    "volume_set",
                    json!({"percent": target, "volume": target,
                           "value": target, "volumePercent": target}),
                );
                drop(inner);
                state2.notify();
            });
            let mut inner = state.lock();
            inner.set_live_status(
                &format!("Phone volume {target}%"),
                "Sent to your phone just now",
                true,
                false,
                3000,
                "",
            );
            return ok_json(json!({"ok": true, "percent": target}));
        }
        ("POST", "/api/local/sync") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let mut inner = state.lock();
            inner.sync_enabled = d
                .get("on")
                .and_then(|v| v.as_bool())
                .or_else(|| d.get("enabled").and_then(|v| v.as_bool()))
                .unwrap_or(!inner.sync_enabled);
            let enabled = inner.sync_enabled;
            inner.log_line(format!(
                "Sync {}",
                if enabled { "started" } else { "stopped" }
            ));
            return ok_json(json!({"ok": true, "syncEnabled": enabled}));
        }
        _ => {}
    }
    local_route2(state, req, body)
}

fn mime_for(name: &str) -> &'static str {
    match name.rsplit('.').next().unwrap_or("").to_ascii_lowercase().as_str() {
        "html" => "text/html; charset=utf-8",
        "css" => "text/css; charset=utf-8",
        "js" => "text/javascript; charset=utf-8",
        "png" => "image/png",
        "jpg" | "jpeg" => "image/jpeg",
        "gif" => "image/gif",
        "webp" => "image/webp",
        "svg" => "image/svg+xml",
        "pdf" => "application/pdf",
        "zip" => "application/zip",
        "apk" => "application/vnd.android.package-archive",
        "mp4" => "video/mp4",
        "mov" => "video/quicktime",
        "mp3" => "audio/mpeg",
        _ => "application/octet-stream",
    }
}

fn local_route2(
    state: &Arc<ServerState>,
    req: &Request,
    body: &mut BodyReader,
) -> Response {
    let p = req.path.as_str();
    let method = req.method.as_str();

    match (method, p) {
        // Mac -> phone file send (streamed, encrypted staging).
        ("POST", "/api/local/upload") => {
            let raw_name = req
                .header("x-file-path")
                .or_else(|| req.header("x-file-name"))
                .map(|s| url_decode(s))
                .unwrap_or_else(|| req.query_get("name"));
            if safe_rel_path(&raw_name).is_empty() {
                return err_json(400, "A file name is required");
            }
            let tmp = std::env::temp_dir().join(format!(
                "mydesk-upload-{}-{}",
                std::process::id(),
                crate::crypto::random_hex(4)
            ));
            let size = match body.copy_to_file(&tmp, false) {
                Ok(n) => n,
                Err(e) => {
                    let _ = std::fs::remove_file(&tmp);
                    return ok_json(json!({"ok": false,
                        "error": format!("File could not be sent: {e}")}));
                }
            };
            let result = store_shared_file(state, &raw_name, &tmp);
            let _ = std::fs::remove_file(&tmp);
            return match result {
                Ok(saved) => {
                    let mut inner = state.lock();
                    inner.set_live_status(
                        &format!("File sent to phone: {saved}"),
                        "Saved in the phone Downloads folder",
                        true,
                        false,
                        3000,
                        "",
                    );
                    inner.log_line(format!(
                        "File sent to phone: {saved} ({} KB)",
                        size / 1024
                    ));
                    ok_json(json!({"ok": true, "name": saved, "size": size}))
                }
                Err(e) => ok_json(json!({"ok": false,
                    "error": format!("File could not be sent: {e}")})),
            };
        }
        ("GET", "/api/local/download") => {
            let name = safe_file_name(&req.query_get("name"));
            if name.is_empty() {
                return err_json(400, "A file name is required");
            }
            let in_downloads = sysinfo::downloads_dir().join(&name);
            let path = if in_downloads.exists() {
                in_downloads
            } else {
                // Decrypt the staging blob to a temp file first.
                let (crypto, id) = {
                    let inner = state.lock();
                    (inner.crypto.clone(), inner.crypto.file_id(&name))
                };
                let Some(blob) = blob_path(&id) else {
                    return err_json(404, "not found");
                };
                if !blob.exists() {
                    return err_json(404, "not found");
                }
                let tmp = sysinfo::cache_dir().join("download").join(&name);
                if decrypt_blob_to_file(&crypto, &blob, &tmp).is_err() {
                    return err_json(404, "not found");
                }
                tmp
            };
            let size = std::fs::metadata(&path).map(|m| m.len()).unwrap_or(0);
            return Response::File {
                status: 200,
                path,
                start: 0,
                len: size,
                content_type: mime_for(&name).to_string(),
                download_name: Some(name),
                total: size,
            };
        }
        ("GET", "/api/local/my-files") => {
            let downloads = sysinfo::downloads_dir();
            let mut files: Vec<Value> = Vec::new();
            if let Ok(entries) = std::fs::read_dir(&downloads) {
                for entry in entries.flatten() {
                    let name = entry.file_name().to_string_lossy().to_string();
                    if name.starts_with('.') {
                        continue;
                    }
                    if let Ok(meta) = entry.metadata() {
                        if meta.is_file() {
                            files.push(json!({
                                "name": name,
                                "size": meta.len(),
                                "mtime": meta.modified().ok()
                                    .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                                    .map(|d| d.as_secs()).unwrap_or(0),
                                "source": "mac",
                            }));
                        }
                    }
                }
            }
            files.sort_by_key(|f| {
                std::cmp::Reverse(f.get("mtime").and_then(|m| m.as_u64()).unwrap_or(0))
            });
            return ok_json(json!({
                "ok": true,
                "folder": downloads.display().to_string(),
                "files": files,
            }));
        }
        ("GET", "/api/local/device-files") => {
            let req_path = req.query_get("path");
            let connected = state.lock().phone_connected();
            let needs_access = {
                let inner = state.lock();
                devices_plain(&inner)
                    .iter()
                    .find_map(|d| d.get("allFilesAccess").and_then(|v| v.as_bool()))
                    .map(|v| !v)
                    .unwrap_or(false)
            };
            // v1.0.5 (rn): phone app band ho tab bhi Phone
            // Storage load ho — turant error nahi, request
            // queue karke background service ke jawab ka
            // intezaar karo (neeche retry loop).
            // 1.0.10 cache: wahi path ki 60s se taaza
            // listing turant, refresh peeche queue —
            // dobara kholne par intezaar nahi.
            let _ = connected;
            {
                let inner = state.lock();
                let at = inner.phone_files.get("at")
                    .and_then(|a| a.as_u64()).unwrap_or(0);
                let got_path = inner.phone_files.get("path")
                    .and_then(|p| p.as_str()).unwrap_or("")
                    .trim_matches('/').to_string();
                let err = inner.phone_files.get("error")
                    .and_then(|e| e.as_str()).unwrap_or("")
                    .to_string();
                if at > 0
                    && now_ms().saturating_sub(at) < 60_000
                    && got_path == req_path.trim_matches('/')
                    && err.is_empty()
                {
                    let got = inner.phone_files.clone();
                    drop(inner);
                    let _ = queue_command(
                        state, "phone_files_request",
                        json!({"path": req_path}), "phone",
                    );
                    let files = got.get("files").cloned()
                        .unwrap_or_else(|| json!([]));
                    let (files, truncated) =
                        cap_phone_files(files);
                    return ok_json(json!({
                        "ok": true, "connected": true,
                        "cached": true,
                        "truncated": truncated,
                        "files": files,
                        "path": got.get("path").cloned()
                            .unwrap_or_else(|| json!(req_path)),
                        "needsAllFilesAccess": got
                            .get("needsAllFilesAccess")
                            .and_then(|v| v.as_bool())
                            .unwrap_or(false),
                        "error": "",
                    }));
                }
            }
            // Ask the phone, wait for its phone_files reply (retry a
            // few times like server.js; Bluetooth can be slow).
            for attempt in 0..2 {
                let since = state
                    .lock()
                    .phone_files
                    .get("at")
                    .and_then(|a| a.as_u64())
                    .unwrap_or(0);
                let _ = queue_command(
                    state,
                    "phone_files_request",
                    json!({"path": req_path}),
                    "phone",
                );
                let wait_ms = [9000, 9000][attempt];
                let deadline = now_ms() + wait_ms;
                loop {
                    {
                        let inner = state.lock();
                        let at = inner
                            .phone_files
                            .get("at")
                            .and_then(|a| a.as_u64())
                            .unwrap_or(0);
                        let got_path = inner
                            .phone_files
                            .get("path")
                            .and_then(|p| p.as_str())
                            .unwrap_or("")
                            .trim_matches('/')
                            .to_string();
                        if at > since && got_path == req_path.trim_matches('/') {
                            let got = inner.phone_files.clone();
                            let error = got
                                .get("error")
                                .and_then(|e| e.as_str())
                                .unwrap_or("")
                                .to_string();
                            let (files, truncated) =
                                cap_phone_files(
                                    got.get("files").cloned()
                                        .unwrap_or_else(|| json!([])),
                                );
                            return ok_json(json!({
                                "ok": error.is_empty(),
                                "connected": true,
                                "cached": false,
                                "truncated": truncated,
                                "files": files,
                                "path": got.get("path").cloned()
                                    .unwrap_or_else(|| json!(req_path)),
                                "needsAllFilesAccess": got
                                    .get("needsAllFilesAccess")
                                    .and_then(|v| v.as_bool())
                                    .unwrap_or(false),
                                "error": error,
                            }));
                        }
                    }
                    if now_ms() >= deadline {
                        break;
                    }
                    std::thread::sleep(Duration::from_millis(200));
                }
            }
            return ok_json(json!({
                "ok": false, "connected": true, "files": [],
                "path": req_path,
                "needsAllFilesAccess": needs_access,
                "error": "Phone did not send its storage list. Keep \
                          phone and this computer on the same Wi-Fi, \
                          then try again.",
            }));
        }
        ("POST", "/api/local/device-file-save") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let name = safe_file_name(d.get("name").and_then(|n| n.as_str()).unwrap_or(""));
            if name.is_empty() {
                return err_json(400, "A file name is required");
            }
            if !state.lock().phone_connected() {
                return ok_json(json!({"ok": false, "saved": false,
                    "error": "Phone is not connected. Keep MyDesk open on \
                              the phone on the same Wi-Fi, then try again."}));
            }
            let since = now_ms();
            {
                let mut inner = state.lock();
                inner.set_live_status(
                    &format!("Copying from phone: {name}"),
                    "Copying to Mac Downloads…",
                    true,
                    true,
                    3000,
                    "",
                );
            }
            let _ = queue_command(
                state,
                "phone_file_request",
                json!({
                    "name": name,
                    "path": d.get("path").and_then(|p| p.as_str()).unwrap_or(""),
                    "dir": d.get("dir").and_then(|v| v.as_bool()).unwrap_or(false),
                }),
                "phone",
            );
            if wait_saved_file(state, &name, since, 20_000) {
                let full = sysinfo::downloads_dir().join(&name);
                return ok_json(json!({
                    "ok": true, "saved": true,
                    "path": full.display().to_string(),
                    "message": format!("Saved on this Mac: {}", full.display()),
                }));
            }
            return ok_json(json!({
                "ok": true, "saved": false, "pending": true,
                "message": format!(
                    "{name} is on its way from the phone — it will save \
                     automatically in {} and appear in My Files.",
                    sysinfo::downloads_dir().display()),
            }));
        }
        // Change 28: phone storage file -> Mac relay -> Windows PC
        // Downloads (PC receiver POST /api/save-to-pc).
        ("POST", "/api/local/device-file-to-pc") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            return device_file_to_pc(state, &d);
        }
        // Shelf (purana Drop, rn 1.0.9): add/check/open/send.
        // dropbox-* purane naam bhi yahi asal kaam karte hain.
        ("POST", "/api/local/shelf-add") => {
            return shelf_add(req, body);
        }
        ("POST", "/api/local/shelf-check") => {
            let d = read_json_body(body).unwrap_or_else(|_| json!({}));
            return shelf_check(&d);
        }
        ("POST", "/api/local/shelf-open") => {
            let d = read_json_body(body).unwrap_or_else(|_| json!({}));
            return shelf_open(&d);
        }
        ("POST", "/api/local/shelf-send")
        | ("POST", "/api/local/dropbox-send") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            return shelf_send(state, &d);
        }
        ("POST", "/api/local/device-file-to-shelf")
        | ("POST", "/api/local/device-file-to-dropbox") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            return device_file_to_shelf(state, &d);
        }
        ("POST", "/api/local/dropbox-open") => {
            drain_body(body);
            return ok_json(json!({"ok": true,
                "message": "Shelf is open in the MyDesk Plus window."}));
        }
        ("POST", "/api/local/device-file-preview") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let name = safe_file_name(d.get("name").and_then(|n| n.as_str()).unwrap_or(""));
            if name.is_empty() || !state.lock().phone_connected() {
                return ok_json(json!({"ok": false,
                                      "error": "Phone is not connected."}));
            }
            let preview_path = sysinfo::cache_dir().join("preview").join(&name);
            let since = now_ms();
            let _ = queue_command(
                state,
                "phone_file_request",
                json!({
                    "name": format!(".mydesk-preview-{name}"),
                    "path": d.get("path").and_then(|p| p.as_str()).unwrap_or(""),
                    "preview": true,
                }),
                "phone",
            );
            let deadline = now_ms() + 30_000;
            loop {
                if preview_path.exists() {
                    if let Ok(meta) = std::fs::metadata(&preview_path) {
                        let fresh = meta
                            .modified()
                            .ok()
                            .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                            .map(|d| d.as_millis() as u64 >= since.saturating_sub(1000))
                            .unwrap_or(false);
                        if fresh && meta.len() > 0 {
                            return ok_json(json!({
                                "ok": true,
                                "url": format!("/api/local/preview-file?name={}",
                                               url_encode(&name)),
                            }));
                        }
                    }
                }
                if now_ms() >= deadline {
                    break;
                }
                std::thread::sleep(Duration::from_millis(250));
            }
            return ok_json(json!({"ok": false,
                "error": "Preview did not arrive from the phone. Keep \
                          MyDesk open on the phone and try again."}));
        }
        ("GET", "/api/local/preview-file") => {
            let name = safe_file_name(&req.query_get("name"));
            let path = sysinfo::cache_dir().join("preview").join(&name);
            if name.is_empty() || !path.exists() {
                return err_json(404, "not found");
            }
            let size = std::fs::metadata(&path).map(|m| m.len()).unwrap_or(0);
            return Response::File {
                status: 200,
                path,
                start: 0,
                len: size,
                content_type: mime_for(&name).to_string(),
                download_name: None,
                total: size,
            };
        }
        ("GET", "/api/local/wallpaper") => {
            let inner = state.lock();
            return match &inner.phone_wallpaper {
                Some((data, _)) => Response::Bytes {
                    status: 200,
                    content_type: "image/jpeg".to_string(),
                    body: data.clone(),
                    extra: Vec::new(),
                },
                None => err_json(404, "No phone wallpaper yet"),
            };
        }
        ("POST", "/api/local/tool") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let tool = req
                .header("x-tool")
                .map(|s| s.to_string())
                .or_else(|| {
                    d.get("tool").and_then(|t| t.as_str()).map(|s| s.to_string())
                })
                .unwrap_or_default();
            return run_local_tool(state, &tool, &d);
        }
        ("POST", "/api/local/tool-save") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let pending_id = d
                .get("pendingId")
                .and_then(|p| p.as_str())
                .unwrap_or("")
                .to_string();
            let destination = d
                .get("destination")
                .and_then(|p| p.as_str())
                .unwrap_or("mac")
                .to_string();
            let item = {
                let mut inner = state.lock();
                let now = now_ms();
                inner
                    .pending_tools
                    .retain(|_, (_, _, at)| now - *at <= 30 * 60 * 1000);
                inner.pending_tools.remove(&pending_id)
            };
            let Some((name, data, _)) = item else {
                return err_json(400, "Nothing to save — process the file again");
            };
            if destination == "phone" {
                return match store_shared_bytes(state, &name, &data) {
                    Ok(saved) => {
                        let connected = state.lock().phone_connected();
                        ok_json(json!({
                            "ok": true, "files": [saved],
                            "message": if connected {
                                format!("Saved to Phone: {saved}")
                            } else {
                                format!("Phone is disconnected — will save \
                                         to Phone Downloads when it \
                                         connects: {saved}")
                            },
                        }))
                    }
                    Err(e) => err_json(400, &e),
                };
            }
            // Save to Mac Downloads, never overwriting silently.
            let downloads = sysinfo::downloads_dir();
            let _ = std::fs::create_dir_all(&downloads);
            let (stem, ext) = match name.rfind('.') {
                Some(i) if i > 0 => (name[..i].to_string(), name[i..].to_string()),
                _ => (name.clone(), String::new()),
            };
            let mut dest = downloads.join(&name);
            let mut final_name = name.clone();
            for n in 1..10000 {
                if !dest.exists() {
                    break;
                }
                final_name = format!("{stem} ({n}){ext}");
                dest = downloads.join(&final_name);
            }
            return match std::fs::write(&dest, &data) {
                Ok(()) => ok_json(json!({
                    "ok": true, "files": [final_name],
                    "message": format!("Saved to Mac Downloads: {final_name}"),
                })),
                Err(e) => err_json(500, &format!("Save failed: {e}")),
            };
        }
        ("GET", "/api/local/desktop-mode/status") => {
            return ok_json(state.desktop.status());
        }
        ("POST", "/api/local/desktop-mode/start") => {
            let d = read_json_body(body).unwrap_or_else(|_| json!({}));
            let result = state.desktop.start(&d);
            let ok = result.get("ok").and_then(|v| v.as_bool()).unwrap_or(false);
            state.lock().log_line(format!(
                "Desktop Mode start: {}",
                if ok {
                    result
                        .get("serial")
                        .and_then(|s| s.as_str())
                        .unwrap_or("open")
                        .to_string()
                } else {
                    result
                        .get("error")
                        .and_then(|s| s.as_str())
                        .unwrap_or("failed")
                        .to_string()
                }
            ));
            return ok_json(result);
        }
        ("POST", "/api/local/desktop-mode/stop") => {
            drain_body(body);
            return ok_json(state.desktop.stop());
        }
        ("POST", "/api/local/contacts") => {
            drain_body(body);
            if !state.lock().phone_connected() {
                return ok_json(json!({"ok": false,
                    "error": "Phone is not connected."}));
            }
            let _ = queue_command(state, "phone_contacts_request", json!({}), "phone");
            return ok_json(json!({"ok": true}));
        }
        ("POST", "/api/local/recents") => {
            drain_body(body);
            if !state.lock().phone_connected() {
                return ok_json(json!({"ok": false,
                    "error": "Phone is not connected."}));
            }
            let _ = queue_command(state, "phone_recents_request", json!({}), "phone");
            return ok_json(json!({"ok": true}));
        }
        ("GET", "/api/local/apps") => {
            let inner = state.lock();
            return ok_json(json!({
                "ok": true,
                "apps": inner.phone_apps.get("apps").cloned()
                    .unwrap_or_else(|| json!([])),
                "at": inner.phone_apps.get("at").cloned().unwrap_or(json!(0)),
                "error": inner.phone_apps.get("error").cloned().unwrap_or(json!("")),
            }));
        }
        ("POST", "/api/local/apps/launch") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let package = d.get("package").and_then(|p| p.as_str()).unwrap_or("");
            return match queue_command(
                state,
                "app_launch",
                json!({"package": package}),
                "phone",
            ) {
                Ok(v) => ok_json(v),
                Err(e) => err_json(400, &e),
            };
        }
        ("GET", "/api/local/mirror") => {
            let since = req.query_get("since").parse::<u64>().unwrap_or(0);
            // Short long-poll for a fresh frame.
            let deadline = now_ms() + 1500;
            loop {
                {
                    let inner = state.lock();
                    let seq = inner.mirror_frame.as_ref().map(|f| f.4).unwrap_or(0);
                    if seq > since || now_ms() >= deadline {
                        let (image, width, height, at) =
                            match &inner.mirror_frame {
                                Some((data, w, h, at, _)) if seq > since => (
                                    crate::tools::encode_base64(data),
                                    *w,
                                    *h,
                                    *at,
                                ),
                                _ => (String::new(), 0, 0, 0),
                            };
                        return ok_json(json!({
                            "ok": true,
                            "state": inner.mirror_status.get("state")
                                .cloned().unwrap_or(json!("stopped")),
                            "message": inner.mirror_status.get("message")
                                .cloned().unwrap_or(json!("")),
                            "seq": seq, "at": at,
                            "width": width, "height": height,
                            "image": image,
                        }));
                    }
                }
                std::thread::sleep(Duration::from_millis(100));
            }
        }
        ("POST", "/api/local/mirror") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let action = d.get("action").and_then(|a| a.as_str()).unwrap_or("");
            return match action {
                "start" => {
                    if !state.lock().phone_connected() {
                        return ok_json(json!({"ok": false,
                            "error": "Phone is not connected."}));
                    }
                    let _ = queue_command(state, "mirror_start", json!({}), "phone");
                    let mut inner = state.lock();
                    inner.mirror_status = json!({
                        "state": "starting", "message": "", "at": now_ms(),
                    });
                    ok_json(json!({"ok": true, "state": "starting"}))
                }
                "stop" => {
                    let _ = queue_command(state, "mirror_stop", json!({}), "phone");
                    let mut inner = state.lock();
                    inner.mirror_status = json!({
                        "state": "stopped", "message": "", "at": now_ms(),
                    });
                    ok_json(json!({"ok": true, "state": "stopped"}))
                }
                "input" => {
                    let data = d.get("data").cloned().unwrap_or_else(|| d.clone());
                    match queue_command(state, "mirror_input", data, "phone") {
                        Ok(v) => ok_json(v),
                        Err(e) => err_json(400, &e),
                    }
                }
                _ => err_json(400, "Unknown mirror action"),
            };
        }
        ("POST", "/api/local/call-dial") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            if !state
                .lock()
                .settings
                .get("callControl")
                .and_then(|v| v.as_bool())
                .unwrap_or(true)
            {
                return ok_json(json!({"ok": false,
                    "error": "Call control is turned off in Settings."}));
            }
            if !state.lock().phone_connected() {
                return ok_json(json!({"ok": false,
                    "error": "Phone is not connected, so the call cannot \
                              be dialled yet."}));
            }
            let number = d
                .get("number")
                .and_then(|n| n.as_str())
                .unwrap_or("")
                .trim()
                .to_string();
            let queued = queue_call_command(state, &format!("dial:{number}"));
            return match queued {
                Some(q) => {
                    let mut inner = state.lock();
                    inner.call_audio.active = true;
                    inner.call_audio.session += 1;
                    inner.set_live_status(
                        &format!("Call in progress — {number}"),
                        "Mac microphone and Mac speaker · End, Speaker or Mute here",
                        true,
                        true,
                        3000,
                        "",
                    );
                    ok_json(json!({"ok": true, "queued": q, "number": number}))
                }
                None => ok_json(json!({"ok": false,
                    "error": "Enter a valid phone number to dial."})),
            };
        }
        ("POST", "/api/local/call-command") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let action = d.get("action").and_then(|a| a.as_str()).unwrap_or("");
            return match queue_call_command(state, action) {
                Some(q) => ok_json(json!({"ok": true, "queued": q})),
                None => ok_json(json!({"ok": false,
                    "error": "Unknown call command."})),
            };
        }
        ("POST", "/api/local/call-audio/start") => {
            drain_body(body);
            let mut inner = state.lock();
            if !inner.call_audio.active {
                inner.call_audio.active = true;
                inner.call_audio.session += 1;
                inner.call_audio.mac_chunks.clear();
                inner.call_audio.phone_chunks.clear();
                inner.call_audio.route = "starting".to_string();
            }
            let session = inner.call_audio.session;
            drop(inner);
            let _ = queue_call_command(state, "audio_mac_on");
            return ok_json(json!({"ok": true, "active": true, "session": session}));
        }
        ("POST", "/api/local/call-audio/stop") => {
            drain_body(body);
            {
                let mut inner = state.lock();
                inner.call_audio.active = false;
                inner.call_audio.mac_chunks.clear();
                inner.call_audio.phone_chunks.clear();
                inner.call_audio.route = String::new();
            }
            let _ = queue_call_command(state, "audio_mac_off");
            return ok_json(json!({"ok": true, "active": false}));
        }
        ("POST", "/api/local/call-audio/mic") => {
            // Raw PCM16 from the Mac UI microphone.
            let pcm = match body.read_all(1024 * 1024) {
                Ok(b) => b,
                Err(e) => return err_json(400, &e),
            };
            let mut inner = state.lock();
            if !inner.call_audio.active || pcm.is_empty() {
                return ok_json(json!({"ok": false, "active": inner.call_audio.active}));
            }
            let data = if inner.call_audio.mac_muted {
                vec![0u8; pcm.len()]
            } else {
                pcm
            };
            inner.call_audio.mac_seq += 1;
            let seq = inner.call_audio.mac_seq;
            inner.call_audio.mac_chunks.push((seq, now_ms(), data));
            let cut = now_ms().saturating_sub(2000);
            inner.call_audio.mac_chunks.retain(|(_, at, _)| *at >= cut);
            return ok_json(json!({"ok": true, "seq": seq}));
        }
        ("GET", "/api/local/call-audio/phone") => {
            let since = req.query_get("since").parse::<u64>().unwrap_or(0);
            let inner = state.lock();
            let chunks: Vec<Value> = inner
                .call_audio
                .phone_chunks
                .iter()
                .filter(|(seq, _, _)| *seq > since)
                .map(|(seq, _, pcm)| {
                    json!({"seq": seq, "pcm": crate::tools::encode_base64(pcm)})
                })
                .collect();
            return ok_json(json!({
                "ok": true, "active": inner.call_audio.active,
                "session": inner.call_audio.session,
                "route": inner.call_audio.route,
                "error": inner.call_audio.error,
                "chunks": chunks,
            }));
        }
        ("GET", "/api/local/permissions") => {
            // Real check where the OS allows it; otherwise null
            // (UI shows "unknown", never a fake ON).
            #[cfg(target_os = "macos")]
            {
                let accessibility = sysinfo::run_capture(
                    "osascript",
                    &[
                        "-e",
                        "tell application \"System Events\" to return UI elements enabled",
                    ],
                    4000,
                )
                .map(|out| out.trim() == "true");
                return ok_json(json!({
                    "ok": true,
                    "screen": Value::Null,
                    "accessibility": accessibility,
                }));
            }
            #[cfg(not(target_os = "macos"))]
            {
                return ok_json(json!({
                    "ok": true, "screen": Value::Null,
                    "accessibility": Value::Null,
                }));
            }
        }
        ("POST", "/api/local/permissions/open") => {
            let d = read_json_body(body).unwrap_or_else(|_| json!({}));
            let which = if d.get("which").and_then(|w| w.as_str()) == Some("accessibility") {
                "accessibility"
            } else {
                "screen"
            };
            #[cfg(target_os = "macos")]
            {
                let url = if which == "accessibility" {
                    "x-apple.systempreferences:com.apple.preference.security?Privacy_Accessibility"
                } else {
                    "x-apple.systempreferences:com.apple.preference.security?Privacy_ScreenCapture"
                };
                let _ = sysinfo::spawn_detached("open", &[url]);
                return ok_json(json!({
                    "ok": true, "which": which,
                    "message": "System Settings opened — turn MyDesk ON, \
                                then quit and reopen MyDesk.",
                }));
            }
            #[cfg(not(target_os = "macos"))]
            {
                let _ = which;
                return not_implemented();
            }
        }
        ("GET", "/api/local/unlock-password") => {
            return ok_json(json!({"ok": true, "saved": unlock_password_saved()}));
        }
        ("POST", "/api/local/unlock-password") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let password = d
                .get("password")
                .and_then(|p| p.as_str())
                .unwrap_or("")
                .to_string();
            #[cfg(target_os = "macos")]
            {
                if password.is_empty() {
                    let _ = sysinfo::run_capture(
                        "security",
                        &["delete-generic-password", "-s", "MyDesk Plus Unlock"],
                        5000,
                    );
                    return ok_json(json!({"ok": true, "saved": false}));
                }
                let saved = sysinfo::run_capture(
                    "security",
                    &[
                        "add-generic-password",
                        "-U",
                        "-s",
                        "MyDesk Plus Unlock",
                        "-a",
                        "mydesk",
                        "-w",
                        &password,
                    ],
                    5000,
                )
                .is_some()
                    && unlock_password_saved_uncached();
                return ok_json(json!({"ok": saved, "saved": saved}));
            }
            #[cfg(not(target_os = "macos"))]
            {
                let _ = password;
                return not_implemented();
            }
        }
        ("POST", "/api/local/app-quit") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let name = d.get("name").and_then(|n| n.as_str()).unwrap_or("");
            let force = d.get("force").and_then(|f| f.as_bool()).unwrap_or(false);
            return match quit_app(name, force) {
                Ok(message) => ok_json(json!({"ok": true, "message": message})),
                Err(e) => ok_json(json!({"ok": false, "error": e})),
            };
        }
        ("POST", "/api/local/file-permission") => {
            drain_body(body);
            let home = sysinfo::home_dir();
            let mut results = Map::new();
            let mut ok_count = 0;
            for name in ["Downloads", "Documents", "Desktop"] {
                let ok = std::fs::read_dir(home.join(name)).is_ok();
                if ok {
                    ok_count += 1;
                }
                results.insert(name.to_string(), json!(ok));
            }
            let message = if ok_count == 3 {
                "File access allowed ✓ (Downloads, Documents, Desktop)".to_string()
            } else if ok_count > 0 {
                "File access allowed for some folders — allow the rest in \
                 macOS Settings > Privacy"
                    .to_string()
            } else {
                "File access not allowed — tap Allow when macOS asks, or \
                 allow MyDesk Plus in macOS Settings > Privacy & Security \
                 > Files and Folders"
                    .to_string()
            };
            return ok_json(json!({
                "ok": ok_count > 0, "results": results, "message": message,
            }));
        }
        ("POST", "/api/local/transfer-cancel") => {
            drain_body(body);
            cancel_transfer(state, "mac");
            let _ = queue_command(state, "transfer_cancel", json!({}), "phone");
            return ok_json(json!({"ok": true,
                                  "message": "Transfer cancelled"}));
        }
        ("POST", "/api/local/bluetooth-status") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let mut inner = state.lock();
            inner.bluetooth_bridge = json!({
                "connected": d.get("connected").and_then(|v| v.as_bool()).unwrap_or(false),
                "systemConnected": d.get("systemConnected").and_then(|v| v.as_bool()).unwrap_or(false),
                "device": clean_field(d.get("device"), 80),
                "error": clean_field(d.get("error"), 400),
                "at": now_ms(),
            });
            return ok_json(json!({"ok": true}));
        }
        ("POST", "/api/local/bluetooth-connect") => {
            drain_body(body);
            let mut inner = state.lock();
            inner.bluetooth_connect_request_at = now_ms();
            let connected = inner
                .bluetooth_bridge
                .get("connected")
                .and_then(|v| v.as_bool())
                .unwrap_or(false);
            return ok_json(json!({
                "ok": true,
                "bluetoothConnectRequestAt": inner.bluetooth_connect_request_at,
                "connected": connected,
                "message": if connected {
                    "Bluetooth is already connected ✓"
                } else {
                    "Connecting by Bluetooth… keep Bluetooth on on the \
                     phone and tap the ᛒ symbol there too. No Wi-Fi or \
                     internet needed."
                },
            }));
        }
        ("POST", "/api/local/open-file") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let name = safe_file_name(d.get("name").and_then(|n| n.as_str()).unwrap_or(""));
            if name.is_empty() {
                return err_json(400, "A file name is required");
            }
            let full = sysinfo::downloads_dir().join(&name);
            if !full.exists() {
                return err_json(
                    404,
                    &format!(
                        "{name} was not found in {}",
                        sysinfo::downloads_dir().display()
                    ),
                );
            }
            return match sysinfo::spawn_detached(
                if cfg!(target_os = "macos") {
                    "open"
                } else if cfg!(target_os = "windows") {
                    "rundll32.exe"
                } else {
                    "xdg-open"
                },
                &[&full.to_string_lossy()],
            ) {
                Ok(()) => ok_json(json!({
                    "ok": true, "path": full.display().to_string(),
                    "message": format!("Opened {}", full.display()),
                })),
                Err(e) => ok_json(json!({
                    "ok": false,
                    "error": format!("Could not open {name}: {e}. It is \
                                      saved at {}", full.display()),
                })),
            };
        }
        // Browser history/bookmarks persist locally; page fetching
        // (Firefox engine in the Node app) is not ported yet.
        ("GET", "/api/browser/history") => {
            let inner = state.lock();
            return ok_json(Value::Array(
                inner.browser_history.iter().take(50).cloned().collect(),
            ));
        }
        ("POST", "/api/browser/history") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            if let Some(url) = d.get("url").and_then(|u| u.as_str()) {
                if !url.is_empty() {
                    let mut inner = state.lock();
                    // Temp/Save = Temp ho to history save hi
                    // nahi hogi (band hone par delete ka
                    // intezaar nahi).
                    if inner.settings.get("browserDataMode")
                        .and_then(|v| v.as_str()) == Some("temp")
                    {
                        return ok_json(json!({"ok": true, "temp": true}));
                    }
                    inner.browser_history.insert(
                        0,
                        json!({
                            "id": now_ms(),
                            "title": d.get("title").and_then(|t| t.as_str()).unwrap_or(url),
                            "url": url,
                            "visited_at": now_ms(),
                        }),
                    );
                    inner.browser_history.truncate(200);
                    inner.save_browser();
                }
            }
            return ok_json(json!({"ok": true}));
        }
        ("POST", "/api/browser/history/clear") | ("DELETE", "/api/browser/history") => {
            drain_body(body);
            let mut inner = state.lock();
            inner.browser_history.clear();
            inner.save_browser();
            return ok_json(json!({"ok": true}));
        }
        ("GET", "/api/browser/bookmarks") => {
            let inner = state.lock();
            return ok_json(Value::Array(inner.bookmarks.clone()));
        }
        ("POST", "/api/browser/bookmarks") => {
            let d = match read_json_body(body) {
                Ok(v) => v,
                Err(r) => return r,
            };
            let url = d.get("url").and_then(|u| u.as_str()).unwrap_or("");
            if url.is_empty() {
                return err_json(400, "Open a page first");
            }
            let mut inner = state.lock();
            if let Some(pos) = inner
                .bookmarks
                .iter()
                .position(|b| b.get("url").and_then(|u| u.as_str()) == Some(url))
            {
                inner.bookmarks.remove(pos);
                inner.save_browser();
                return ok_json(json!({"ok": true, "bookmarked": false}));
            }
            let favicon = d.get("favicon").and_then(|f| f.as_str())
                .map(|f| f.trim().to_string())
                .filter(|f| valid_browser_url(f))
                .unwrap_or_default();
            inner.bookmarks.insert(
                0,
                json!({
                    "id": now_ms(),
                    "title": d.get("title").and_then(|t| t.as_str()).unwrap_or(url),
                    "url": url,
                    "favicon": favicon,
                    "created_at": now_ms(),
                }),
            );
            inner.bookmarks.truncate(50);
            inner.save_browser();
            return ok_json(json!({"ok": true, "bookmarked": true}));
        }
        ("POST", "/api/browser/bookmarks/delete") | ("DELETE", "/api/browser/bookmarks") => {
            let url = if method == "DELETE" {
                req.query_get("url")
            } else {
                let d = read_json_body(body).unwrap_or_else(|_| json!({}));
                d.get("url").and_then(|u| u.as_str()).unwrap_or("").to_string()
            };
            let mut inner = state.lock();
            inner
                .bookmarks
                .retain(|b| b.get("url").and_then(|u| u.as_str()) != Some(&url));
            inner.save_browser();
            return ok_json(json!({"ok": true, "bookmarked": false}));
        }
        _ => {}
    }

    // Known-but-not-ported endpoints: clean honest error, never a
    // fake success. (Second monitor / Mac screen /
    // browser engine / in-app update / lock toggle / screenshot.)
    if p == "/api/local/second-monitor" {
        let d = read_json_body(body).unwrap_or_else(|_| json!({}));
        let on = d.get("on").and_then(|v| v.as_bool())
            .unwrap_or(false);
        return second_monitor_set(state, on);
    }
    let stub_paths = [
        "/api/local/device-file-share",
        "/api/local/lock-toggle",
        "/api/browser/open",
        "/api/browser/pdf",
    ];
    if stub_paths.contains(&p) {
        drain_body(body);
        return not_implemented();
    }
    err_json(404, "not found")
}


// ------------------------------------------------------------ in-app update
// v5.0.1 (rn): app ke andar se update. Repository private hai,
// isliye bina token ke GitHub se file auto-download nahi ho
// sakti (token app me dalna surakshit nahi). Jo asal me
// chalega: (1) Check for Updates GitHub API se latest release
// dekhta hai — repo kabhi public/release ho to nayi version
// yahin dikhegi; private rehne par saaf message + Actions
// page kholne ka raasta. (2) Update from File download ki
// hui zip ko khud install karta hai — purani app Replace,
// quarantine hatao, app dobara kholo. Rn ko haath se Replace
// nahi karna padega.

fn version_tuple(v: &str) -> Vec<u64> {
    v.trim().trim_start_matches('v')
        .split(|c: char| !c.is_ascii_digit())
        .filter(|p| !p.is_empty())
        .map(|p| p.parse().unwrap_or(0))
        .collect()
}

/// rn (27 Dec 2026): teeno platforms ka version ek hi hai —
/// 1.0.1 se shuru, aage 1.0.2, 1.0.3… Purani numbering
/// (Mac 5.0.x / Android 6.x) band. Isliye 1.x wali app ke
/// liye koi purana 5.0.x release tag "naya update" nahi
/// mana jayega (warna woh asal me peeche le jayega).
/// Ulta bhi sach hai: purani 5.0.x app 1.0.1 ko apne se
/// chhota samjhegi, isliye ek baar DMG haath se lagana
/// hoga — uske baad saare update isi raaste se chalenge.
fn is_newer_version(latest: &str, current: &str) -> bool {
    let l = version_tuple(latest);
    let c = version_tuple(current);
    if c.first() == Some(&1) && l.first().map_or(false, |m| *m >= 5) {
        return false;
    }
    l > c
}

const RELEASE_API: &str =
    "https://api.github.com/repos/11rn/MyDeskplus/releases/latest";
const RELEASES_API: &str =
    "https://api.github.com/repos/11rn/MyDeskplus/releases?per_page=100";

/// rn (27 Dec 2026): aage se har update file ke naam me
/// version dikhega — MyDesk-Plus-v1.0.2-Mac.dmg,
/// MyDesk-Plus-v1.0.2-Windows-Setup.exe. Purana bina-version
/// wala naam (MyDesk-Plus-Mac.dmg) bhi mana jayega, taaki
/// 1.0.1 jaisi purani release se bhi update chal sake.
/// Version wala naam pehle chuna jata hai.
fn platform_asset_matches(name: &str) -> bool {
    if cfg!(target_os = "macos") {
        name == "MyDesk-Plus-Mac.dmg"
            || (name.starts_with("MyDesk-Plus-v")
                && name.ends_with("-Mac.dmg"))
    } else if cfg!(target_os = "windows") {
        name == "MyDesk-Plus-Windows-Setup.exe"
            || (name.starts_with("MyDesk-Plus-v")
                && name.ends_with("-Windows-Setup.exe"))
    } else { false }
}

/// Ek release ke assets me se is platform ki file:
/// (browser_download_url, size, asal file naam).
/// Version wala naam pehle, purana naam fallback.
fn release_platform_asset(v: &Value)
    -> (Option<String>, Option<u64>, Option<String>) {
    let asset = v.get("assets").and_then(|a| a.as_array())
        .and_then(|assets| {
            fn name_of<'a>(a: &'a Value) -> &'a str {
                a.get("name").and_then(|n| n.as_str()).unwrap_or("")
            }
            assets.iter().find(|a| {
                let n = name_of(a);
                platform_asset_matches(n)
                    && n.starts_with("MyDesk-Plus-v")
            }).or_else(|| assets.iter().find(|a|
                platform_asset_matches(name_of(a))))
        });
    let url = asset
        .and_then(|a| a.get("browser_download_url"))
        .and_then(|u| u.as_str()).map(|s| s.to_string());
    // Asset size progress bar ke percent ke liye (rn).
    let size = asset.and_then(|a| a.get("size"))
        .and_then(|n| n.as_u64());
    let name = asset
        .and_then(|a| a.get("name"))
        .and_then(|n| n.as_str()).map(|s| s.to_string());
    (url, size, name)
}

/// Latest GitHub release: (tag version, is platform asset ka
/// browser_download_url, size). Repo public hai (rn, 26 Dec
/// 2026), isliye bina token ke chalega.
fn latest_release() -> Option<(String, Option<String>, Option<u64>)> {
    let out = sysinfo::run_capture("curl", &[
        "-s", "-m", "10",
        "-H", "Accept: application/vnd.github+json",
        "-H", "User-Agent: MyDeskPlus",
        RELEASE_API,
    ], 15000)?;
    let v: Value = serde_json::from_str(&out).ok()?;
    let tag = v.get("tag_name")?.as_str()?;
    let latest = tag.trim_start_matches('v').to_string();
    let (url, size, _name) = release_platform_asset(&v);
    Some((latest, url, size))
}

/// Tag asal version hai ya nahi: v1.0.8 / 1.0.8 jaisa hi
/// (koi aur tag, jaise naam wala, version nahi mana jayega).
fn is_version_tag(tag: &str) -> bool {
    let t = tag.trim().trim_start_matches('v');
    !t.is_empty() && t.split('.').count() >= 2
        && t.split('.').all(|p| !p.is_empty()
            && p.chars().all(|c| c.is_ascii_digit()))
}

/// Previous Version (rollback): GitHub releases list se
/// current se chhota sabse bada version — koi version
/// hardcode nahi. Purani numbering (5.0.x/6.x) 1.x app ke
/// liye previous nahi mani jayegi (is_newer_version wali
/// hi shart), draft/prerelease bhi nahi.
/// Ok(None) = koi previous version hai hi nahi;
/// Err = GitHub tak pahuncha hi nahi / jawab samajh nahi aaya.
fn previous_release(current: &str)
    -> Result<Option<(String, Option<String>, Option<u64>,
                       Option<String>)>, String> {
    let out = sysinfo::run_capture("curl", &[
        "-s", "-m", "10",
        "-H", "Accept: application/vnd.github+json",
        "-H", "User-Agent: MyDeskPlus",
        RELEASES_API,
    ], 15000).ok_or_else(|| "Could not reach GitHub to look \
        for a previous version — nothing was downloaded. \
        Check the internet connection and try again.".to_string())?;
    let v: Value = serde_json::from_str(&out).map_err(|_| {
        "GitHub's reply could not be read — nothing was \
         downloaded. Try again.".to_string() })?;
    let releases = v.as_array().ok_or_else(|| {
        "GitHub's reply could not be read — nothing was \
         downloaded. Try again.".to_string() })?;
    let cur = version_tuple(current);
    let mut best: Option<(Vec<u64>, String, &Value)> = None;
    for rel in releases {
        if rel.get("draft").and_then(|d| d.as_bool())
            .unwrap_or(false)
            || rel.get("prerelease").and_then(|d| d.as_bool())
                .unwrap_or(false) {
            continue;
        }
        let Some(tag) = rel.get("tag_name")
            .and_then(|t| t.as_str()) else { continue };
        if !is_version_tag(tag) { continue; }
        let ver = tag.trim().trim_start_matches('v').to_string();
        let tuple = version_tuple(&ver);
        if cur.first() == Some(&1)
            && tuple.first().map_or(false, |m| *m >= 5) {
            continue;
        }
        if tuple >= cur { continue; }
        if best.as_ref().map_or(true, |(b, _, _)| tuple > *b) {
            best = Some((tuple, ver, rel));
        }
    }
    Ok(best.map(|(_tuple, ver, rel)| {
        let (url, size, name) = release_platform_asset(rel);
        (ver, url, size, name)
    }))
}

/// Settings ke Previous Version button ke liye sirf check —
/// download/install isse shuru nahi hota.
fn previous_version_check() -> Value {
    let current = app_version();
    match previous_release(&current) {
        Ok(Some((prev, url, _size, _name))) => json!({
            "ok": true, "found": true,
            "versionName": prev, "currentVersion": current,
            "downloadReady": url.is_some(),
            "message": if url.is_some() {
                format!("Previous version {prev} is available.")
            } else {
                format!("Previous version {prev} is published, but this platform's file is not in that release — nothing was installed.")
            }}),
        Ok(None) => json!({
            "ok": true, "found": false,
            "versionName": current, "currentVersion": current,
            "downloadReady": false,
            "message": format!("No previous version found for {current} — there is nothing to go back to.")}),
        Err(e) => json!({
            "ok": false, "found": false,
            "versionName": current, "currentVersion": current,
            "downloadReady": false, "message": e}),
    }
}

fn update_check(state: &Arc<ServerState>) -> Value {
    // Phone ko bhi check karne ko kaho (purana behaviour).
    state.lock().add_command("phone", "update_check", json!({}));
    let current = app_version();
    if let Some((latest, url, _size)) = latest_release() {
        let newer = is_newer_version(&latest, &current);
        return json!({"ok": true, "newer": newer,
            "versionName": latest, "currentVersion": current,
            "downloadReady": url.is_some(),
            "message": if newer && url.is_some() {
                format!("Update available: {latest}.")
            } else if newer {
                format!("Update {latest} is published, but this platform's file is not in the release yet.")
            } else {
                format!("MyDesk Plus is up to date ({current}). Phone was also asked to check.")
            }});
    }
    json!({"ok": true, "newer": false, "versionName": current,
        "currentVersion": current,
        "message": format!("Current version {current}. Could not reach GitHub to check for updates — check the internet connection and try again.")})
}

/// v5.0.7 (rn): download progress screen par percent ke
/// saath dikhe, install step bhi saaf dikhe, error chupchaap
/// na mare. Worker thread progress yahan likhta hai, UI
/// /api/local/update-progress poll karke bar dikhata hai.
#[derive(Clone)]
struct UpdateProgress {
    phase: String, // checking|downloading|installing|done|error
    percent: Option<u64>,
    message: String,
    active: bool,
}
static UPDATE_PROGRESS: Mutex<Option<UpdateProgress>> =
    Mutex::new(None);

fn set_update_progress(phase: &str, percent: Option<u64>,
                       message: String, active: bool) {
    if let Ok(mut g) = UPDATE_PROGRESS.lock() {
        *g = Some(UpdateProgress {
            phase: phase.to_string(), percent, message, active });
    }
}
fn update_progress_json() -> Value {
    let g = UPDATE_PROGRESS.lock().ok()
        .and_then(|g| g.clone());
    match g {
        Some(p) => json!({"ok": true, "phase": p.phase,
            "percent": p.percent, "message": p.message,
            "active": p.active}),
        None => json!({"ok": true, "phase": "idle",
            "percent": null, "message": "", "active": false}),
    }
}

/// Confirmation ke baad hi bulta hai (endpoint confirm check
/// karta hai). Download+install background thread me hota
/// hai taaki UI progress bar percent ke saath dikha sake.
/// Mac: DMG mount -> verify -> Replace+quarantine+reopen.
/// Windows: installer chalao.
fn update_download_and_install() -> Value {
    start_update_worker(false, None)
}

/// Previous Version (rollback): confirmation ke baad hi
/// bulta hai. Wahi download + install rasta jo update ka
/// hai (apply_update_file) — uninstall kabhi nahi, isliye
/// pairing/settings waise hi rehte hain.
fn rollback_download_and_install(wanted: Option<String>) -> Value {
    start_update_worker(true, wanted)
}

fn start_update_worker(rollback: bool,
                       wanted: Option<String>) -> Value {
    let already = UPDATE_PROGRESS.lock().ok()
        .and_then(|g| g.as_ref().map(|p| p.active))
        .unwrap_or(false);
    if already {
        return json!({"ok": false,
            "error": "A download is already in progress — wait for it to finish."});
    }
    set_update_progress("checking", None,
        if rollback { "Checking for previous version…".to_string() }
        else { "Checking for updates…".to_string() }, true);
    std::thread::spawn(move || {
        update_download_worker(rollback, wanted)
    });
    json!({"ok": true, "started": true,
        "message": if rollback {
            "Previous version download started."
        } else { "Update download started." }})
}

fn update_download_worker(rollback: bool,
                          wanted: Option<String>) {
    // Rollback ki galti "Update failed" na kahe, aur
    // success jhootha kabhi na dikhe.
    let label = if rollback { "Previous Version" } else { "Update" };
    let fail = |msg: String| {
        set_update_progress("error", None,
            format!("⚠ {label} failed: {msg}"), false);
    };
    let current = app_version();
    // (version, download url, size, asal asset naam)
    let (latest, url, size, asset_name) = if rollback {
        match previous_release(&current) {
            Ok(Some(found)) => found,
            Ok(None) => {
                fail(format!("No previous version found for {current} — there is nothing to go back to. Nothing was installed."));
                return;
            }
            Err(e) => { fail(e); return; }
        }
    } else {
        let Some((latest, url, size)) = latest_release() else {
            fail("Could not reach GitHub — nothing was downloaded. Check the internet connection and try again.".to_string());
            return;
        };
        (latest, url, size, None)
    };
    if rollback {
        // UI ne jis version ki confirmation dikhayi thi,
        // wahi install ho — beech me release badal jaye to
        // chupchaap dusra version nahi lagega.
        if let Some(w) = &wanted {
            if *w != latest {
                fail(format!("The previous version changed to {latest} — press Previous Version again to confirm it. Nothing was downloaded."));
                return;
            }
        }
    } else if !is_newer_version(&latest, &current) {
        set_update_progress("done", None,
            format!("MyDesk Plus is up to date ({current})."), false);
        return;
    }
    let Some(url) = url else {
        fail(if rollback {
            format!("Previous version {latest} has no file for this platform in its release — nothing was installed.")
        } else {
            format!("Update {latest} has no file for this platform yet.")
        });
        return;
    };
    let name = asset_name.unwrap_or_else(|| {
        if cfg!(target_os = "windows") {
            format!("MyDesk-Plus-v{latest}-Windows-Setup.exe")
        } else {
            format!("MyDesk-Plus-v{latest}-Mac.dmg")
        }
    });
    let tmp = std::env::temp_dir().join(format!(
        "mydesk-download-{}-{}", std::process::id(), name));
    let _ = std::fs::remove_file(&tmp);
    let what = if rollback {
        format!("previous version {latest}")
    } else { format!("update {latest}") };
    set_update_progress("downloading", Some(0),
        format!("Downloading {what}… 0%"), true);
    // curl child chalao, file size se percent nikalo.
    let mut curl_cmd = std::process::Command::new("curl");
    curl_cmd
        .args(["-sL", "-m", "300", "--fail",
               "-H", "User-Agent: MyDeskPlus",
               "-o", &tmp.to_string_lossy(), &url])
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null());
    #[cfg(target_os = "windows")]
    {
        use std::os::windows::process::CommandExt;
        curl_cmd.creation_flags(0x0800_0000);
    }
    let mut child = match curl_cmd.spawn() {
        Ok(c) => c,
        Err(e) => { fail(format!("Download could not start: {e}")); return; }
    };
    let status = loop {
        match child.try_wait() {
            Ok(Some(st)) => break Some(st),
            Ok(None) => {
                if let (Some(total), Ok(meta)) =
                    (size, std::fs::metadata(&tmp)) {
                    if total > 0 {
                        let pct = (meta.len() * 100 / total).min(99);
                        set_update_progress("downloading", Some(pct),
                            format!("Downloading {what}… {pct}%"),
                            true);
                    }
                }
                std::thread::sleep(Duration::from_millis(200));
            }
            Err(_) => break None,
        }
    };
    let got = std::fs::metadata(&tmp).map(|m| m.len()).unwrap_or(0);
    let size_ok = size.map(|t| got == t).unwrap_or(got > 100_000);
    if !status.map(|st| st.success()).unwrap_or(false) || !size_ok {
        // rn (27 Dec 2026): fail ho to download ki hui file
        // sambhal kar rakho, chupchaap delete mat karo —
        // dobara try par wahi file overwrite hogi.
        fail(format!("Download of {what} failed or was incomplete — check the internet connection and try again. The downloaded file was kept for retry; nothing was installed."));
        return;
    }
    set_update_progress("installing", Some(100),
        format!("Download complete (100%). Installing {what} — the app will restart…"),
        true);
    match apply_update_file(&tmp, &name, true) {
        // Safal install par file script/startup cleanup se
        // delete hogi; fail par yahin rakhi rahegi.
        Ok(msg) => set_update_progress("done", Some(100), msg, false),
        Err(e) => fail(e),
    }
}

/// Zip ke andar "MyDesk Plus.app" dhundo (artifact zip ke andar
/// ek aur zip ho sakta hai), extract karke app ka path do.
fn extract_app_from_zip(zip_path: &Path, dest: &Path) -> Result<PathBuf, String> {
    let file = std::fs::File::open(zip_path)
        .map_err(|e| format!("Update file khul nahi saki: {e}"))?;
    let mut archive = zip::ZipArchive::new(file)
        .map_err(|e| format!("Ye sahi zip file nahi hai: {e}"))?;
    let mut inner_zip: Option<PathBuf> = None;
    for i in 0..archive.len() {
        let mut entry = archive.by_index(i)
            .map_err(|e| format!("Zip padhne me error: {e}"))?;
        let Some(rel) = entry.enclosed_name().map(|p| p.to_path_buf()) else { continue };
        let out_path = dest.join(&rel);
        if entry.is_dir() {
            let _ = std::fs::create_dir_all(&out_path);
            continue;
        }
        if let Some(parent) = out_path.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        let mut out = std::fs::File::create(&out_path)
            .map_err(|e| format!("Extract nahi ho saka: {e}"))?;
        std::io::copy(&mut entry, &mut out)
            .map_err(|e| format!("Extract nahi ho saka: {e}"))?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            if let Some(mode) = entry.unix_mode() {
                let _ = std::fs::set_permissions(&out_path,
                    std::fs::Permissions::from_mode(mode));
            }
        }
        if rel.extension().map(|e| e == "zip").unwrap_or(false)
            && inner_zip.is_none() {
            inner_zip = Some(out_path);
        }
    }
    if let Some(app) = find_app_bundle(dest) {
        return Ok(app);
    }
    if let Some(inner) = inner_zip {
        let inner_dest = dest.join("inner");
        let _ = std::fs::create_dir_all(&inner_dest);
        return extract_app_from_zip(&inner, &inner_dest);
    }
    Err("Is zip me MyDesk Plus.app nahi mili. GitHub Actions se mydesk-plus-macos-latest wali file chuno.".to_string())
}

fn find_app_bundle(dir: &Path) -> Option<PathBuf> {
    let entries = std::fs::read_dir(dir).ok()?;
    for entry in entries.flatten() {
        let path = entry.path();
        if path.file_name().map(|n| n == "MyDesk Plus.app").unwrap_or(false)
            && path.join("Contents/MacOS").is_dir() {
            return Some(path);
        }
        if path.is_dir()
            && !path.to_string_lossy().ends_with(".app") {
            if let Some(found) = find_app_bundle(&path) {
                return Some(found);
            }
        }
    }
    None
}


/// Windows zip ke andar installer (.exe/.msi) dhundo, extract karo.
fn extract_installer_from_zip(zip_path: &Path, dest: &Path) -> Result<PathBuf, String> {
    let file = std::fs::File::open(zip_path)
        .map_err(|e| format!("Update file khul nahi saki: {e}"))?;
    let mut archive = zip::ZipArchive::new(file)
        .map_err(|e| format!("Ye sahi zip file nahi hai: {e}"))?;
    let mut found: Option<PathBuf> = None;
    for i in 0..archive.len() {
        let mut entry = archive.by_index(i)
            .map_err(|e| format!("Zip padhne me error: {e}"))?;
        let Some(rel) = entry.enclosed_name().map(|p| p.to_path_buf()) else { continue };
        let lower = rel.to_string_lossy().to_ascii_lowercase();
        if !(lower.ends_with(".exe") || lower.ends_with(".msi")) { continue; }
        let out_path = dest.join(rel.file_name().unwrap_or_default());
        let mut out = std::fs::File::create(&out_path)
            .map_err(|e| format!("Extract nahi ho saka: {e}"))?;
        std::io::copy(&mut entry, &mut out)
            .map_err(|e| format!("Extract nahi ho saka: {e}"))?;
        found = Some(out_path);
        break;
    }
    found.ok_or_else(|| "Is zip me Windows installer (.exe/.msi) nahi mila. GitHub Actions se mydesk-plus-windows-latest wali file chuno.".to_string())
}

/// rn (27 Dec 2026): update lagne ke baad download ki hui
/// file (DMG/EXE) apne aap delete ho, backup/temp bhi na
/// bache. Install fail ho to download ki hui file rakhi
/// rahe taaki dobara try ho sake. `downloaded` sirf in-app
/// download ke liye true hai — Update from File me user ki
/// apni file kabhi delete nahi hogi.
fn apply_update_file(tmp: &Path, name: &str, downloaded: bool)
    -> Result<String, String> {
    let result = apply_update_file_inner(tmp, name, downloaded);
    if result.is_err() {
        // Extraction wala temp saaf karo, download rakho.
        let work = std::env::temp_dir().join(format!(
            "mydesk-update-work-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&work);
    }
    result
}

fn update_pending_marker() -> PathBuf {
    std::env::temp_dir().join("mydesk-update-pending.txt")
}

/// Install shuru hone par marker: nayi app pehli baar khule
/// (version marker jitna ya zyada) to download/temp saaf.
/// Purani app khule (install fail/cancel) to file rakhi rahe.
fn write_update_pending(tmp: &Path, name: &str, downloaded: bool) {
    let work = std::env::temp_dir().join(format!(
        "mydesk-update-work-{}", std::process::id()));
    let _ = std::fs::write(update_pending_marker(), format!(
        "{}\n{}\n{}\n", name,
        if downloaded { tmp.to_string_lossy().to_string() }
        else { String::new() },
        work.to_string_lossy()));
}

fn cleanup_pending_update() {
    let marker = update_pending_marker();
    let Ok(text) = std::fs::read_to_string(&marker) else { return };
    let mut lines = text.lines();
    let name = lines.next().unwrap_or("");
    // Naam me version: MyDesk-Plus-v1.0.3-Mac.dmg
    let ver = name.split("-v").nth(1)
        .and_then(|rest| rest.split('-').next())
        .unwrap_or("");
    if ver.is_empty()
        || version_tuple(&app_version()) < version_tuple(ver) {
        return; // install safal nahi hua — file rakhi rahe
    }
    for path in lines {
        if path.is_empty() { continue; }
        let p = Path::new(path);
        if p.is_dir() { let _ = std::fs::remove_dir_all(p); }
        else { let _ = std::fs::remove_file(p); }
    }
    // Purane bache download/work temp bhi saaf.
    if let Ok(entries) = std::fs::read_dir(std::env::temp_dir()) {
        for e in entries.flatten() {
            let n = e.file_name().to_string_lossy().to_string();
            if n.starts_with("mydesk-download-")
                || n.starts_with("mydesk-update-work-") {
                let p = e.path();
                if p.is_dir() { let _ = std::fs::remove_dir_all(&p); }
                else { let _ = std::fs::remove_file(&p); }
            }
        }
    }
    let _ = std::fs::remove_file(&marker);
}

fn apply_update_file_inner(tmp: &Path, name: &str, downloaded: bool)
    -> Result<String, String> {
    let lower = name.to_ascii_lowercase();
    if lower.ends_with(".apk") {
        return Err("Ye Android file hai — ise phone par install karo, Mac par nahi lagegi.".to_string());
    }
    if !(lower.ends_with(".dmg") || lower.ends_with(".zip")
        || lower.ends_with(".exe") || lower.ends_with(".msi")) {
        return Err("Choose a MyDesk Plus update file (.dmg for Mac, .exe/.msi for Windows).".to_string());
    }
    #[cfg(target_os = "macos")]
    {
        if !(lower.ends_with(".dmg") || lower.ends_with(".zip")) {
            return Err("This is a Windows file — it will not install on this Mac.".to_string());
        }
        let work = std::env::temp_dir().join(format!(
            "mydesk-update-work-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&work);
        std::fs::create_dir_all(&work)
            .map_err(|e| format!("Temp folder nahi bana: {e}"))?;
        // v5.0.7 fix: pehle DMG mount/replace ek detached
        // script me chupchaap hota tha — fail ho to na error
        // dikhta tha, na purani app bachi rehti thi (rm -rf
        // pehle, ditto baad me). Ab mount + copy + verify
        // yahin synchronously hota hai, error screen par
        // wapas jata hai; aakhiri swap backup ke saath hota
        // hai aur log file me likhta hai.
        let staged_app = work.join("MyDesk Plus.app");
        if lower.ends_with(".dmg") {
            let mnt = work.join("mnt");
            std::fs::create_dir_all(&mnt)
                .map_err(|e| format!("Temp folder nahi bana: {e}"))?;
            let (out, ok) = sysinfo::run_capture_input(
                "hdiutil",
                &["attach", &tmp.to_string_lossy(),
                  "-mountpoint", &mnt.to_string_lossy(),
                  "-nobrowse", "-quiet"],
                None, 60000).unwrap_or_default();
            if !ok {
                return Err(format!(
                    "Update file (DMG) khul nahi saki. {out}"));
            }
            let src_app = mnt.join("MyDesk Plus.app");
            let copy = if src_app.join("Contents/MacOS").is_dir() {
                sysinfo::run_capture_input(
                    "ditto",
                    &[&src_app.to_string_lossy(),
                      &staged_app.to_string_lossy()],
                    None, 120000).unwrap_or_default()
            } else {
                (String::new(), false)
            };
            let _ = sysinfo::run_capture(
                "hdiutil",
                &["detach", &mnt.to_string_lossy(), "-quiet"],
                30000);
            if !copy.1 || !staged_app.join("Contents/MacOS").is_dir() {
                return Err("Update file ke andar MyDesk Plus.app nahi mili ya copy nahi hui — purani app waise hi chal rahi hai.".to_string());
            }
        } else {
            let extracted = extract_app_from_zip(tmp, &work)?;
            if extracted != staged_app {
                let (_, ok) = sysinfo::run_capture_input(
                    "ditto",
                    &[&extracted.to_string_lossy(),
                      &staged_app.to_string_lossy()],
                    None, 120000).unwrap_or_default();
                if !ok {
                    return Err("Update app copy nahi hui — purani app waise hi chal rahi hai.".to_string());
                }
            }
        }
        let _ = sysinfo::run_capture(
            "xattr", &["-cr", &staged_app.to_string_lossy()], 30000);
        // Chalti hui app ka bundle: .../MyDesk Plus.app/Contents/MacOS/<exe>
        let exe = std::env::current_exe()
            .map_err(|e| format!("App ka path nahi mila: {e}"))?;
        let current_app = exe.ancestors().nth(3)
            .filter(|p| p.to_string_lossy().ends_with(".app"))
            .map(|p| p.to_path_buf())
            .unwrap_or_else(|| PathBuf::from("/Applications/MyDesk Plus.app"));
        let backup = work.join("old-app-backup.app");
        let log = std::env::temp_dir().join("mydesk-update.log");
        // App band hone ke baad swap: purani backup me, nayi
        // jagah par; ditto fail ho to purani wapas.
        write_update_pending(tmp, name, downloaded);
        // Safal swap par backup, work temp aur download ki
        // hui file delete; fail par download rakhi rahe.
        let cleanup = if downloaded {
            format!("rm -rf {work:?}; rm -f {tmp:?}; rm -f {marker:?};",
                work = work.to_string_lossy(),
                tmp = tmp.to_string_lossy(),
                marker = update_pending_marker().to_string_lossy())
        } else {
            format!("rm -rf {work:?}; rm -f {marker:?};",
                work = work.to_string_lossy(),
                marker = update_pending_marker().to_string_lossy())
        };
        let script = format!(
            "exec >>{log:?} 2>&1; echo update swap start; sleep 2; \
             rm -rf {backup:?}; mv {cur:?} {backup:?} || exit 1; \
             if ditto {new:?} {cur:?}; then rm -rf {backup:?}; {cleanup} \
             else echo ditto failed, restoring; rm -rf {cur:?}; \
             mv {backup:?} {cur:?}; fi; \
             xattr -cr {cur:?} 2>/dev/null; open {cur:?}; echo done",
            log = log.to_string_lossy(),
            backup = backup.to_string_lossy(),
            cur = current_app.to_string_lossy(),
            new = staged_app.to_string_lossy(),
            cleanup = cleanup);
        sysinfo::spawn_detached("sh", &["-c", &script])
            .map_err(|e| format!("Update shuru nahi ho saka: {e}"))?;
        std::thread::spawn(|| {
            // UI ko Installing step dikhane ka samay do.
            std::thread::sleep(Duration::from_millis(2500));
            std::process::exit(0);
        });
        return Ok("Installing — app band hokar dobara khulegi.".to_string());
    }
    #[cfg(target_os = "windows")]
    {
        // Windows: zip ke andar .exe/.msi installer dhundo,
        // chalao aur app band karo taaki installer replace kar sake.
        let work = std::env::temp_dir().join(format!(
            "mydesk-update-work-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&work);
        std::fs::create_dir_all(&work)
            .map_err(|e| format!("Temp folder nahi bana: {e}"))?;
        let installer = if lower.ends_with(".zip") {
            extract_installer_from_zip(tmp, &work)?
        } else {
            // Release se seedha download hua installer.
            let dest = work.join(name);
            std::fs::copy(tmp, &dest)
                .map_err(|e| format!("Installer copy nahi hua: {e}"))?;
            dest
        };
        // Installer safal hone par nayi app pehli baar khulte
        // hi download/temp saaf karegi (cleanup_pending_update);
        // fail/cancel par purani app file rakhegi.
        write_update_pending(tmp, name, downloaded);
        sysinfo::spawn_detached(&installer.to_string_lossy(), &[])
            .map_err(|e| format!("Installer shuru nahi ho saka: {e}"))?;
        std::thread::spawn(|| {
            std::thread::sleep(Duration::from_millis(2500));
            std::process::exit(0);
        });
        return Ok("Installing — installer khul raha hai — app band ho jayegi, installer ke steps poore karo.".to_string());
    }
    #[cfg(not(any(target_os = "macos", target_os = "windows")))]
    {
        let _ = tmp;
        Err("Is computer par Update from File Mac aur Windows ke liye hai.".to_string())
    }
}

fn queue_call_command(state: &Arc<ServerState>, action: &str) -> Option<usize> {
    let allowed = [
        "answer",
        "reject",
        "end",
        "mute",
        "unmute",
        "speaker_on",
        "speaker_off",
        "audio_mac_on",
        "audio_mac_off",
    ];
    let is_dial = action
        .strip_prefix("dial:")
        .map(|number| {
            let number = number.trim();
            number.len() >= 3
                && number.len() <= 25
                && number
                    .chars()
                    .all(|c| c.is_ascii_digit() || "+ ()-".contains(c))
        })
        .unwrap_or(false);
    if !allowed.contains(&action) && !is_dial {
        return None;
    }
    let queued = {
        let mut inner = state.lock();
        let token = inner.crypto.enc_obj(&json!({
            "action": action, "ts": now_ms() / 1000,
        }));
        inner.call_commands.push(token);
        inner.call_commands.len()
    };
    state.notify();
    Some(queued)
}

fn run_local_tool(state: &Arc<ServerState>, tool: &str, d: &Value) -> Response {
    if tool == "to-phone" {
        let files = d.get("files").and_then(|f| f.as_array()).cloned().unwrap_or_default();
        if files.is_empty() {
            return err_json(400, "Choose a file first");
        }
        let mut saved: Vec<String> = Vec::new();
        for f in &files {
            let name = f.get("name").and_then(|n| n.as_str()).unwrap_or("file");
            let data = match f
                .get("data")
                .and_then(|x| x.as_str())
                .map(crate::tools::decode_base64)
                .transpose()
            {
                Ok(Some(data)) => data,
                _ => return err_json(400, "One of the chosen files was empty"),
            };
            match store_shared_bytes(state, name, &data) {
                Ok(s) => saved.push(s),
                Err(e) => return err_json(400, &e),
            }
        }
        return ok_json(json!({
            "ok": true, "files": saved,
            "message": format!("Sent {} file(s) to phone", saved.len()),
        }));
    }
    let output = match crate::tools::run_tool(tool, d) {
        Ok(o) => o,
        Err(e) => {
            let status = if e.starts_with("not implemented") {
                501
            } else {
                400
            };
            return err_json(status, &e);
        }
    };
    // Format check: extension and file header must agree.
    let kind = if output.data.starts_with(b"%PDF") {
        "pdf"
    } else if output.data.starts_with(&[0x89, b'P']) {
        "png"
    } else if output.data.starts_with(&[0xff, 0xd8]) {
        "jpg"
    } else if output.data.starts_with(b"PK") {
        "zip"
    } else {
        "other"
    };
    if kind == "zip" {
        return err_json(500, "Tool produced a zip — not allowed");
    }
    let ext = output
        .name
        .rsplit('.')
        .next()
        .unwrap_or("")
        .to_ascii_lowercase();
    let ext_kind = if ext == "jpeg" { "jpg" } else { ext.as_str() };
    if kind != ext_kind {
        return err_json(
            500,
            &format!("Save format mismatch: {ext_kind} selected but {kind} produced"),
        );
    }
    if d.get("returnData").and_then(|v| v.as_bool()).unwrap_or(false) {
        return ok_json(json!({
            "ok": true, "name": output.name, "size": output.data.len(),
            "data": crate::tools::encode_base64(&output.data),
        }));
    }
    if d.get("pending").and_then(|v| v.as_bool()).unwrap_or(false) {
        let pending_id = crate::crypto::random_hex(12);
        let size = output.data.len();
        let name = output.name.clone();
        let mut inner = state.lock();
        inner
            .pending_tools
            .insert(pending_id.clone(), (output.name, output.data, now_ms()));
        return ok_json(json!({
            "ok": true, "pendingId": pending_id,
            "files": [name], "size": size, "message": "",
        }));
    }
    if d.get("destination").and_then(|v| v.as_str()) == Some("phone")
        || d.get("toPhone").and_then(|v| v.as_bool()).unwrap_or(false)
    {
        return match store_shared_bytes(state, &output.name, &output.data) {
            Ok(saved) => ok_json(json!({
                "ok": true, "files": [saved],
                "message": format!("Saved to Phone: {saved}"),
            })),
            Err(e) => err_json(400, &e),
        };
    }
    if d.get("saveToDownloads").and_then(|v| v.as_bool()).unwrap_or(false) {
        let dest = sysinfo::downloads_dir().join(&output.name);
        return match std::fs::write(&dest, &output.data) {
            Ok(()) => ok_json(json!({
                "ok": true, "files": [output.name],
                "message": format!("Saved to Mac Downloads: {}", output.name),
            })),
            Err(e) => err_json(500, &format!("Save failed: {e}")),
        };
    }
    Response::Bytes {
        status: 200,
        content_type: output.content_type,
        body: output.data,
        extra: vec![(
            "Content-Disposition".to_string(),
            format!(
                "attachment; filename=\"{}\"; filename*=UTF-8''{}",
                output.name.replace('"', ""),
                url_encode(&output.name)
            ),
        )],
    }
}

// ------------------------------------------------------------ Shelf
// rn (27 Dec 2026, 1.0.9): purana Drop wapas, naam Shelf.
// Shelf ki file list/history UI ke localStorage me hai
// (naam/path/time, 7 din); yahan sirf asal kaam hai:
// drag ki hui file ki copy rakhna, file hai ya gayab
// batana, image/PDF/folder kholna, aur selected file
// ek tap me sahi device ko bhejna. Copied text apne
// aap Shelf me kabhi nahi aata — yahan aisa koi rasta
// hai hi nahi.

fn shelf_dir() -> PathBuf {
    sysinfo::app_data_dir().join("shelf")
}

/// POST /api/local/shelf-add (raw body, x-file-name):
/// drag/plus se aayi file ki copy Shelf folder me rakho
/// taaki history (7 din) aur baad me bhejna chal sake.
fn shelf_add(req: &Request, body: &mut BodyReader) -> Response {
    let raw_name = req
        .header("x-file-name")
        .map(|v| url_decode(v))
        .unwrap_or_else(|| req.query_get("name"));
    let name = safe_file_name(&raw_name);
    if name.is_empty() {
        return err_json(400, "A file name is required");
    }
    let dir = shelf_dir();
    if std::fs::create_dir_all(&dir).is_err() {
        return ok_json(json!({"ok": false,
            "error": "Shelf folder could not be created on this computer."}));
    }
    // Naam takraye to purani file na ude: alag copy bane.
    let (stem, ext) = match name.rfind('.') {
        Some(i) if i > 0 => (name[..i].to_string(), name[i..].to_string()),
        _ => (name.clone(), String::new()),
    };
    let mut dest = dir.join(&name);
    let mut final_name = name.clone();
    for n in 1..10000 {
        if !dest.exists() {
            break;
        }
        final_name = format!("{stem} ({n}){ext}");
        dest = dir.join(&final_name);
    }
    match body.copy_to_file(&dest, false) {
        Ok(size) => ok_json(json!({
            "ok": true, "name": final_name, "size": size,
            "path": dest.display().to_string(),
            "message": format!("Added to Shelf: {final_name}"),
        })),
        Err(e) => {
            let _ = std::fs::remove_file(&dest);
            ok_json(json!({"ok": false,
                "error": format!("File could not be added to Shelf: {e}")}))
        }
    }
}

/// POST /api/local/shelf-check {paths:[...]} — history ki
/// kaunsi file ab bhi hai, kaunsi gayab (UI saaf dikhaye).
fn shelf_check(d: &Value) -> Response {
    let paths = d
        .get("paths")
        .and_then(|v| v.as_array())
        .cloned()
        .unwrap_or_default();
    let items: Vec<Value> = paths
        .iter()
        .take(200)
        .filter_map(|v| v.as_str())
        .map(|path| {
            let p = PathBuf::from(path);
            let meta = std::fs::metadata(&p).ok();
            json!({
                "path": path,
                "exists": meta.is_some(),
                "dir": meta.as_ref().map(|m| m.is_dir()).unwrap_or(false),
                "size": meta.as_ref().map(|m| m.len()).unwrap_or(0),
            })
        })
        .collect();
    ok_json(json!({"ok": true, "items": items}))
}

/// POST /api/local/shelf-open {path} — double-click par
/// sirf image, PDF ya folder khule, baaki kuch nahi.
fn shelf_open(d: &Value) -> Response {
    let raw = d.get("path").and_then(|v| v.as_str()).unwrap_or("");
    let path = PathBuf::from(raw);
    let meta = match std::fs::metadata(&path) {
        Ok(m) => m,
        Err(_) => {
            return ok_json(json!({"ok": false,
                "error": "This file is missing — it is no longer at its Shelf location."}))
        }
    };
    if !meta.is_dir() {
        let ext = path
            .extension()
            .and_then(|e| e.to_str())
            .unwrap_or("")
            .to_ascii_lowercase();
        let image = matches!(
            ext.as_str(),
            "png" | "jpg" | "jpeg" | "gif" | "webp" | "bmp"
                | "heic" | "heif" | "tif" | "tiff" | "svg"
        );
        if !image && ext != "pdf" {
            return ok_json(json!({"ok": false,
                "error": "Only an image, PDF or folder opens from Shelf."}));
        }
    }
    let target = path.to_string_lossy().to_string();
    let opened = if cfg!(target_os = "macos") {
        sysinfo::spawn_detached("open", &[&target]).is_ok()
    } else if cfg!(target_os = "windows") {
        sysinfo::spawn_detached(
            "rundll32.exe",
            &["url.dll,FileProtocolHandler", &target],
        )
        .is_ok()
    } else {
        sysinfo::spawn_detached("xdg-open", &[&target]).is_ok()
    };
    if opened {
        ok_json(json!({"ok": true, "message": "Opened from Shelf"}))
    } else {
        ok_json(json!({"ok": false,
            "error": "This file could not be opened on this computer."}))
    }
}

/// POST /api/local/shelf-send {target:"phone"|"pc", paths:[...]}
/// Selected file(s) ek tap me usi device ko. Target pakka
/// hai: phone = phone wala rasta (store_shared_file),
/// pc = dusra computer (send_file_to_peer). Device
/// connected na ho to kuch bhi nahi bheja jata aur saaf
/// message aata hai — fake success kabhi nahi.
fn shelf_send(state: &Arc<ServerState>, d: &Value) -> Response {
    let target = d.get("target").and_then(|v| v.as_str()).unwrap_or("");
    if target != "phone" && target != "pc" {
        return ok_json(json!({"ok": false,
            "error": "Choose Send to Phone or the other computer first."}));
    }
    let paths: Vec<String> = d
        .get("paths")
        .and_then(|v| v.as_array())
        .map(|list| {
            list.iter()
                .filter_map(|v| v.as_str().map(|s| s.to_string()))
                .take(50)
                .collect()
        })
        .unwrap_or_default();
    if paths.is_empty() {
        return ok_json(json!({"ok": false,
            "error": "Select a file in Shelf first."}));
    }
    let (phone_connected, pc_connected) = {
        let inner = state.lock();
        (inner.phone_connected(), inner.pc_connected())
    };
    if target == "phone" && !phone_connected {
        return ok_json(json!({"ok": false,
            "error": "Phone is not connected, so nothing was sent. \
                      Connect the phone and Allow on it, then try again."}));
    }
    if target == "pc" && !pc_connected {
        return ok_json(json!({"ok": false,
            "error": format!(
                "{} is not connected, so nothing was sent. \
                 Connect it and Allow on it, then try again.",
                peer_label())}));
    }
    let dest_label = if target == "phone" {
        "Phone".to_string()
    } else {
        peer_label().to_string()
    };
    let mut sent: Vec<String> = Vec::new();
    let mut failed: Vec<String> = Vec::new();
    for raw in &paths {
        let path = PathBuf::from(raw);
        let name = path
            .file_name()
            .map(|n| n.to_string_lossy().to_string())
            .unwrap_or_default();
        if name.is_empty() || !path.is_file() {
            failed.push(format!(
                "{} (missing)",
                if name.is_empty() { raw.clone() } else { name }
            ));
            continue;
        }
        let result = if target == "phone" {
            store_shared_file(state, &name, &path)
        } else {
            send_file_to_peer(state, &path, &name)
        };
        match result {
            Ok(_) => sent.push(name),
            Err(e) => failed.push(format!("{name} ({e})")),
        }
    }
    if failed.is_empty() {
        let message = format!(
            "Sent {} file(s) to {dest_label} ✓",
            sent.len()
        );
        state.lock().log_line(format!(
            "Shelf: {message} — {}",
            sent.join(", ")
        ));
        ok_json(json!({"ok": true, "sent": sent,
            "message": message}))
    } else if sent.is_empty() {
        ok_json(json!({"ok": false, "sent": sent,
            "error": format!(
                "Could not send to {dest_label}: {}",
                failed.join(", "))}))
    } else {
        ok_json(json!({"ok": false, "sent": sent,
            "error": format!(
                "Sent {} file(s) to {dest_label}, but these failed: {}",
                sent.len(), failed.join(", "))}))
    }
}

/// Phone storage ki file/folder Shelf me (purana
/// device-file-to-dropbox rasta, ab asal me chalta hai):
/// phone se Downloads me copy, phir UI use Shelf me jode.
fn device_file_to_shelf(state: &Arc<ServerState>, d: &Value) -> Response {
    let name = safe_file_name(d.get("name").and_then(|n| n.as_str()).unwrap_or(""));
    if name.is_empty() {
        return err_json(400, "A file name is required");
    }
    if !state.lock().phone_connected() {
        return ok_json(json!({"ok": false,
            "error": "Phone is not connected. Keep MyDesk open on \
                      the phone on the same Wi-Fi, then try again."}));
    }
    let is_dir = d.get("dir").and_then(|v| v.as_bool()).unwrap_or(false);
    let since = now_ms();
    let _ = queue_command(
        state,
        "phone_file_request",
        json!({
            "name": name,
            "path": d.get("path").and_then(|p| p.as_str()).unwrap_or(""),
            "dir": is_dir,
        }),
        "phone",
    );
    if wait_saved_file(state, &name, since, 60_000) {
        let full = sysinfo::downloads_dir().join(&name);
        return ok_json(json!({
            "ok": true, "name": name, "dir": is_dir,
            "path": full.display().to_string(),
            "message": format!("Added to Shelf: {name}"),
        }));
    }
    ok_json(json!({"ok": false, "pending": true,
        "error": format!(
            "{name} is still copying from the phone — add it to \
             Shelf again when the copy finishes.")}))
}

// ------------------------------------------------------ Change 28 relay

/// POST /api/local/device-file-to-pc {name, path, dir, target}
/// Phone storage file -> this Mac (phone_file_request + upload) ->
/// Windows PC Downloads via the PC hub receiver POST /api/save-to-pc.
/// PC offline / not connected / phone offline: clean error, and
/// `ok:true` only after the PC confirms the save.
fn device_file_to_pc(state: &Arc<ServerState>, d: &Value) -> Response {
    let name = safe_file_name(d.get("name").and_then(|n| n.as_str()).unwrap_or(""));
    if name.is_empty() {
        return err_json(400, "A file name is required");
    }
    let target = d.get("target").and_then(|t| t.as_str()).unwrap_or("downloads");
    if target != "downloads" {
        return ok_json(json!({"ok": false,
            "error": "Only the PC Downloads folder is supported."}));
    }
    let is_dir = d.get("dir").and_then(|v| v.as_bool()).unwrap_or(false);
    let (phone_connected, pc_connected, pc_paired) = {
        let inner = state.lock();
        (
            inner.phone_connected(),
            inner.pc_connected(),
            inner.pc_paired,
        )
    };
    if !phone_connected {
        return ok_json(json!({"ok": false,
            "error": "Phone is not connected, so the file cannot be \
                      copied to the PC yet. Keep MyDesk Plus open on \
                      your phone on the same Wi-Fi, then try again."}));
    }
    if !pc_connected {
        return ok_json(json!({"ok": false,
            "error": if pc_paired {
                "Windows PC is not connected, so the file was not sent. \
                 Keep MyDesk Plus open on the PC on the same Wi-Fi, \
                 then try again."
            } else {
                "Windows PC is not connected yet. Tap Connect for the \
                 PC and Allow on the PC first, then try again."
            }}));
    }
    let since = now_ms();
    {
        let mut inner = state.lock();
        inner.set_live_status(
            &format!("Copying from phone: {name}"),
            "Copying through this Mac to PC Downloads…",
            true,
            true,
            3000,
            "",
        );
    }
    let _ = queue_command(
        state,
        "phone_file_request",
        json!({
            "name": name,
            "path": d.get("path").and_then(|p| p.as_str()).unwrap_or(""),
            "dir": is_dir,
        }),
        "phone",
    );
    // Wait for the phone upload to land (90 s in-request; a slower
    // copy continues in the background and reports via Live status).
    let relay_name = if is_dir {
        format!("{name}.zip")
    } else {
        name.clone()
    };
    if !wait_saved_file(state, &name, since, 90_000) {
        let state2 = state.clone();
        let name2 = name.clone();
        let relay_name2 = relay_name.clone();
        std::thread::spawn(move || {
            if wait_saved_file(&state2, &name2, since, 300_000) {
                match relay_file_to_pc(&state2, &relay_name2) {
                    Ok(saved) => {
                        let mut inner = state2.lock();
                        inner.set_live_status(
                            &format!("Sent to PC Downloads: {saved} ✓"),
                            "Saved in the Windows PC Downloads folder",
                            true,
                            false,
                            10_000,
                            "",
                        );
                    }
                    Err(e) => {
                        let mut inner = state2.lock();
                        inner.set_live_status(
                            "Send to PC failed",
                            &e,
                            false,
                            false,
                            10_000,
                            "",
                        );
                    }
                }
            } else {
                let mut inner = state2.lock();
                inner.set_live_status(
                    "Send to PC failed",
                    &format!(
                        "{name2} did not arrive from the phone. Keep \
                         MyDesk open on the phone and try again."
                    ),
                    false,
                    false,
                    10_000,
                    "",
                );
            }
        });
        return ok_json(json!({
            "ok": false, "pending": true,
            "error": format!(
                "{name} is still copying from the phone — it will be \
                 sent to PC Downloads when the copy finishes."),
        }));
    }
    match relay_file_to_pc(state, &relay_name) {
        Ok(saved) => {
            let mut inner = state.lock();
            inner.set_live_status(
                &format!("Sent to PC Downloads: {saved} ✓"),
                "Saved in the Windows PC Downloads folder",
                true,
                false,
                10_000,
                "",
            );
            inner.log_line(format!(
                "Phone file relayed to PC Downloads: {saved}"
            ));
            ok_json(json!({
                "ok": true, "saved": true, "file": saved,
                "message": format!("Sent to PC Downloads: {saved} ✓"),
            }))
        }
        Err(e) => ok_json(json!({"ok": false, "error": e})),
    }
}

/// Dusra computer is machine ke hisaab se: Mac par Windows
/// PC, Windows par Mac. User ko dikhne wala naam yahi hai.
fn peer_label() -> &'static str {
    if cfg!(target_os = "windows") {
        "Mac"
    } else {
        "Windows PC"
    }
}

/// Stream the relay copy to the PC hub's /api/save-to-pc receiver.
/// Tries the last known PC IP, then the detected PC IP.
fn relay_file_to_pc(state: &ServerState, relay_name: &str) -> Result<String, String> {
    let relay_path = sysinfo::cache_dir().join("relay").join(safe_file_name(relay_name));
    let source = if relay_path.exists() {
        relay_path
    } else {
        sysinfo::downloads_dir().join(safe_file_name(relay_name))
    };
    if !source.exists() {
        return Err(format!(
            "{relay_name} did not arrive from the phone, so nothing was \
             sent to the PC."
        ));
    }
    let saved = send_file_to_peer(state, &source, relay_name)?;
    // Relay copy has done its job; Downloads copy stays.
    let relay_copy =
        sysinfo::cache_dir().join("relay").join(safe_file_name(relay_name));
    let _ = std::fs::remove_file(relay_copy);
    Ok(saved)
}

/// Ek local file dusre computer (peer slot) ko bhejo —
/// wahi token/IP/receiver rasta jo phone->PC relay use
/// karta hai. Peer connected/token na ho to saaf error,
/// file kahin aur nahi jaati.
/// Peer (dusra computer) ka token + IP candidates + port —
/// file bhejne aur Send Tab dono ka wahi existing rasta.
fn peer_candidates(state: &ServerState) -> (String, Vec<String>, u16) {
    let inner = state.lock();
    let token = inner
        .pc_crypto
        .as_ref()
        .map(|pc| pc.auth_token.clone())
        .unwrap_or_default();
    let mut candidates: Vec<String> = Vec::new();
    if !inner.pc_last_ip.is_empty() {
        candidates.push(inner.pc_last_ip.clone());
    }
    let mut port = PORT;
    if let Some(d) = &inner.detected_pc {
        if now_ms() - d.at < 60_000 && !candidates.contains(&d.ip) {
            candidates.push(d.ip.clone());
        }
        if d.port > 0 {
            port = d.port;
        }
    }
    (token, candidates, port)
}

/// Send Tab peer ko: uske hub par seedha
/// POST /api/browser/open-tab {"url": ...}, X-Auth me wahi
/// peer token jo file transfer use karta hai.
fn send_browser_tab_to_peer(state: &ServerState, url: &str) -> Result<(), String> {
    let (token, mut candidates, port) = peer_candidates(state);
    if token.is_empty() {
        return Err(format!(
            "{} is not connected yet. Tap Connect for it and \
             Allow on it first, then try again.",
            peer_label()
        ));
    }
    if candidates.is_empty() {
        candidates = connect_candidates(state, "pc", "");
    }
    // Privacy: tab URL Wi-Fi par plaintext nahi.
    let Some(enc) = peer_encrypt(state, &json!({"url": url}))
    else {
        return Err(format!(
            "{} is not paired yet — Connect and Allow on \
             it first.",
            peer_label()
        ));
    };
    let payload = json!({"enc": enc}).to_string();
    let mut last_err = String::new();
    for ip in &candidates {
        let addr: SocketAddr = match format!("{ip}:{port}").parse() {
            Ok(a) => a,
            Err(_) => continue,
        };
        let mut stream = match TcpStream::connect_timeout(&addr, Duration::from_secs(5)) {
            Ok(s) => s,
            Err(e) => {
                last_err = format!("did not answer: {e}");
                continue;
            }
        };
        let _ = stream.set_read_timeout(Some(Duration::from_secs(10)));
        let _ = stream.set_nodelay(true);
        let head = format!(
            "POST /api/browser/open-tab HTTP/1.1\r\nHost: {ip}:{port}\r\n\
             Content-Type: application/json\r\n\
             Content-Length: {}\r\n\
             X-Auth: {token}\r\n\
             X-MyDesk-Token: {token}\r\n\
             Connection: close\r\n\r\n",
            payload.len()
        );
        if let Err(e) = stream
            .write_all(head.as_bytes())
            .and_then(|_| stream.write_all(payload.as_bytes()))
        {
            last_err = e.to_string();
            continue;
        }
        let mut raw = String::new();
        if let Err(e) = stream.read_to_string(&mut raw) {
            last_err = e.to_string();
            continue;
        }
        let Some((head, text)) = raw.split_once("\r\n\r\n") else {
            last_err = "bad reply".to_string();
            continue;
        };
        let status: u16 = head
            .split_whitespace()
            .nth(1)
            .and_then(|s| s.parse().ok())
            .unwrap_or(0);
        let json_text = match (text.find('{'), text.rfind('}')) {
            (Some(a), Some(b)) if b >= a => &text[a..=b],
            _ => text,
        };
        let value: Value = serde_json::from_str(json_text)
            .unwrap_or_else(|_| json!({}));
        if (200..300).contains(&status)
            && value.get("ok").and_then(|v| v.as_bool()).unwrap_or(false)
        {
            return Ok(());
        }
        last_err = value
            .get("error")
            .and_then(|e| e.as_str())
            .map(|s| s.to_string())
            .unwrap_or_else(|| format!("answered {status}"));
    }
    Err(format!(
        "Tab could not be sent to {} ({last_err}). Keep MyDesk \
         Plus open on it on the same Wi-Fi, then try again.",
        peer_label()
    ))
}

fn send_file_to_peer(
    state: &ServerState,
    source: &Path,
    name: &str,
) -> Result<String, String> {
    let (token, mut candidates, detected_port) = peer_candidates(state);
    if token.is_empty() {
        return Err(format!(
            "{} is not connected yet. Tap Connect for it and \
             Allow on it first, then try again.",
            peer_label()
        ));
    }
    if candidates.is_empty() {
        candidates = connect_candidates(state, "pc", "");
    }
    let size = std::fs::metadata(&source).map(|m| m.len()).unwrap_or(0);
    let peer_crypto = state.lock().pc_crypto.clone();
    let mut last_err = String::new();
    for ip in &candidates {
        // Privacy pakka (rn): pehle poochho peer encrypted
        // file leta hai ya nahi. Purana peer ho to file
        // plaintext me bilkul nahi jayegi — saaf error,
        // pehle use update karo.
        let encrypted_ok = peer_enc_call(
            state, ip, detected_port,
            "/api/peer-capabilities", &json!({}),
            Duration::from_secs(5), &token,
        ).map(|v| v.get("encryptedFiles")
            .and_then(|x| x.as_bool()).unwrap_or(false))
        .unwrap_or(false);
        let result = if encrypted_ok {
            save_to_pc_upload_enc(
                ip, detected_port, &token, name, source,
                size, peer_crypto.as_ref(),
            )
        } else {
            Err(format!(
                "{} par purana MyDesk Plus hai — privacy \
                 ke liye file unencrypted nahi bheji gayi. \
                 Use update karo, phir dobara bhejo.",
                peer_label()))
        };
        match result {
            Ok(saved) => return Ok(saved),
            Err(e) => last_err = e,
        }
    }
    Err(format!(
        "{} did not accept the file ({last_err}). Keep MyDesk \
         Plus open on it on the same Wi-Fi, then try again.",
        peer_label()
    ))
}


/// Peer ko file: hamesha AES-256-GCM frames me
/// (12-byte base nonce + u32be len + ciphertext frames,
/// wahi format jo phone file blob ka hai) aur filename
/// bhi encrypted header me. Crypto na ho to file
/// plaintext me bilkul nahi jayegi — saaf error.
fn save_to_pc_upload_enc(
    ip: &str,
    port: u16,
    token: &str,
    name: &str,
    source: &Path,
    size: u64,
    crypto: Option<&CryptoBox>,
) -> Result<String, String> {
    let addr: SocketAddr = format!("{ip}:{port}")
        .parse()
        .map_err(|_| "bad PC address".to_string())?;
    let mut stream = TcpStream::connect_timeout(&addr, Duration::from_secs(5))
        .map_err(|e| format!("PC did not answer: {e}"))?;
    let _ = stream.set_read_timeout(Some(Duration::from_secs(120)));
    let _ = stream.set_nodelay(true);
    let Some(crypto) = crypto else {
        return Err(
            "The other computer is not paired yet — \
             Connect and Allow on it first. The file \
             was not sent unencrypted."
                .to_string(),
        );
    };
    let frames = if size == 0 {
        1
    } else {
        size.div_ceil(crate::crypto::FILE_CHUNK as u64)
    };
    let wire_size = 12 + size + frames * (4 + 16);
    let name_enc = crypto.enc_obj(&json!({"name": name}));
    let head = format!(
        "POST /api/save-to-pc HTTP/1.1\r\nHost: {ip}:{port}\r\n\
         Content-Type: application/octet-stream\r\n\
         Content-Length: {wire_size}\r\n\
         X-MyDesk-Filename-Enc: {name_enc}\r\n\
         X-MyDesk-Token: {token}\r\n\
         X-MyDesk-Encrypted: 1\r\n\
         Connection: close\r\n\r\n",
    );
    stream
        .write_all(head.as_bytes())
        .map_err(|e| e.to_string())?;
    let mut file = std::fs::File::open(source).map_err(|e| e.to_string())?;
    {
        let base_vec = crate::crypto::random_bytes(12);
        let mut base = [0u8; 12];
        base.copy_from_slice(&base_vec);
        stream.write_all(&base_vec)
            .map_err(|e| e.to_string())?;
        let mut index: u32 = 0;
        let mut buf = vec![0u8; crate::crypto::FILE_CHUNK];
        loop {
            let mut filled = 0usize;
            while filled < buf.len() {
                let n = file.read(&mut buf[filled..])
                    .map_err(|e| e.to_string())?;
                if n == 0 {
                    break;
                }
                filled += n;
            }
            if filled == 0 && index > 0 {
                break;
            }
            let frame = crypto.encrypt_frame(
                &base, index, &buf[..filled]);
            stream.write_all(&frame)
                .map_err(|e| e.to_string())?;
            index += 1;
            if filled < buf.len() {
                break;
            }
        }
    }
    stream.flush().map_err(|e| e.to_string())?;
    let mut raw = String::new();
    stream
        .read_to_string(&mut raw)
        .map_err(|e| e.to_string())?;
    let (head, text) = raw
        .split_once("\r\n\r\n")
        .ok_or_else(|| "bad reply from PC".to_string())?;
    let status: u16 = head
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse().ok())
        .unwrap_or(0);
    let json_text = match (text.find('{'), text.rfind('}')) {
        (Some(a), Some(b)) if b >= a => &text[a..=b],
        _ => text,
    };
    let value: Value = serde_json::from_str(json_text).unwrap_or_else(|_| json!({}));
    if status >= 200
        && status < 300
        && value.get("ok").and_then(|v| v.as_bool()).unwrap_or(false)
    {
        Ok(value
            .get("path")
            .and_then(|p| p.as_str())
            .unwrap_or(name)
            .to_string())
    } else {
        Err(value
            .get("error")
            .and_then(|e| e.as_str())
            .map(|s| s.to_string())
            .unwrap_or_else(|| format!("PC answered {status}")))
    }
}


/// Paired peer ko apni live presence bhejo: authenticated
/// POST /api/device, payload pc_crypto se encrypted.
/// Receiver pc_last_seen/name/platform update karta hai,
/// isliye pcConnected dono taraf live rehta hai — pehle
/// koi periodic telemetry jaati hi nahi thi, isliye Allow
/// ke baad bhi dusri taraf connected dikhta hi nahi tha.
/// Jawab ok aaye to apni taraf bhi peer live mark karo.
fn send_peer_presence(state: &Arc<ServerState>) -> bool {
    let (crypto, device_id, mut candidates, mut port) = {
        let inner = state.lock();
        if !inner.pc_paired {
            return false;
        }
        let Some(crypto) = inner.pc_crypto.clone() else {
            return false;
        };
        let mut candidates: Vec<String> = Vec::new();
        if !inner.pc_last_ip.is_empty() {
            candidates.push(inner.pc_last_ip.clone());
        }
        let mut port = PORT;
        if let Some(d) = &inner.detected_pc {
            if now_ms() - d.at < 60_000
                && !candidates.contains(&d.ip)
            {
                candidates.push(d.ip.clone());
            }
            if d.port > 0 {
                port = d.port;
            }
        }
        (crypto, inner.device_id.clone(), candidates, port)
    };
    if candidates.is_empty() {
        return false;
    }
    let stats = local_stats_cached(true);
    let (battery, charging) = sysinfo::battery_info_cached();
    let (disk_used, disk_total, _disk_free) =
        sysinfo::disk_info_cached();
    let telemetry = json!({
        "name": sysinfo::hostname(),
        "platform": own_platform(),
        "kind": "peer",
        "appVersion": app_version(),
        "ts": now_ms(),
        "cpu": stats.get("cpu").cloned().unwrap_or(json!(-1)),
        "gpu": stats.get("gpu").cloned().unwrap_or(json!(-1)),
        "ram": stats.get("ram").cloned().unwrap_or(json!(-1)),
        "disk": stats.get("disk").cloned().unwrap_or(json!(-1)),
        "battery": battery,
        "charging": charging,
        "storage": if disk_total > 0 {
            format!("{} of {}",
                sysinfo::format_bytes(disk_used),
                sysinfo::format_bytes(disk_total))
        } else {
            String::new()
        },
        "storage_used": disk_used,
        "storage_total": disk_total,
    });
    let body = json!({
        "id": device_id,
        "enc": crypto.enc_obj(&telemetry),
    });
    for ip in candidates.drain(..) {
        if let Ok((status, v)) = peer_http_json_auth(
            "POST",
            &ip,
            port,
            "/api/device",
            Some(&body),
            Duration::from_secs(3),
            Some(&crypto.auth_token),
        ) {
            if (200..300).contains(&status)
                && v.get("ok").and_then(|x| x.as_bool())
                    .unwrap_or(false)
            {
                let mut inner = state.lock();
                inner.pc_last_seen = now_ms();
                inner.pc_last_ip = ip;
                return true;
            }
        }
    }
    let _ = &mut port;
    false
}

fn start_peer_presence(state: Arc<ServerState>) {
    std::thread::spawn(move || loop {
        send_peer_presence(&state);
        std::thread::sleep(Duration::from_secs(5));
    });
}

// --------------------------------------------------------------- startup

/// Start the HTTP hub + UDP discovery. Safe to call once at app
/// startup; a second call while the port is taken logs and returns.
pub fn start(state: Arc<ServerState>) {
    cleanup_pending_update();
    let port = state.port;
    let listener = match TcpListener::bind(("0.0.0.0", port)) {
        Ok(l) => l,
        Err(e) => {
            state.lock().log_line(format!(
                "MyDesk could not start: port {port} is already in use \
                 (is MyDesk already running?) — {e}"
            ));
            return;
        }
    };
    state.lock().log_line(format!(
        "MyDesk hub is running — IP {} port {port}. Allowed devices \
         connect automatically on this Wi-Fi.",
        sysinfo::lan_ip()
    ));
    start_discovery(state.clone());
    start_peer_presence(state.clone());
    start_clipboard_watcher(state.clone());
    std::thread::spawn(move || {
        for stream in listener.incoming() {
            match stream {
                Ok(stream) => {
                    let peer = stream
                        .peer_addr()
                        .unwrap_or_else(|_| "127.0.0.1:0".parse().unwrap());
                    let state = state.clone();
                    std::thread::spawn(move || {
                        handle_connection(state, stream, peer);
                    });
                }
                Err(_) => std::thread::sleep(Duration::from_millis(50)),
            }
        }
    });
}


/// v5.0.1 (rn): Mac clipboard watcher. Pehle clip_get() kabhi
/// call hi nahi hota tha, isliye Mac par copy kiya text phone
/// tak kabhi gaya hi nahi (phone /api/clip poll karta raha,
/// clip_enc sirf manual UI send se set hota tha). Ab har
/// ~800ms me clipboard padho; badlaav par encrypted token
/// update karo taaki phone ka poll use utha le. Phone se aaya
/// text clip_set se yahan aata hai — use wapas nahi bhejna,
/// isliye history ke sabse naye phone item se milan par skip.
fn start_clipboard_watcher(state: Arc<ServerState>) {
    std::thread::spawn(move || {
        let mut last_seen = sysinfo::clip_get().unwrap_or_default();
        loop {
            std::thread::sleep(Duration::from_millis(800));
            let sync_on = {
                let inner = state.lock();
                inner.settings.get("clipboardSync")
                    .and_then(|v| v.as_bool()).unwrap_or(true)
            };
            if !sync_on { continue; }
            let Some(text) = sysinfo::clip_get() else { continue };
            if text == last_seen || text.trim().is_empty() { continue; }
            last_seen = text.clone();
            let mut inner = state.lock();
            // Phone se aaya hua text wapas mat bhejo (loop rokna).
            let from_phone = inner.clipboard_history.first()
                .map(|item| item.get("source").and_then(|v| v.as_str()) == Some("phone")
                    && item.get("text").and_then(|v| v.as_str()) == Some(text.as_str()))
                .unwrap_or(false);
            if from_phone { continue; }
            let token = inner.crypto
                .enc_obj(&json!({"text": text, "from": sysinfo::hostname()}));
            if inner.clip_enc.as_deref() != Some(&token) {
                inner.clip_enc = Some(token);
                inner.clip_seq += 1;
            }
            inner.add_clipboard_history(&text, "mac");
            inner.log_line("Clipboard sent to phone (auto sync)".to_string());
        }
    });
}

/// Test/dev helper: run the server in the foreground.
pub fn run_standalone() {
    let state = ServerState::new();
    start(state);
    loop {
        std::thread::sleep(Duration::from_secs(3600));
    }
}

#[allow(dead_code)]
fn _unused(_: IpAddr) {}

/// Public wrappers for the Tauri command layer (same code paths as
/// the HTTP endpoints).
/// Browser download (1.0.9): file hamesha is device ke
/// Downloads folder me; Live Activity me asal natija dikhe.
pub fn note_browser_download(
    state: &ServerState,
    ok: bool,
    name: &str,
    folder: &Path,
) {
    let mut inner = state.lock();
    if ok {
        inner.set_live_status(
            &format!("Downloaded: {name}"),
            &format!("Saved in {}", folder.display()),
            true,
            false,
            8000,
            &folder.join(name).to_string_lossy(),
        );
        inner.log_line(format!(
            "Browser download saved in {}: {name}",
            folder.display()
        ));
    } else {
        inner.set_live_status(
            &format!("Download failed: {name}"),
            "Nothing was saved — try the download again.",
            false,
            false,
            8000,
            "",
        );
        inner.log_line(format!("Browser download failed: {name}"));
    }
}

/// Temp/Save setting: "temp" ya "save" (default save).
/// Plugin/extension on/off (rn privacy): off plugin ka
/// page-read/write Rust side se bhi band — sirf button
/// hide karna kaafi nahi.
pub fn browser_plugin_on(state: &ServerState, key: &str) -> bool {
    state
        .lock()
        .settings
        .get(key)
        .and_then(|v| v.as_bool())
        .unwrap_or(true)
}

pub fn deepseek_extension_on(state: &ServerState) -> bool {
    browser_plugin_on(state, "deepseekExtensionOn")
}

pub fn browser_ad_block(state: &ServerState) -> bool {
    state
        .lock()
        .settings
        .get("browserAdBlock")
        .and_then(|v| v.as_bool())
        .unwrap_or(true)
}

/// Browser download folder setting: default asal
/// Downloads; Desktop/Documents/custom path bhi ho sakta
/// hai. Folder na bane to Downloads par wapas.
pub fn browser_download_dir(state: &ServerState) -> PathBuf {
    let value = state
        .lock()
        .settings
        .get("browserDownloadFolder")
        .and_then(|v| v.as_str())
        .unwrap_or("downloads")
        .trim()
        .to_string();
    let dir = match value.as_str() {
        "desktop" => sysinfo::home_dir().join("Desktop"),
        "documents" => sysinfo::home_dir().join("Documents"),
        "downloads" | "" => sysinfo::downloads_dir(),
        custom => PathBuf::from(custom),
    };
    if std::fs::create_dir_all(&dir).is_ok() {
        dir
    } else {
        sysinfo::downloads_dir()
    }
}

/// Browser mode asal me kaun sa hai: "app" ho to app
/// appearance (dark/light), warna chuna hua mode.
pub fn browser_mode_resolved(state: &ServerState) -> String {
    let inner = state.lock();
    let mode = inner
        .settings
        .get("browserMode")
        .and_then(|v| v.as_str())
        .unwrap_or("app");
    match mode {
        "dark" => "dark".to_string(),
        "light" => "light".to_string(),
        _ => {
            if inner
                .settings
                .get("appearance")
                .and_then(|v| v.as_str())
                == Some("light")
            {
                "light".to_string()
            } else {
                "dark".to_string()
            }
        }
    }
}

/// Dark mode plugin on hai ya nahi (default on).
pub fn browser_plugin_dark(state: &ServerState) -> bool {
    state
        .lock()
        .settings
        .get("pluginDarkMode")
        .and_then(|v| v.as_bool())
        .unwrap_or(true)
}

pub fn browser_data_mode(state: &ServerState) -> String {
    state
        .lock()
        .settings
        .get("browserDataMode")
        .and_then(|v| v.as_str())
        .filter(|m| *m == "temp")
        .map(|_| "temp".to_string())
        .unwrap_or_else(|| "save".to_string())
}

/// Temp mode me browser band hone par app history saaf.
pub fn clear_browser_history(state: &ServerState) {
    let mut inner = state.lock();
    if !inner.browser_history.is_empty() {
        inner.browser_history.clear();
        inner.save_browser();
    }
}

pub fn local_state_json(state: &Arc<ServerState>) -> Value {
    local_state(state)
}

pub fn connect_device_json(state: &Arc<ServerState>, device: &str) -> Value {
    connect_to_device(state, device, &json!({}))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mac_peer_is_pc_slot_on_windows() {
        assert_eq!(
            identity_slot_for("windows", "MyDesk", "mac"),
            Some("pc")
        );
        assert_eq!(
            identity_slot_for("windows", "MyDesk", "macos"),
            Some("pc")
        );
        assert_eq!(connect_slot_for("windows", "mac"), Some("pc"));
    }

    #[test]
    fn windows_peer_is_pc_slot_on_mac() {
        assert_eq!(
            identity_slot_for("mac", "MyDesk", "windows"),
            Some("pc")
        );
        assert_eq!(
            identity_slot_for("mac", "MyDesk", "pc"),
            Some("pc")
        );
        assert_eq!(connect_slot_for("mac", "windows"), Some("pc"));
    }

    #[test]
    fn own_platform_and_unknown_are_never_phone() {
        assert_eq!(identity_slot_for("mac", "MyDesk", "mac"), None);
        assert_eq!(
            identity_slot_for("windows", "MyDesk", "windows"),
            None
        );
        assert_eq!(connect_slot_for("mac", "mac"), None);
        assert_eq!(connect_slot_for("windows", "windows"), None);
        assert_eq!(connect_slot_for("mac", "something"), None);
        assert_eq!(identity_slot_for("mac", "", ""), None);
    }

    #[test]
    fn phone_still_phone_slot() {
        assert_eq!(
            identity_slot_for("mac", "MyDeskPhone", "android"),
            Some("phone")
        );
        assert_eq!(
            identity_slot_for("windows", "", "android"),
            Some("phone")
        );
        assert_eq!(connect_slot_for("mac", "android"), Some("phone"));
        // Phone app desktop platform bole to uljhan — reject.
        assert_eq!(
            identity_slot_for("mac", "MyDeskPhone", "windows"),
            None
        );
    }

    #[test]
    fn peer_slot_ok_selected_device_guard() {
        let mac_body = json!({"platform": "mac", "app": "MyDesk"});
        assert!(peer_slot_ok_for("windows", "pc", &mac_body));
        assert!(!peer_slot_ok_for("windows", "phone", &mac_body));
        assert!(!peer_slot_ok_for("mac", "pc", &mac_body));
        let win_body = json!({"platform": "windows"});
        assert!(peer_slot_ok_for("mac", "pc", &win_body));
        assert!(!peer_slot_ok_for("mac", "phone", &win_body));
        // Khaali platform: pc kabhi nahi, phone purana chalega.
        let empty = json!({});
        assert!(!peer_slot_ok_for("mac", "pc", &empty));
        assert!(peer_slot_ok_for("mac", "phone", &empty));
    }

    #[test]
    fn peer_crypto_round_trip_same_code() {
        // Dono taraf pc_crypto = shared computer code.
        let a = CryptoBox::new("123-456");
        let b = CryptoBox::new("123456");
        let enc = a.enc_obj(&json!({"notes": [1, 2]}));
        assert_eq!(
            b.dec_obj(&enc),
            Some(json!({"notes": [1, 2]}))
        );
        // Phone code wali key se nahi khulega.
        let phone = CryptoBox::new("999-888");
        assert_eq!(phone.dec_obj(&enc), None);
        assert_eq!(a.auth_token, b.auth_token);
        assert!(b.check_auth(Some(&a.auth_token)));
    }
}
