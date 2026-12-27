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

pub fn run() {
    // Start the backend hub before the window opens so the UI's
    // first /api/local/state poll already answers.
    server::start(state());
    let app = tauri::Builder::default()
        .setup(|app| {
            // rn (27 Dec, 1.0.8): Mac par yellow (minimize)
            // button se bhi sirf window hide ho, app close
            // na ho. Tauri minimize ka alag event nahi deta,
            // isliye macOS par minimized state poll karke
            // window ko unminimize + hide kar dete hain.
            // Dock icon click par Reopen handler (neeche)
            // window wapas dikhata hai.
            #[cfg(target_os = "macos")]
            if let Some(window) = app.get_webview_window("main") {
                std::thread::spawn(move || loop {
                    std::thread::sleep(
                        std::time::Duration::from_millis(250),
                    );
                    if window.is_minimized().unwrap_or(false) {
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
            Ok(())
        })
        .on_window_event(|window, event| {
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
            save_file_dialog
        ])
        .build(tauri::generate_context!())
        .expect("error while running MyDesk Plus");
    app.run(|app_handle, event| {
        // rn (27 Dec, 1.0.8): Dock icon click par hidden
        // window wapas khule (red/yellow se hide hui thi).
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
