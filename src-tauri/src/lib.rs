#![recursion_limit = "512"]

//! MyDesk Plus — Tauri + Rust backend.
//!
//! The real backend is the HTTP hub in `server.rs` (port 8765):
//! the Tauri UI talks to it at http://127.0.0.1:8765 (see
//! src/api-base.js, CORS for tauri://localhost), and the existing
//! Android/Windows apps talk to the same hub over the LAN with the
//! Connect + Allow handshake. The Tauri commands below are a thin
//! native shell (dialogs, app info) over that same state.

pub mod crypto;
pub mod desktop;
pub mod server;
pub mod sysinfo;
pub mod tools;

use serde::Serialize;
use std::path::PathBuf;
use std::sync::{Arc, OnceLock};
use tauri::{AppHandle, Manager};
use tauri_plugin_dialog::DialogExt;

const PROTOCOL_VERSION: u32 = 1;

/// Browser UA (rn, 1.0.10): default WKWebView/WebView2
/// UA par WhatsApp Web "Safari 15+ chahiye" bol kar
/// ruk jata tha. Modern Chrome UA se woh aur aisi
/// site asal browser samajh kar khulti hain.
#[cfg(target_os = "macos")]
const BROWSER_USER_AGENT: &str = "Mozilla/5.0 (Macintosh; \
    Intel Mac OS X 10_15_7) AppleWebKit/537.36 \
    (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
#[cfg(target_os = "windows")]
const BROWSER_USER_AGENT: &str = "Mozilla/5.0 (Windows NT \
    10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like \
    Gecko) Chrome/131.0.0.0 Safari/537.36";
#[cfg(not(any(target_os = "macos", target_os = "windows")))]
const BROWSER_USER_AGENT: &str = "Mozilla/5.0 (X11; Linux \
    x86_64) AppleWebKit/537.36 (KHTML, like Gecko) \
    Chrome/131.0.0.0 Safari/537.36";

static STATE: OnceLock<Arc<server::ServerState>> = OnceLock::new();

pub fn state() -> Arc<server::ServerState> {
    STATE
        .get_or_init(server::ServerState::new)
        .clone()
}

#[derive(Serialize)]
struct AppInfo {
    version: String,
    platform: String,
    protocol_version: u32,
}

#[derive(Serialize)]
struct Device {
    device_id: String,
    name: String,
    platform: String,
    connected: bool,
}

#[derive(Serialize)]
struct StorageInfo {
    app_data_bytes: u64,
    cache_bytes: u64,
}

fn app_dirs(app: &AppHandle) -> Result<(PathBuf, PathBuf), String> {
    let data = app
        .path()
        .app_data_dir()
        .map_err(|e| format!("App data folder unavailable: {e}"))?;
    let cache = app
        .path()
        .app_cache_dir()
        .map_err(|e| format!("Cache folder unavailable: {e}"))?;
    Ok((data, cache))
}

#[tauri::command]
fn app_info(app: AppHandle) -> AppInfo {
    AppInfo {
        version: app.package_info().version.to_string(),
        platform: std::env::consts::OS.to_string(),
        protocol_version: PROTOCOL_VERSION,
    }
}

/// Detected/connected devices from the real backend state
/// (UDP discovery + hub presence). Empty until a device is seen —
/// no mock devices.
#[tauri::command]
fn list_devices() -> Vec<Device> {
    let state = server::local_state_json(&state());
    let mut out: Vec<Device> = Vec::new();
    if let Some(d) = state.get("detectedDevice") {
        if !d.is_null() {
            out.push(Device {
                device_id: d
                    .get("deviceId")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string(),
                name: d
                    .get("name")
                    .and_then(|v| v.as_str())
                    .unwrap_or("Android phone")
                    .to_string(),
                platform: d
                    .get("platform")
                    .and_then(|v| v.as_str())
                    .unwrap_or("android")
                    .to_string(),
                connected: state
                    .get("connected")
                    .and_then(|v| v.as_bool())
                    .unwrap_or(false),
            });
        }
    }
    if let Some(d) = state.get("detectedPc") {
        if !d.is_null() {
            out.push(Device {
                device_id: d
                    .get("deviceId")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string(),
                name: d
                    .get("name")
                    .and_then(|v| v.as_str())
                    .unwrap_or("Windows PC")
                    .to_string(),
                platform: d
                    .get("platform")
                    .and_then(|v| v.as_str())
                    .unwrap_or("windows")
                    .to_string(),
                connected: state
                    .get("pcConnected")
                    .and_then(|v| v.as_bool())
                    .unwrap_or(false),
            });
        }
    }
    out
}

/// Selected-device-only Connect + Allow, same code path as
/// POST /api/local/connect-device.
#[tauri::command]
fn connect_device(device_id: String) -> Result<(), String> {
    let slot = if device_id == "pc" || device_id == "windows" {
        "pc"
    } else {
        "phone"
    };
    let result = server::connect_device_json(&state(), slot);
    if result.get("ok").and_then(|v| v.as_bool()).unwrap_or(false) {
        Ok(())
    } else {
        Err(result
            .get("error")
            .and_then(|v| v.as_str())
            .unwrap_or("Connect failed")
            .to_string())
    }
}

/// PDF/Image tools are implemented in the backend
/// (POST /api/local/tool); this command only reports readiness.
#[tauri::command]
fn tool_status() -> Result<(), String> {
    Ok(())
}

#[tauri::command]
fn storage_info(app: AppHandle) -> Result<StorageInfo, String> {
    let (data, cache) = app_dirs(&app)?;
    Ok(StorageInfo {
        app_data_bytes: sysinfo::dir_size(&data),
        cache_bytes: sysinfo::dir_size(&cache),
    })
}

/// Deletes only this app's own cache directory contents. Never
/// touches pairing data, settings, Downloads, or user files.
#[tauri::command]
fn clean_cache(app: AppHandle) -> Result<u64, String> {
    let (_, cache) = app_dirs(&app)?;
    let before = sysinfo::dir_size(&cache);
    if cache.exists() {
        for entry in std::fs::read_dir(&cache)
            .map_err(|e| format!("Cannot read cache folder: {e}"))?
            .flatten()
        {
            let p = entry.path();
            let result = if p.is_dir() {
                std::fs::remove_dir_all(&p)
            } else {
                std::fs::remove_file(&p)
            };
            result.map_err(|e| format!("Cannot delete {}: {e}", p.display()))?;
        }
    }
    Ok(before.saturating_sub(sysinfo::dir_size(&cache)))
}

/// Native multi-file picker. Returns chosen paths.
#[tauri::command]
async fn pick_files(app: AppHandle) -> Result<Vec<String>, String> {
    let files = app
        .dialog()
        .file()
        .set_title("Choose files to send")
        .blocking_pick_files();
    Ok(match files {
        Some(list) => list
            .into_iter()
            .filter_map(|f| f.into_path().ok())
            .map(|p| p.display().to_string())
            .collect(),
        None => Vec::new(),
    })
}

/// Native save dialog. Returns the chosen path, or null on cancel.
#[tauri::command]
async fn save_file_dialog(
    app: AppHandle,
    default_name: String,
) -> Result<Option<String>, String> {
    let file = app
        .dialog()
        .file()
        .set_title("Save file")
        .set_file_name(&default_name)
        .blocking_save_file();
    Ok(match file {
        Some(f) => f.into_path().ok().map(|p| p.display().to_string()),
        None => None,
    })
}

/// Desktop Widget (rn, 1.0.9): chhoti compact window jo
/// wallpaper ke upar rehti hai — CPU/GPU/RAM/Disk %,
/// download/upload speed, Phone/peer connected ya nahi.
/// Tauri me desktop-level (wallpaper se chipki) window ka
/// seedha API nahi hai, isliye ye ek normal chhoti floating
/// window hai: always-on-top NAHI (dusri app ke upar nahi
/// chipkegi), decorations band, taskbar me alag icon nahi
/// (Windows skipTaskbar; Mac par Dock icon app ka hi hai,
/// widget ka alag nahi banta). Drag se jagah badle, jagah
/// Settings me yaad rahe; click par main window khule.
fn create_widget(app: &AppHandle) -> Result<(), String> {
    if let Some(window) = app.get_webview_window("widget") {
        let _ = window.show();
        return Ok(());
    }
    let (_, saved_pos) = server::widget_settings(&state());
    let builder = tauri::WebviewWindowBuilder::new(
        app,
        "widget",
        tauri::WebviewUrl::App("widget.html".into()),
    )
    .title("MyDesk Plus Widget")
    .inner_size(304.0, 172.0)
    .decorations(false)
    .always_on_top(false)
    .resizable(false)
    .maximizable(false)
    .minimizable(false)
    .shadow(false)
    .focused(false);
    // Taskbar me alag icon na aaye (Windows/Linux).
    #[cfg(any(target_os = "windows", target_os = "linux"))]
    let builder = builder.skip_taskbar(true);
    // Transparent rounded card: Windows par safe hai. Mac
    // par transparency ke liye private API chahiye jo hum
    // nahi le rahe — wahan card ke rang ki opaque window.
    #[cfg(target_os = "windows")]
    let builder = builder.transparent(true);
    let window = builder
        .build()
        .map_err(|e| format!("Desktop Widget could not open: {e}"))?;
    if let Some((x, y)) = saved_pos {
        let _ = window.set_position(tauri::PhysicalPosition::new(x, y));
    }
    // Drag ke baad jagah yaad rakho (throttle: har pixel
    // par settings file nahi likhni; aakhiri jagah ek
    // chhote delay ke baad pakki save hoti hai).
    window.on_window_event(move |event| {
        if let tauri::WindowEvent::Moved(pos) = event {
            use std::sync::atomic::{AtomicI32, AtomicU64, Ordering};
            static LAST_X: AtomicI32 = AtomicI32::new(0);
            static LAST_Y: AtomicI32 = AtomicI32::new(0);
            static GEN: AtomicU64 = AtomicU64::new(0);
            LAST_X.store(pos.x, Ordering::SeqCst);
            LAST_Y.store(pos.y, Ordering::SeqCst);
            let gen = GEN.fetch_add(1, Ordering::SeqCst) + 1;
            std::thread::spawn(move || {
                std::thread::sleep(
                    std::time::Duration::from_millis(600),
                );
                if GEN.load(Ordering::SeqCst) == gen {
                    server::save_widget_position(
                        &state(),
                        LAST_X.load(Ordering::SeqCst),
                        LAST_Y.load(Ordering::SeqCst),
                    );
                }
            });
        }
    });
    Ok(())
}

/// Settings toggle: on = widget bane, off = band ho jaye.
/// Setting khud server settings (widgetOn) me save hoti
/// hai, isliye restart par on ho to widget khud khulta hai
/// (setup me).
#[tauri::command]
fn set_desktop_widget(app: AppHandle, on: bool) -> Result<(), String> {
    if on {
        create_widget(&app)
    } else {
        if let Some(window) = app.get_webview_window("widget") {
            let _ = window.close();
        }
        Ok(())
    }
}

/// Widget click = main app window khule/focus ho.
#[tauri::command]
fn open_main_window(app: AppHandle) {
    if let Some(window) = app.get_webview_window("main") {
        let _ = window.unminimize();
        let _ = window.show();
        let _ = window.set_focus();
    }
}


/// Temp/Save (rn, 1.0.9): khuli Temp browser windows ke
/// label, taaki band hone par unka data saaf ho sake.
fn temp_browser_labels(
) -> &'static std::sync::Mutex<std::collections::HashSet<String>> {
    static LABELS: std::sync::OnceLock<
        std::sync::Mutex<std::collections::HashSet<String>>,
    > = std::sync::OnceLock::new();
    LABELS.get_or_init(|| {
        std::sync::Mutex::new(std::collections::HashSet::new())
    })
}

const AD_BLOCK_SCRIPT: &str = r#"
(() => {
  const css = [
    'ins.adsbygoogle',
    'iframe[src*="doubleclick.net"]',
    'iframe[src*="googlesyndication.com"]',
    '[id^="google_ads_"]',
    '[class*="ad-banner"]',
    '[class*="adsbygoogle"]',
    'div[data-ad-slot]',
    'div[data-google-query-id]'
  ].join(',') + '{display:none!important}';
  const add = () => {
    if (document.getElementById('mydesk-adblock')) return;
    const style = document.createElement('style');
    style.id = 'mydesk-adblock';
    style.textContent = css;
    (document.head || document.documentElement)
      .appendChild(style);
  };
  if (document.readyState === 'loading')
    document.addEventListener('DOMContentLoaded', add);
  else add();
})();
"#;

/// Dark mode plugin (rn, 1.0.9): halki page ko dark
/// karo, photo/video ke rang wapas ulta karke asal
/// rakho. Pehle se dark page chhod do. Kuch site par
/// ajeeb lag sakta hai — plugin off karne se hat jata
/// hai (nayi page par script hi nahi lagti, khuli page
/// par browser_dark_mode_apply hatata hai).
const DARK_MODE_SCRIPT: &str = r#"
(() => {
  const apply = () => {
    if (document.getElementById('mydesk-dark')) return;
    const bg = getComputedStyle(
      document.body || document.documentElement)
      .backgroundColor || '';
    const m = bg.match(/[\d.]+/g);
    let lum = 255;
    if (m && m.length >= 3) {
      lum = 0.2126 * m[0] + 0.7152 * m[1] +
        0.0722 * m[2];
      if (m[3] !== undefined && +m[3] === 0) lum = 255;
    }
    if (lum < 90) return;
    const style = document.createElement('style');
    style.id = 'mydesk-dark';
    style.textContent =
      'html{filter:invert(1) hue-rotate(180deg);' +
      'background:#111}' +
      'img,video,canvas,picture,iframe{' +
      'filter:invert(1) hue-rotate(180deg)}';
    (document.head || document.documentElement)
      .appendChild(style);
  };
  if (document.readyState === 'loading')
    document.addEventListener('DOMContentLoaded', apply);
  else apply();
})();
"#;

const AD_BLOCK_REMOVE_SCRIPT: &str = r#"
(() => {
  const el = document.getElementById('mydesk-adblock');
  if (el) el.remove();
  return JSON.stringify({ ok: true,
    removed: !!el });
})()
"#;

const DARK_MODE_REMOVE_SCRIPT: &str = r#"
(() => {
  const el = document.getElementById('mydesk-dark');
  if (el) el.remove();
  return JSON.stringify({ ok: true,
    removed: !!el });
})()
"#;

/// Browser mode ka Tauri theme (dark/light).
fn browser_theme() -> tauri::Theme {
    if server::browser_mode_resolved(&state()) == "light" {
        tauri::Theme::Light
    } else {
        tauri::Theme::Dark
    }
}

fn browser_profile_dir(temp: bool) -> PathBuf {
    sysinfo::app_data_dir().join(if temp {
        "browser-temp-profile"
    } else {
        "browser-profile"
    })
}

/// Temp data saaf karo: app history + khuli Temp windows
/// ka browsing data (cookies/cache/site data). Save
/// profile aur main app data ko haath nahi lagta.
/// Platform asal me jo delete kar sake wahi hota hai:
/// Mac non-persistent store, Windows WebView2 incognito
/// + ClearBrowsingDataAll; temp profile folder aakhiri
/// Temp window band hone ke baad delete ki koshish hoti
/// hai (file lock ho to agli baar phir saaf hoga).
fn clear_temp_browser_data(app: &AppHandle) {
    server::clear_browser_history(&state());
    let labels: Vec<String> = temp_browser_labels()
        .lock()
        .map(|set| set.iter().cloned().collect())
        .unwrap_or_default();
    for label in &labels {
        if let Some(window) = app.get_webview_window(label) {
            let _ = window.clear_all_browsing_data();
        }
    }
    if labels.is_empty() {
        let dir = browser_profile_dir(true);
        if dir.exists() {
            let _ = std::fs::remove_dir_all(&dir);
        }
    }
    state().log(
        "Temp/Save: Temp browser data cleared (history, \
         cookies, cache, site data)"
            .to_string(),
    );
}

/// Browser section band hone par UI ye bulata hai; Temp
/// ho tabhi saaf hota hai, Save par kuch nahi mitta.
#[tauri::command]
fn clear_temp_browser(app: AppHandle) {
    if server::browser_data_mode(&state()) == "temp" {
        clear_temp_browser_data(&app);
    }
}

/// DeepSeek built-in extension (rn, 1.0.9): apna side
/// panel Browser me hai, par chat.deepseek.com iframe
/// embed mana karta hai (CSP frame-ancestors 'none'),
/// isliye website panel ke andar embed NAHI hoti — woh
/// app ke bagal me ek alag side window me khulti hai.
/// Page read/write asal hai: page window / DeepSeek
/// window me native eval se script chalta hai (cross-
/// origin DOM panel se seedha nahi milta, isliye ye
/// raasta hai). Login user khud site par karega;
/// password yahan kabhi nahi maanga/store hota. Sirf
/// full screen Browser par chalana UI gate karta hai.
fn browser_window_labels(
) -> &'static std::sync::Mutex<Vec<String>> {
    static LABELS: std::sync::OnceLock<
        std::sync::Mutex<Vec<String>>,
    > = std::sync::OnceLock::new();
    LABELS.get_or_init(|| std::sync::Mutex::new(Vec::new()))
}

fn latest_browser_window(
    app: &AppHandle,
) -> Option<tauri::WebviewWindow> {
    let mut labels = browser_window_labels().lock().ok()?;
    while let Some(label) = labels.last() {
        if let Some(window) = app.get_webview_window(label) {
            return Some(window);
        }
        labels.pop();
    }
    None
}

/// Page/DeepSeek window me script chala kar uska JSON
/// result wapas lao. Script hamesha JSON string return
/// karta hai; callback ko woh JSON-encoded milti hai,
/// isliye do baar parse hota hai.
async fn eval_json(
    window: &tauri::WebviewWindow,
    script: String,
) -> Result<serde_json::Value, String> {
    let (tx, rx) = std::sync::mpsc::channel::<String>();
    window
        .eval_with_callback(script, move |result| {
            let _ = tx.send(result);
        })
        .map_err(|e| format!("Page script could not run: {e}"))?;
    let raw = rx
        .recv_timeout(std::time::Duration::from_secs(6))
        .map_err(|_| {
            "Page did not answer in time. Bring the page \
             window to the front and try again."
                .to_string()
        })?;
    let inner: String = serde_json::from_str(&raw)
        .unwrap_or_else(|_| raw.clone());
    serde_json::from_str(&inner).map_err(|_| {
        "Page answer could not be read.".to_string()
    })
}

const PAGE_READ_SCRIPT: &str = r#"
(() => {
  try {
    const sel = String(window.getSelection() || '').trim();
    const text = (document.body
      ? document.body.innerText || '' : '')
      .replace(/\n{3,}/g, '\n\n').trim().slice(0, 12000);
    return JSON.stringify({ ok: true,
      title: document.title || '',
      url: location.href, selection: sel, text });
  } catch (e) {
    return JSON.stringify({ ok: false,
      error: String(e && e.message || e) });
  }
})()
"#;

/// Text bharne wala script: focused text box pehle,
/// warna page ka pehla dikhai dene wala text box.
/// Password box kabhi nahi chhoota. React jaise page
/// ke liye native value setter + input event.
fn page_write_script(text: &str) -> String {
    let encoded = serde_json::to_string(text)
        .unwrap_or_else(|_| "\"\"".to_string());
    format!(
        r#"
(() => {{
  try {{
    const text = {encoded};
    const visible = (el) => {{
      const r = el.getBoundingClientRect();
      const s = getComputedStyle(el);
      return r.width > 0 && r.height > 0 &&
        s.display !== 'none' &&
        s.visibility !== 'hidden';
    }};
    const editable = (el) => !!el &&
      (el.isContentEditable || el.tagName === 'TEXTAREA' ||
       (el.tagName === 'INPUT' &&
        /^(text|search|url|email|tel|number|)$/i
          .test(el.type || 'text')));
    let el = document.activeElement;
    if (!editable(el) || !visible(el) ||
        el.disabled || el.readOnly) {{
      el = [...document.querySelectorAll(
        'textarea, input, [contenteditable="true"], ' +
        '[contenteditable=""]')]
        .filter((e) => editable(e) && visible(e) &&
          !e.disabled && !e.readOnly)[0];
    }}
    if (!el) return JSON.stringify({{ ok: false,
      error: 'No text box found on the page. Click ' +
        'in a text box on the page first, then try ' +
        'again.' }});
    el.focus();
    if (el.isContentEditable) {{
      document.execCommand('insertText', false, text);
    }} else {{
      const proto = el.tagName === 'TEXTAREA'
        ? HTMLTextAreaElement.prototype
        : HTMLInputElement.prototype;
      const setter = Object
        .getOwnPropertyDescriptor(proto, 'value')?.set;
      const start = el.selectionStart ?? el.value.length;
      const end = el.selectionEnd ?? el.value.length;
      const next = el.value.slice(0, start) + text +
        el.value.slice(end);
      if (setter) setter.call(el, next);
      else el.value = next;
      try {{
        el.selectionStart = el.selectionEnd =
          start + text.length;
      }} catch {{}}
      el.dispatchEvent(new InputEvent('input',
        {{ bubbles: true, inputType: 'insertText',
           data: text }}));
      el.dispatchEvent(new Event('change',
        {{ bubbles: true }}));
    }}
    return JSON.stringify({{ ok: true,
      target: el.tagName.toLowerCase() +
        (el.placeholder
          ? ' "' + el.placeholder.slice(0, 60) + '"'
          : '') }});
  }} catch (e) {{
    return JSON.stringify({{ ok: false,
      error: String(e && e.message || e) }});
  }}
}})()
"#
    )
}

/// DeepSeek chat box bharna: maujooda draft ke aage
/// jodo, Send kabhi khud nahi dabta.
fn deepseek_fill_script(text: &str) -> String {
    let encoded = serde_json::to_string(text)
        .unwrap_or_else(|_| "\"\"".to_string());
    format!(
        r#"
(() => {{
  try {{
    const text = {encoded};
    const visible = (el) => {{
      const r = el.getBoundingClientRect();
      return r.width > 0 && r.height > 0;
    }};
    const el = [...document.querySelectorAll('textarea')]
      .filter(visible)[0];
    if (!el) return JSON.stringify({{ ok: false,
      error: 'DeepSeek chat box not found yet — wait ' +
        'for the page to load and log in on the ' +
        'DeepSeek site, then try again.' }});
    el.focus();
    const setter = Object.getOwnPropertyDescriptor(
      HTMLTextAreaElement.prototype, 'value')?.set;
    const next = el.value
      ? el.value.replace(/\s+$/, '') + '\n\n' + text
      : text;
    if (setter) setter.call(el, next);
    else el.value = next;
    el.dispatchEvent(new InputEvent('input',
      {{ bubbles: true, inputType: 'insertText',
         data: text }}));
    el.dispatchEvent(new Event('change',
      {{ bubbles: true }}));
    return JSON.stringify({{ ok: true }});
  }} catch (e) {{
    return JSON.stringify({{ ok: false,
      error: String(e && e.message || e) }});
  }}
}})()
"#
    )
}

/// DeepSeek side window kholo/band karo. Wahi browser
/// profile jo Browser pages ka hai, isliye Save mode me
/// login bacha rehta hai; Temp mode me incognito, login
/// band karne par nahi bachega.
#[tauri::command]
fn deepseek_panel(app: AppHandle, open: bool) -> Result<bool, String> {
    // Privacy (rn): extension off = side window bhi
    // nahi khulegi, page/data bilkul nahi padha jayega.
    if open && !server::deepseek_extension_on(&state()) {
        return Err(
            "AI Chat (DeepSeek) is off — turn it on in \
             Browser Settings > Extensions first."
                .to_string(),
        );
    }
    if !open {
        if let Some(window) =
            app.get_webview_window("deepseek-panel")
        {
            let _ = window.close();
        }
        return Ok(false);
    }
    if let Some(window) =
        app.get_webview_window("deepseek-panel")
    {
        let _ = window.unminimize();
        let _ = window.show();
        let _ = window.set_focus();
        return Ok(true);
    }
    let temp = server::browser_data_mode(&state()) == "temp";
    let profile_dir = browser_profile_dir(temp);
    let _ = std::fs::create_dir_all(&profile_dir);
    let url: tauri::Url = "https://chat.deepseek.com/"
        .parse()
        .map_err(|_| "DeepSeek address is not valid.".to_string())?;
    let mut builder = tauri::WebviewWindowBuilder::new(
        &app,
        "deepseek-panel",
        tauri::WebviewUrl::External(url),
    )
    .data_directory(profile_dir)
    .profile_identifier(*b"mydesk-browser01")
    .incognito(temp)
    .user_agent(BROWSER_USER_AGENT)
    .theme(Some(browser_theme()))
    .title("DeepSeek — MyDesk Plus")
    .inner_size(430.0, 820.0)
    .min_inner_size(340.0, 500.0)
    .decorations(true)
    .resizable(true);
    // App window ke bagal me side window ki tarah rakho;
    // jagah na mile to OS jahan rakhe wahi sahi.
    if let Some(main) = app.get_webview_window("main") {
        if let (Ok(pos), Ok(size)) =
            (main.outer_position(), main.outer_size())
        {
            builder = builder.position(
                (pos.x + size.width as i32 + 8) as f64,
                pos.y as f64,
            );
        }
    }
    builder
        .build()
        .map_err(|e| {
            format!("DeepSeek window could not open: {e}")
        })?;
    Ok(true)
}

#[tauri::command]
async fn browser_page_read(
    app: AppHandle,
) -> Result<serde_json::Value, String> {
    if !server::deepseek_extension_on(&state())
        && !server::browser_plugin_on(&state(), "pluginTranslate")
    {
        return Err(
            "Page reading is off — AI Chat (DeepSeek) \
             and Translate are both off, so nothing \
             was read."
                .to_string(),
        );
    }
    let window = latest_browser_window(&app).ok_or_else(|| {
        "No page window is open. Open a page in Browser \
         first, then read it."
            .to_string()
    })?;
    eval_json(&window, PAGE_READ_SCRIPT.to_string()).await
}

#[tauri::command]
async fn browser_page_write(
    app: AppHandle,
    text: String,
) -> Result<serde_json::Value, String> {
    if !server::deepseek_extension_on(&state()) {
        return Err(
            "AI Chat (DeepSeek) is off — nothing was \
             written to the page."
                .to_string(),
        );
    }
    let window = latest_browser_window(&app).ok_or_else(|| {
        "No page window is open. Open a page in Browser \
         first, then insert text."
            .to_string()
    })?;
    eval_json(&window, page_write_script(&text)).await
}

#[tauri::command]
async fn deepseek_fill(
    app: AppHandle,
    text: String,
) -> Result<serde_json::Value, String> {
    if !server::deepseek_extension_on(&state()) {
        return Err(
            "AI Chat (DeepSeek) is off — nothing was \
             sent."
                .to_string(),
        );
    }
    let window = app
        .get_webview_window("deepseek-panel")
        .ok_or_else(|| {
            "DeepSeek side window is not open.".to_string()
        })?;
    eval_json(&window, deepseek_fill_script(&text)).await
}

/// Browser mode badle to khuli page/DeepSeek windows ka
/// theme bhi badlo. Mode setting server me saved hai;
/// yahan sirf asal resolved dark/light lagta hai.
#[tauri::command]
fn browser_set_mode(app: AppHandle) -> String {
    let theme = browser_theme();
    for (label, window) in app.webview_windows() {
        if label.starts_with("browser-")
            || label == "deepseek-panel"
        {
            let _ = window.set_theme(Some(theme));
        }
    }
    server::browser_mode_resolved(&state())
}

/// Dark mode plugin khuli page par lagao/hatao. Nayi
/// page par initialization script khud lagti hai jab
/// plugin on ho.
#[tauri::command]
async fn browser_dark_mode_apply(
    app: AppHandle,
    on: bool,
) -> Result<serde_json::Value, String> {
    if on && !server::browser_plugin_on(&state(), "pluginDarkMode") {
        return Err("Dark mode plugin is off.".to_string());
    }
    let window = latest_browser_window(&app).ok_or_else(|| {
        "No page window is open — dark mode will apply \
         to new pages."
            .to_string()
    })?;
    let script = if on {
        format!(
            "{}\nJSON.stringify({{ ok: true }})",
            DARK_MODE_SCRIPT
        )
    } else {
        DARK_MODE_REMOVE_SCRIPT.to_string()
    };
    eval_json(&window, script).await
}

/// Ad-block plugin khuli page par lagao/hatao. Off
/// karne par khuli page se bhi style hat jata hai —
/// page par kuch nahi chalta rehta.
#[tauri::command]
async fn browser_adblock_apply(
    app: AppHandle,
    on: bool,
) -> Result<serde_json::Value, String> {
    if on && !server::browser_ad_block(&state()) {
        return Err("Ad block is off.".to_string());
    }
    let window = latest_browser_window(&app).ok_or_else(|| {
        "No page window is open — ad block will apply \
         to new pages."
            .to_string()
    })?;
    let script = if on {
        format!(
            "{}\nJSON.stringify({{ ok: true }})",
            AD_BLOCK_SCRIPT
        )
    } else {
        AD_BLOCK_REMOVE_SCRIPT.to_string()
    };
    eval_json(&window, script).await
}

/// PDF plugin: page ka print dialog kholo, wahan Save
/// as PDF chuna jata hai. WebView seedha PDF file save
/// nahi kar sakta — dialog hi asal raasta hai.
#[tauri::command]
fn browser_print(app: AppHandle) -> Result<bool, String> {
    if !server::browser_plugin_on(&state(), "pluginPdf") {
        return Err("PDF plugin is off.".to_string());
    }
    let window = latest_browser_window(&app).ok_or_else(|| {
        "No page window is open. Open a page first, \
         then save it as PDF."
            .to_string()
    })?;
    window
        .print()
        .map_err(|e| format!("Print dialog could not open: {e}"))?;
    Ok(true)
}

/// Password manager plugin ka page check: login form
/// hai ya nahi, bas itna. Password kabhi padha/store
/// nahi hota.
#[tauri::command]
async fn browser_login_check(
    app: AppHandle,
) -> Result<serde_json::Value, String> {
    if !server::browser_plugin_on(
        &state(),
        "pluginPasswordManager",
    ) {
        return Err(
            "Password manager plugin is off — the page \
             was not checked."
                .to_string(),
        );
    }
    let window = latest_browser_window(&app).ok_or_else(|| {
        "No page window is open.".to_string()
    })?;
    eval_json(
        &window,
        r#"
(() => {
  try {
    const visible = (el) => {
      const r = el.getBoundingClientRect();
      return r.width > 0 && r.height > 0;
    };
    const pw = [...document.querySelectorAll(
      'input[type="password"]')].filter(visible).length;
    return JSON.stringify({ ok: true,
      host: location.hostname, passwordFields: pw });
  } catch (e) {
    return JSON.stringify({ ok: false,
      error: String(e && e.message || e) });
  }
})()
"#
        .to_string(),
    )
    .await
}

/// Video download plugin: page par direct video file
/// mile to downloads folder me curl se utaro. Streaming
/// (m3u8/mpd), blob, YouTube/protected video nahi
/// utarta — saaf message. Download background me chalta
/// hai, pura hone par Live Activity me dikhta hai.
#[tauri::command]
async fn browser_video_download(
    app: AppHandle,
) -> Result<serde_json::Value, String> {
    if !server::browser_plugin_on(
        &state(),
        "pluginVideoDownload",
    ) {
        return Err(
            "Video download plugin is off — the page \
             was not read."
                .to_string(),
        );
    }
    let window = latest_browser_window(&app).ok_or_else(|| {
        "No page window is open. Open a page with a \
         video first."
            .to_string()
    })?;
    let found = eval_json(
        &window,
        r#"
(() => {
  try {
    const vids = [...document.querySelectorAll('video')];
    if (!vids.length) return JSON.stringify({
      ok: false, error: 'No video found on this page.' });
    let src = '';
    for (const v of vids) {
      src = v.currentSrc || v.src || '';
      if (!src) {
        const s = v.querySelector('source');
        src = s ? (s.src || '') : '';
      }
      if (src) break;
    }
    if (!src || src.startsWith('blob:'))
      return JSON.stringify({ ok: false,
        error: 'This video is streaming or protected ' +
          'in the page, so it cannot be downloaded ' +
          'directly. YouTube and similar streaming ' +
          'sites are not supported.' });
    if (/\.(m3u8|mpd)(\?|#|$)/i.test(src))
      return JSON.stringify({ ok: false,
        error: 'This is a streaming video (HLS/DASH), ' +
          'so it cannot be downloaded as one file.' });
    return JSON.stringify({ ok: true, url: src,
      title: document.title || '' });
  } catch (e) {
    return JSON.stringify({ ok: false,
      error: String(e && e.message || e) });
  }
})()
"#
        .to_string(),
    )
    .await?;
    if found.get("ok").and_then(|v| v.as_bool()) != Some(true) {
        return Ok(found);
    }
    let url = found
        .get("url")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string();
    if !(url.starts_with("https://") || url.starts_with("http://")) {
        return Ok(serde_json::json!({ "ok": false,
            "error": "This video has no direct file link, \
                      so it cannot be downloaded." }));
    }
    let lower = url.to_lowercase();
    if lower.contains("youtube.com")
        || lower.contains("youtu.be")
        || lower.contains("googlevideo.com")
    {
        return Ok(serde_json::json!({ "ok": false,
            "error": "YouTube videos cannot be downloaded \
                      here. Use YouTube's own download \
                      option in its app." }));
    }
    let raw_name = url
        .split(['?', '#'])
        .next()
        .unwrap_or("")
        .rsplit('/')
        .next()
        .unwrap_or("")
        .to_string();
    let mut name = server::safe_file_name(&raw_name);
    let has_ext = [".mp4", ".webm", ".mov", ".m4v", ".mkv"]
        .iter()
        .any(|e| name.to_lowercase().ends_with(e));
    if name.is_empty() || !has_ext {
        name = "video.mp4".to_string();
    }
    let dir = server::browser_download_dir(&state());
    let _ = std::fs::create_dir_all(&dir);
    let (stem, ext) = match name.rfind('.') {
        Some(i) if i > 0 => {
            (name[..i].to_string(), name[i..].to_string())
        }
        _ => (name.clone(), String::new()),
    };
    let mut dest = dir.join(&name);
    for n in 1..10000 {
        if !dest.exists() {
            break;
        }
        dest = dir.join(format!("{stem} ({n}){ext}"));
    }
    let file_name = dest
        .file_name()
        .map(|n| n.to_string_lossy().to_string())
        .unwrap_or_else(|| name.clone());
    let folder = dir.clone();
    std::thread::spawn(move || {
        let mut curl_cmd = std::process::Command::new("curl");
        curl_cmd
            .args(["-L", "--fail", "--silent", "-o"])
            .arg(&dest)
            .arg(&url);
        #[cfg(target_os = "windows")]
        {
            use std::os::windows::process::CommandExt;
            curl_cmd.creation_flags(0x0800_0000);
        }
        let ok = curl_cmd
            .status()
            .map(|s| s.success())
            .unwrap_or(false);
        if !ok {
            let _ = std::fs::remove_file(&dest);
        }
        server::note_browser_download(
            &state(),
            ok,
            &file_name,
            &folder,
        );
    });
    Ok(serde_json::json!({ "ok": true,
        "name": name,
        "folder": dir.display().to_string() }))
}

/// Screenshot plugin: WebView page capture nahi kar
/// sakta. Mac par area select karke downloads folder
/// me save; Windows par Snipping Tool khulta hai.
#[tauri::command]
async fn browser_screenshot(
) -> Result<serde_json::Value, String> {
    if !server::browser_plugin_on(
        &state(),
        "pluginScreenshot",
    ) {
        return Err("Screenshot plugin is off.".to_string());
    }
    #[cfg(target_os = "macos")]
    {
        let dir = server::browser_download_dir(&state());
        let _ = std::fs::create_dir_all(&dir);
        let secs = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_secs())
            .unwrap_or(0);
        let mut dest =
            dir.join(format!("MyDesk-Screenshot-{secs}.png"));
        for n in 1..10000 {
            if !dest.exists() {
                break;
            }
            dest = dir.join(format!(
                "MyDesk-Screenshot-{secs} ({n}).png"
            ));
        }
        let status = std::process::Command::new("screencapture")
            .arg("-i")
            .arg(&dest)
            .status()
            .map_err(|e| {
                format!("Screenshot could not start: {e}")
            })?;
        if status.success() && dest.exists() {
            return Ok(serde_json::json!({ "ok": true,
                "path": dest.display().to_string() }));
        }
        return Ok(serde_json::json!({ "ok": false,
            "error": "Screenshot was cancelled — nothing \
                      was saved. If macOS asks for Screen \
                      Recording permission, allow MyDesk \
                      Plus in System Settings." }));
    }
    #[cfg(target_os = "windows")]
    {
        let mut cmd = std::process::Command::new("cmd");
        cmd.args(["/C", "start", "", "ms-screenclip:"]);
        {
            use std::os::windows::process::CommandExt;
            cmd.creation_flags(0x0800_0000);
        }
        cmd.spawn()
            .map_err(|e| {
                format!("Snipping Tool could not open: {e}")
            })?;
        return Ok(serde_json::json!({ "ok": true,
            "message": "Snipping Tool is open — select \
                        the area, then save the picture \
                        there. Windows does not let this \
                        app save the screenshot itself." }));
    }
    #[cfg(not(any(target_os = "macos", target_os = "windows")))]
    {
        Err("Screenshot is not available on this \
             platform."
            .to_string())
    }
}

/// Browser (rn, 1.0.9): Mac + Windows PC dono par Browser
/// shortcut/window kaam kare. window.open par bharosa
/// nahi (platform ke hisaab se alag bartav) — asal Tauri
/// window khulti hai, sirf http/https URL ke liye.
#[tauri::command]
fn open_browser_window(app: AppHandle, url: String) -> Result<(), String> {
    if !(url.starts_with("https://") || url.starts_with("http://")) {
        return Err("Only http/https pages open in Browser.".to_string());
    }
    let parsed: tauri::Url = url
        .parse()
        .map_err(|_| "That address is not valid.".to_string())?;
    use std::sync::atomic::{AtomicU64, Ordering};
    static NEXT: AtomicU64 = AtomicU64::new(1);
    let label = format!(
        "browser-{}",
        NEXT.fetch_add(1, Ordering::SeqCst)
    );
    // Temp/Save: Save = alag browser profile me data
    // bacha rahe (main app data se alag). Temp =
    // incognito (Mac non-persistent store, Windows
    // WebView2 incognito) + alag temp profile, band
    // hone par clear (on_window_event).
    let temp = server::browser_data_mode(&state()) == "temp";
    let profile_dir = browser_profile_dir(temp);
    let _ = std::fs::create_dir_all(&profile_dir);
    if temp {
        if let Ok(mut set) = temp_browser_labels().lock() {
            set.insert(label.clone());
        }
    }
    tauri::WebviewWindowBuilder::new(
        &app,
        label.clone(),
        tauri::WebviewUrl::External(parsed),
    )
    .data_directory(profile_dir)
    .profile_identifier(*b"mydesk-browser01")
    .incognito(temp)
    .user_agent(BROWSER_USER_AGENT)
    // Ad-block plugin (rn, 1.0.9): Tauri WebView me
    // network-level ad/tracker blocking ka API nahi
    // hai, isliye ye sirf aam ad jagah (AdSense/
    // DoubleClick jaise) page par hide karta hai.
    // Dark mode plugin bhi yahin lagta hai. Jo plugin
    // off hai uski script hi nahi lagti. Jhootha daava
    // nahi — Browser Settings me seema saaf likhi hai.
    .initialization_script(format!(
        "{}{}",
        if server::browser_ad_block(&state()) {
            AD_BLOCK_SCRIPT
        } else {
            ""
        },
        if server::browser_plugin_dark(&state()) {
            DARK_MODE_SCRIPT
        } else {
            ""
        }
    ))
    // Browser mode (rn): by default app dark/light
    // jaisa, Browser Settings se badla ho to wahi.
    .theme(Some(browser_theme()))
    .title("MyDesk Plus Browser")
    .inner_size(1180.0, 820.0)
    .decorations(true)
    .resizable(true)
    // Browser download (rn, 1.0.9): seedha is device ke
    // Downloads folder me — app ke andar/cache me kabhi
    // nahi. Pehle koi handler nahi tha, isliye webview ki
    // default jagah par bharosa tha. Naam wahi jo site de,
    // pehle se ho to "name (1).ext" — purani file kabhi
    // chup-chaap overwrite nahi hogi.
    .on_download({
        // Mac par Finished me path nahi milta, isliye
        // Requested wala naam yaad rakho taaki Live
        // Activity me asal file naam dikhe.
        let last_name = std::sync::Arc::new(
            std::sync::Mutex::new(String::new()));
        let last_folder = std::sync::Arc::new(
            std::sync::Mutex::new(sysinfo::downloads_dir()));
        move |_webview, event| {
        use tauri::webview::DownloadEvent;
        match event {
            DownloadEvent::Requested { url, destination } => {
                let suggested = destination
                    .file_name()
                    .map(|n| n.to_string_lossy().to_string())
                    .filter(|n| !n.trim().is_empty())
                    .or_else(|| {
                        url.path_segments()
                            .and_then(|mut seg| seg.next_back())
                            .map(|n| n.to_string())
                            .filter(|n| !n.trim().is_empty())
                    })
                    .unwrap_or_else(|| "download".to_string());
                let clean = server::safe_file_name(&suggested);
                let clean = if clean.is_empty() {
                    "download".to_string()
                } else {
                    clean
                };
                // Downloads folder setting (default asal
                // Downloads; Browser Settings se badle to
                // wahi folder, kahin aur nahi).
                let downloads = server::browser_download_dir(&state());
                if std::fs::create_dir_all(&downloads).is_err() {
                    // Downloads me jagah na bane to download
                    // roko — kahin aur save nahi hoga.
                    state().log(format!(
                        "Browser download stopped: download folder \
                         ({}) could not be created",
                        downloads.display()
                    ));
                    return false;
                }
                let (stem, ext) = match clean.rfind('.') {
                    Some(i) if i > 0 => {
                        (clean[..i].to_string(), clean[i..].to_string())
                    }
                    _ => (clean.clone(), String::new()),
                };
                let mut dest = downloads.join(&clean);
                for n in 1..10000 {
                    if !dest.exists() {
                        break;
                    }
                    dest = downloads.join(format!("{stem} ({n}){ext}"));
                }
                if let Ok(mut slot) = last_folder.lock() {
                    *slot = downloads.clone();
                }
                if let Ok(mut slot) = last_name.lock() {
                    *slot = dest
                        .file_name()
                        .map(|n| n.to_string_lossy().to_string())
                        .unwrap_or_else(|| clean.clone());
                }
                *destination = dest;
                true
            }
            DownloadEvent::Finished { path, success, .. } => {
                let name = path
                    .as_ref()
                    .and_then(|p| p.file_name())
                    .map(|n| n.to_string_lossy().to_string())
                    .filter(|n| !n.is_empty())
                    .or_else(|| {
                        last_name.lock().ok()
                            .map(|slot| slot.clone())
                            .filter(|n| !n.is_empty())
                    })
                    .unwrap_or_else(|| "file".to_string());
                let folder = last_folder
                    .lock()
                    .map(|slot| slot.clone())
                    .unwrap_or_else(|_| sysinfo::downloads_dir());
                server::note_browser_download(
                    &state(), success, &name, &folder);
                true
            }
            _ => true,
        }
        }
    })
    .build()
    .map_err(|e| format!("Browser window could not open: {e}"))?;
    // DeepSeek panel ka page read/write sabse haal ki
    // page window par chale, isliye label yaad rakho.
    if let Ok(mut labels) = browser_window_labels().lock() {
        labels.push(label);
    }
    Ok(())
}


/// Browser full screen (rn, 1.0.9): Browser section ka
/// button dabane par poori screen, wapas dabane/Esc par
/// right section size. Main window ka fixed 940x800 rule
/// sirf full screen time hate hai — wapas aate hi wahi
/// size + non-resizable pakka restore hota hai.
/// Full screen se wapas app window ke asal size par:
/// 940x800 fixed, non-resizable. Browser section/tab UI
/// ke andar waisa hi rehta hai, alag window nahi banti.
// WebviewWindow leta hai, Window nahi: setup wala macOS
// poll thread get_webview_window se handle leta hai aur
// &WebviewWindow ko &Window me badalne ka public raasta
// nahi hai (get_window "unstable" feature ke peeche hai).
// &Window wala signature E0308 deta tha aur woh call sirf
// macOS cfg me thi, isliye Windows build pass hokar Mac
// CI fail hua (1.0.9). set_fullscreen/set_resizable/
// set_size WebviewWindow par bhi hain, bartav wahi hai.
fn restore_main_window(window: &tauri::WebviewWindow) {
    let _ = window.set_fullscreen(false);
    let _ = window.set_resizable(false);
    let _ = window.set_size(tauri::LogicalSize::new(940.0, 800.0));
}

#[tauri::command]
fn set_main_fullscreen(
    app: AppHandle,
    on: bool,
) -> Result<bool, String> {
    let window = app
        .get_webview_window("main")
        .ok_or("Main window not found".to_string())?;
    if on {
        let _ = window.set_resizable(true);
        window
            .set_fullscreen(true)
            .map_err(|e| format!("Full screen could not start: {e}"))?;
    } else {
        if window.is_fullscreen().unwrap_or(false) {
            window
                .set_fullscreen(false)
                .map_err(|e| format!("Full screen could not exit: {e}"))?;
        }
        let _ = window.set_resizable(false);
        let _ = window.set_size(tauri::LogicalSize::new(940.0, 800.0));
    }
    Ok(on)
}

pub fn run() {
    // Start the backend hub before the window opens so the UI's
    // first /api/local/state poll already answers.
    server::start(state());
    let app = tauri::Builder::default()
        .setup(|app| {
            // rn (27 Dec 2026): yellow minimize dot kaam
            // nahi karega — tauri.conf.json me main window
            // minimizable:false hai (Mac yellow disabled,
            // Windows minimize button bhi disabled; red
            // hide/close aur grey fullscreen/maximize
            // behaviour waisa hi). Ye poll ab sirf safety
            // net hai: kisi aur raaste se window minimize
            // ho jaye to unminimize + hide, app close na
            // ho. Dock click par Reopen handler (neeche)
            // window wapas dikhata hai.
            #[cfg(target_os = "macos")]
            if let Some(window) = app.get_webview_window("main") {
                std::thread::spawn(move || loop {
                    std::thread::sleep(
                        std::time::Duration::from_millis(250),
                    );
                    if window.is_minimized().unwrap_or(false) {
                        // Full screen Browser minimize ho to
                        // pehle full screen band + asal size,
                        // phir hide — Dock se restore par
                        // wahi app window right section me
                        // Browser ke saath khulegi, alag
                        // window/full screen space nahi.
                        if window.is_fullscreen().unwrap_or(false) {
                            restore_main_window(&window);
                        }
                        let _ = window.unminimize();
                        let _ = window.hide();
                    }
                });
            }
            // rn (27 Dec 2026, 1.0.9): Mac menu bar me live
            // stats (CPU/GPU/RAM/Disk % + download/upload).
            // Compact tray title, har 2 second update, window
            // hide ho tab bhi dikhe, click par window khule.
            // Windows tray me aisa text nahi hota — wahan nahi.
            #[cfg(target_os = "macos")]
            {
                use tauri::tray::{MouseButton, MouseButtonState,
                    TrayIconBuilder, TrayIconEvent};
                let tray = TrayIconBuilder::with_id("mydesk-stats")
                    .title("MyDesk")
                    .tooltip("MyDesk Plus")
                    .on_tray_icon_event(|tray, event| {
                        if let TrayIconEvent::Click {
                            button: MouseButton::Left,
                            button_state: MouseButtonState::Up,
                            ..
                        } = event
                        {
                            let app = tray.app_handle();
                            if let Some(window) =
                                app.get_webview_window("main")
                            {
                                let _ = window.unminimize();
                                let _ = window.show();
                                let _ = window.set_focus();
                            }
                        }
                    })
                    .build(app)?;
                std::thread::spawn(move || loop {
                    let title = sysinfo::menu_bar_title();
                    let _ = tray.set_title(Some(title.as_str()));
                    std::thread::sleep(
                        std::time::Duration::from_secs(2));
                });
            }
            // Desktop Widget setting on thi to app khulte
            // hi widget bhi khule (saved jagah par).
            if server::widget_settings(&state()).0 {
                if let Err(e) = create_widget(app.handle()) {
                    state().log(e);
                }
            }
            Ok(())
        })
        .on_window_event(|window, event| {
            if window.label() == "widget" {
                // Widget ka close asal close hai (Settings
                // off), main window wala hide rule nahi.
                return;
            }
            if window.label().starts_with("browser-") {
                // Browser page window asal band hogi, hide
                // nahi. Temp window band ho to pehle uska
                // browsing data saaf, aakhiri Temp window
                // ke baad temp profile folder bhi delete.
                if let tauri::WindowEvent::CloseRequested {
                    api, ..
                } = event
                {
                    let is_temp = temp_browser_labels()
                        .lock()
                        .map(|mut set| set.remove(window.label()))
                        .unwrap_or(false);
                    if is_temp {
                        api.prevent_close();
                        server::clear_browser_history(&state());
                        if let Some(webview_window) = window
                            .app_handle()
                            .get_webview_window(window.label())
                        {
                            let _ = webview_window
                                .clear_all_browsing_data();
                        }
                        let last_temp = temp_browser_labels()
                            .lock()
                            .map(|set| set.is_empty())
                            .unwrap_or(true);
                        let window = window.clone();
                        std::thread::spawn(move || {
                            // Clear async hai; thoda ruk kar
                            // window band + temp folder saaf.
                            std::thread::sleep(
                                std::time::Duration::from_millis(350),
                            );
                            let _ = window.destroy();
                            if last_temp {
                                std::thread::sleep(
                                    std::time::Duration::from_millis(350),
                                );
                                let dir = browser_profile_dir(true);
                                if dir.exists() {
                                    let _ = std::fs::remove_dir_all(&dir);
                                }
                            }
                        });
                    }
                }
                return;
            }
            if window.label() != "main" {
                return;
            }
            if let tauri::WindowEvent::CloseRequested { api, .. } =
                event
            {
                // rn (27 Dec, 1.0.8): Mac par red button se
                // hamesha sirf window hide ho, app background
                // me chale — connected ho ya na ho.
                // Windows par purana rule: connect ho to hide
                // (hub chalta rahe), connect na ho to band.
                let hide_instead = cfg!(target_os = "macos")
                    || state().any_connected();
                if hide_instead {
                    api.prevent_close();
                    if window.is_fullscreen().unwrap_or(false) {
                        // Yahan &Window milta hai, par
                        // restore_main_window WebviewWindow
                        // leta hai (upar wali wajah) — wahi
                        // main window ka handle dobara lo.
                        if let Some(main) = window
                            .app_handle()
                            .get_webview_window(window.label())
                        {
                            restore_main_window(&main);
                        }
                    }
                    let _ = window.hide();
                }
            }
        })
        .plugin(tauri_plugin_dialog::init())
        .invoke_handler(tauri::generate_handler![
            app_info,
            list_devices,
            connect_device,
            tool_status,
            storage_info,
            clean_cache,
            pick_files,
            save_file_dialog,
            set_desktop_widget,
            open_main_window,
            open_browser_window,
            deepseek_panel,
            browser_page_read,
            browser_page_write,
            deepseek_fill,
            browser_set_mode,
            browser_dark_mode_apply,
            browser_adblock_apply,
            browser_print,
            browser_login_check,
            browser_video_download,
            browser_screenshot,
            clear_temp_browser,
            set_main_fullscreen
        ])
        .build(tauri::generate_context!())
        .expect("error while running MyDesk Plus");
    app.run(|app_handle, event| {
        // rn (27 Dec, 1.0.8): Dock icon click par hidden
        // window wapas khule (red se hide hui thi).
        #[cfg(target_os = "macos")]
        if let tauri::RunEvent::Reopen { .. } = event {
            if let Some(window) =
                app_handle.get_webview_window("main")
            {
                let _ = window.unminimize();
                let _ = window.show();
                let _ = window.set_focus();
            }
        }
        #[cfg(not(target_os = "macos"))]
        let _ = (app_handle, event);
    });
}
