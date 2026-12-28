#!/usr/bin/env python3
"""MyDesk Plus Android regression checks (v6.06 Dashboard).

Source-level guards for rn's final design rules so a later
build cannot silently bring back: the centre MESH text,
the four shortcuts under Auto Clipboard Sync, a glowing
Send Files button, mock PC live values, or a compress
slider/percentage bar in the PDF/Image tools.

Run: python3 tests/check_mesh_ui.py
Exit code 0 = all pass.
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
SRC = ROOT / "app/src/main/java/com/rn/twindesk"
main = (SRC / "MainActivity.kt").read_text()
nav = (SRC / "BottomNav.kt").read_text()
pdf = (SRC / "ToolsActivity.kt").read_text()
img = (SRC / "ImageToolActivity.kt").read_text()
appstate = (SRC / "AppState.kt").read_text()
hub = (SRC / "ToolsHubActivity.kt").read_text()
hubkt = (SRC / "Hub.kt").read_text()
manifest = (ROOT / "app/src/main/AndroidManifest.xml").read_text()
sync = (SRC / "SyncService.kt").read_text()
gradle = (ROOT / "app/build.gradle").read_text()
strings = (ROOT / "app/src/main/res/values/strings.xml").read_text()

fails = []


def check(name, cond):
    print(("PASS " if cond else "FAIL ") + name)
    if not cond:
        fails.append(name)


# Version / package / name
check("versionCode 157", "versionCode 157" in gradle)
check("versionName 1.0.13", "versionName '1.0.13'" in gradle)
check("package com.rn.twindesk",
      "applicationId 'com.rn.twindesk'" in gradle)
check("app name MyDesk Plus", "MyDesk Plus" in strings)

# Topology: left PC, link symbol centre, right Mac, one line
check("topology label removed (v6.06)",
      "Live Topology" not in main)
check("CPU/GPU/RAM stats where topology was",
      "n.addView(stats)" in main
      and '"CPU"' in main and '"GPU"' in main
      and '"RAM"' in main
      and "AppState.pcCpu" in main)
check("link symbol in cards", 'R.drawable.ic_link' in main)
check("no MESH centre text", "Mesh OK" not in main
      and '"MESH"' not in main)
check("PC node left of Mac node",
      main.index('node("pc"') < main.index('node("mac"'))
check("PC honest offline", '"Not paired"' in main
      and '"Offline"' in main)
check("no mock PC battery/latency",
      "84%" not in main and "8 ms" not in main)
check("no mock Mac stats", "24%" not in main
      and "62%" not in main)

# Selected panel
check("Disconnect below Storage, not beside name (Change 24)",
      'smallBtn("Disconnect", click)' in main
      and "macNode.addView(macDisconnectBtn)" in main)
check("Lock/Unlock single toggle Mac+PC (v6.06 unified)",
      "mac_lock" in main and "mac_unlock" in main
      and 'if (locked) "Unlock" else "Lock"' in main
      and "macLocked" in main and "pcLocked" in main)
check("Send Files beside single Send Photo (v6.09)",
      'smallBtn("Send Files")' in main
      and 'sendFilesBtn.text = "Send Files"' in main
      and "Send Files to Mac" not in main
      and "Send Files to PC" not in main
      and 'smallBtn("Send Photo")' in main
      and "cameraBtn" not in main
      and "galleryBtn" not in main
      and "📷 Camera" not in main
      and "🖼️ Gallery" not in main)
_send_block = main[main.index("sendFilesBtn = smallBtn"):
                   main.index("sendPhotoBtn = smallBtn")]
check("Send Files no glow (same glass style)",
      "elevation" not in _send_block
      and "smallBtn" in _send_block)
check("Auto Clipboard Sync dashboard section removed",
      "Copy on phone" not in main
      and "clipSyncBtn" not in main
      and '"clipboard_sync"' in main)
check("no Shortcuts section on home",
      'label("Shortcuts"' not in main)

# Task Manager: dono tab se gaya (v6.06 PC = Mac tab)
check("Task Manager entry removed both tabs",
      '"Task Manager"' not in main
      and "Windows Task Manager" not in main)
check("live stats data from desktop only",
      "task_manager_request" in main
      and '"task_manager" ->' in sync
      and "macCpu" in appstate
      and "pcCpu" in appstate)

# Settings panel list
for row in ["Connected Devices", "Network",
            "File Transfer", "Clipboard", "Notifications",
            "Privacy & Security", "Theme", "About"]:
    check(f"settings row {row}", row in main)
check("E2EE shown in settings", "E2EE ON" in main)
check("Update from File preserved",
      "Update from File" in main and "pickUpdateFile" in main)

# Tab bar (rn, 28 Dec 2026): sirf Dashboard,
# Tools, Settings ek bar search ke neeche;
# Browser/AI/Devices/Social/Files tab delete.
for label in ["Dashboard", "Tools", "Settings"]:
    check(f"tab bar {label}", f'"{label}"' in nav)
for dead in ["browser", "ai", "devices", "social",
             "files"]:
    check(f"deleted tab absent {dead}",
          f'"{dead}" to "' not in nav)
check("tab order Dashboard<Tools<Settings",
      nav.index('"dashboard"') < nav.index('"tools"')
      < nav.index('"settings"'))
check("tab+search ek bar, bottom nahi",
      "searchRow" not in main
      and "searchBoxView) { key ->" in main
      and "bottomNavHost" not in main)
check("swipe-nav delete Main+Tools hub",
      "override fun dispatchTouchEvent" not in main
      and "override fun dispatchTouchEvent" not in hub)
check("no separate settings gear (rn)",
      "settingsGearBtn" not in main and '"⚙️"' not in main)
check("no Mesh Hub / Studio nav labels",
      "Mesh Hub" not in nav and "PDF Studio" not in nav
      and "Image Studio" not in nav
      and '"Mesh Hub"' not in main)
check("nav in MainActivity", "BottomNav.build" in main)
check("no tab bar inside PDF Tool (v6.07)",
      "BottomNav.build" not in pdf)
check("no tab bar inside Image Tool (v6.07)",
      "BottomNav.build" not in img)
check("nav in Tools hub upar, ek hi",
      "BottomNav.build" in hub
      and hub.count("BottomNav.build") == 1
      and hub.index("root.addView(navHost)")
          < hub.index("root.addView(contentScroll"))
check("PDF Tool title", '"PDF Tool"' in pdf)
check("Image Tool title", '"Image Tool"' in img)
check("Tools hub has PDF + Image options",
      '"PDF Tool"' in hub and '"Image Tool"' in hub
      and "ToolsActivity::class.java" in hub
      and "ImageToolActivity::class.java" in hub)
check("Tools hub in manifest", ".ToolsHubActivity" in manifest)
check("Main Tools opens hub", "ToolsHubActivity::class.java" in main)

# v6.05 inline connect panel: device click -> usi page
# ke andar chhota panel, alag Pair card/page nahi
check("no separate Pair card", "Pair with MacBook" not in main
      and "pairCard" not in main)
check("connect panel inside macCard",
      main.index("macCard.addView(connectPanel)")
      < main.index("col.addView(macCard)"))
check("device tap opens panel", "connectPanelOpen" in main
      and "paintConnectPanel()" in main
      and "Tap MacBook or Windows PC above to connect" in main)
check("panel QR + code + Tap to connect (rn v1.0.9)",
      '"Scan QR code"' in main
      and '"Tap to connect"' in main
      and '"Connect MacBook"' in main
      and '"Connect with code"' in main
      and "pairCodeInput" in main
      and "connectWithCode()" in main
      and "connectTap()" in main)
check("Allow handshake initiator + responder (v6.09)",
      "/api/connect-request" in hubkt
      and "/api/connect-request/status?deviceId=" in hubkt
      and '"platform", "android"' in hubkt
      and "requestConnect" in hubkt
      and "/api/connect-request" in sync
      and "/api/connect-request/status" in sync
      and "showConnectPrompt" in sync
      and '"Allow"' in sync and '"Deny"' in sync
      and "rememberedDevice" in hubkt
      and "applyAllowedPairing" in sync
      and "newPairingToken" in hubkt)
check("Windows panel Connect not Tap (v6.07)",
      'connectBtn.text = if (mac) "Tap to connect"' in main
      and 'else "Connect"' in main)
check("settings tab opens existing settings page",
      '1 -> "settings"' in main
      and "onSettings = { showPage(1) }" in main
      and '"open_settings"' in main
      and '"open_settings"' in hub)
check("PC connect panel same page (v6.06)",
      "Windows PC pairing is not available yet" not in main
      and '"Connect Windows PC"' in main
      and "Hub.savePc" in main
      and "AppState.pcConnected" in main
      and "sendCommandTo" in hubkt)

# Header (rn, 28 Dec 2026): naam bold, conn pill
# uske neeche, tagline header se delete, search
# full width naya naam.
_header = main[main.index("// Header (rn, 28 Dec 2026"):
               main.index("val home = buildHome()")]
check("conn pill below naam, header me tagline nahi",
      _header.index('label("MyDesk Plus by RN", 14.5f')
          < _header.index("connPill = label")
      and "Phone + Computer + PC, One Desk"
          not in _header
      and 'hint = "Search file & settings"' in _header
      and "universalSearchBtn" not in main)
check("heading font padding", "includeFontPadding = true" in main)

# v6.05 Account real device detail + Connected Devices live
check("no Account section in Settings (v6.07)",
      '"Account"' not in main
      and "showAccountDialog" not in main)
check("connected devices live status both",
      "showConnectedDevicesDialog()" in main
      and "AppState.connected" in main
      and "AppState.pcConnected" in main
      and "connectedDevicesText()" in main)

# v6.05 File Transfer (rn correction): toggle NAHI,
# click par storage/file permission Allow prompt
check("no file transfer toggle anywhere",
      "file_transfer" not in main and "file_transfer" not in hubkt
      and "FILE_TRANSFER_OFF" not in main
      and "FILE_TRANSFER_OFF" not in hubkt)
check("file transfer click asks permission",
      "requestFileTransferPermission()" in main
      and "READ_MEDIA_IMAGES" in main
      and "requestPermissions(missing.toTypedArray(), 41)" in main)
check("file transfer all-files allow screen",
      "isExternalStorageManager()" in main
      and "openAllFilesAccessSettings()" in main)

# v6.05 Settings final list + Theme + About + nav hide
check("no Startup/Storage settings rows",
      '"Startup"' not in main and '"Storage"' not in main)
check("theme switch persisted",
      'getBoolean("theme_dark", true)' in
      (SRC / "AppTheme.kt").read_text()
      and "AppTheme.setDark" in main
      and "recreate()" in main)
check("theme applied dashboard/tools/settings",
      "AppTheme.bg(this@" in main
      and "AppTheme.bg(this@" in pdf
      and "AppTheme.bg(this@" in img
      and "AppTheme.bg(this@" in hub
      and "AppTheme.applyWindow(this@" in main)
check("about logo name tagline version updates",
      "showAboutDialog()" in main
      and "R.mipmap.ic_launcher" in main
      and '"Check and Install Updates"' in main
      and '"Check for Updates"' not in main
      and '"Previous Version"' in main
      and "confirmPreviousVersion()" in main)
check("tab bar visible on settings, tab highlighted",
      "tabBarHost?.visibility = chromeVis" in main
      and '1 -> "settings"' in main
      and "paintTabBar()" in main)

check("no Mac screen control entry",
      "Mac screen · tap = control" not in main
      and "macControlFullscreen()" not in main)
check("storage pill with symbol near battery",
      '"💾 Storage —"' in main
      and "macNode.addView(storagePill)" in main)
check("live stats request every 2s",
      "pollCount % 8 == 0" in main
      and "requestTaskManager()" in main)

check("Voice Wake/Wake Phrase rows delete, wake band",
      'settingRow("🎤", "Voice Wake"' not in main
      and '"Wake Phrase"' not in main
      and "private fun wakeEnabled(): Boolean = false"
          in main
      and "wakeMac" not in main)

check("Shutdown/Restart removed both tabs (v6.06)",
      "mac_shutdown" not in main and "mac_restart" not in main
      and '"Shutdown"' not in main
      and '"Restart"' not in main)
check("top symbol controls near device name",
      "topControlRow" in main and "symbolBtn" in main
      and "topControlRow.addView(wifiBtn)" in main
      and "topControlRow.addView(btBtn)" in main)
check("no Live Status section",
      'label("Live status"' not in main
      and "liveTv" not in main)

check("phone cpu/gpu/ram fields sent to Mac",
      '.put("cpu", phoneCpuPercent())' in sync
      and '.put("gpu", -1)' in sync
      and '.put("ram", phoneRamPercent())' in sync
      and "/proc/stat" in sync
      and "ActivityManager.MemoryInfo" in sync)

# Tools: Custom KB only, no slider/percentage, type-only pickers
check("no SeekBar in PDF tool", "SeekBar" not in pdf)
check("no SeekBar in Image tool", "SeekBar" not in img)
check("PDF picker type-only", 'type = "application/pdf"' in pdf)
check("Image picker type-only", 'type = "image/*"' in img)
check("PDF Custom KB box", '"Custom"' in pdf)
check("Image Custom KB box", '"Custom"' in img)

# Preserved features
check("QR pairing preserved", "scanQr()" in main)
check("Allow pairing preserved, QR fallback",
      "Hub.requestConnect" in main
      and "tap Allow" in main)
check("Drop preserved", "showDrop()" in main)
check("clipboard history preserved",
      "clipboardHistoryDialog()" in main)
check("second monitor preserved",
      "macControlFullscreen(secondMonitor = true)" in main)
check("file send preserved", "sendUrisToMac" in main)

# v6.04 updater bug fix: Downloads fixed-name insert gaya,
# cache/updates overwrite + FileProvider installer.
check("updater no Downloads fixed-name insert",
      'put(MediaStore.Downloads.DISPLAY_NAME, "MyDesk-update.apk")'
      not in main)
check("updater cache updates dir",
      'File(cacheDir, "updates")' in main)
check("updater existing file delete before write",
      "if (target.exists()) target.delete()" in main)
check("updater FileProvider installer",
      "FileProvider.getUriForFile" in main
      and "launchInstaller" in main)
check("updater stale Downloads row cleanup",
      "clearStaleDownloadsUpdate" in main)
check("updater Mac download verified before install",
      "verifyUpdateFile(tmp)" in main
      and "downloaded-update.apk" in main)
check("updater install permission gate",
      "canRequestPackageInstalls" in main)

# v6.04 purana design gaya
for bad in ["buildBrowser", "WebView", "activePill",
            "Phone Hub", "Horizontal Mesh", "wifiPill",
            "btPill", "tabBtns"]:
    check(f"old design absent: {bad}", bad not in main)
check("tagline header se delete (Settings/About me hai)",
      "Phone + Computer + PC, One Desk" in main
      and "Phone + Computer + PC, One Desk"
          not in _header)
check("Send Photo opens Camera/Gallery choice (v6.09)",
      '.setTitle("Send Photo")' in main
      and 'arrayOf("Camera", "Gallery")' in main
      and "sendPhotoChoice()" in main)
check("no folder option step in Send Files flow (v6.08)",
      "Entire Folder" not in main
      and "pickFolder" not in main)

# Clipboard Clear + Close TOP header par
_head = main.index('label("Clipboard History"')
_clear = main.index('smallBtn("Clear")')
_close = main.index('smallBtn("Close")')
_list = main.index("addView(ScrollView(this@MainActivity)")
check("clipboard Clear top", _head < _clear < _list)
check("clipboard Close top", _head < _close < _list)

# ---- v6.06 rn changes ----
check("volume speaker icon beside mute (v6.07)",
      main.index("topDynamicHost.addView(muteBtn)")
      < main.index("R.drawable.ic_volume")
      and "🎚️" not in main)
check("bluetooth proper glyph beside wifi (v6.07)",
      "R.drawable.ic_bluetooth" in main)
check("connected always green, selected offline red",
      "AppTheme.greenBg" in main
      and "AppTheme.dangerBg" in main
      and "mac -> RED" in main
      and "!mac -> RED" in main)
check("Theme Connected Devices ke upar (rn)",
      main.index('settingRow("🌙", "Theme"')
          < main.index('settingRow("🔗", "Connected Devices"'))
check("Clipboard paragraph delete, Live Activity label delete",
      "On: clipboard copied on the Mac" not in main
      and '"● Live Activity"' not in main
      and "fun openLiveFile()" in main)
check("settings ends at About, nothing below",
      'label("Other"' not in main
      and 'label("Updates"' not in main
      and 'label("Connection"' not in main
      and 'label("Permissions"' not in main
      and main.index('settingRow("ℹ️", "About"')
      > main.index('settingRow("🌙", "Theme"'))
check("connect panel centred QR/code/tap order",
      main.index('btn("Scan QR code"')
      < main.index('btn("Connect with code")')
      < main.index('btn("Tap to connect"')
      and "Gravity.CENTER_HORIZONTAL" in main)
check("device features disabled until connected",
      "b.isEnabled = connected" in main
      and "isEnabled = enabled" in main
      and "macDisconnectBtn.visibility" in main)
check("QR parse + verify before save (bug fix)",
      "PairPayloadParser.parse(raw)" in main
      and "Hub.pingAt(" in main
      and "QR code does not match" in main
      and "fun pingAt(" in hubkt
      and "pc_ip" in hubkt and "pc_pin" in hubkt)
_qr = main[main.index("private fun applyPairUri"):
           main.index("private fun handleIntent")]
check("QR path never overwrites pairing before verify",
      "Hub.save(this" not in _qr and "Hub.savePc" not in _qr)
check("PC disconnect keeps Mac pairing",
      "disconnectPc()" in main and "clearPcPin" in hubkt)
check("updater fetches from connected Mac",
      '"/update/version"' in hubkt
      and '"/update/MyDesk.apk"' in hubkt
      and "Hub.updateInfo(this)" in main
      and "Hub.downloadUpdate(this)" in main)
check("lock/unlock one toggle both tabs",
      'if (locked) "Unlock" else "Lock"' in main
      and '"mac_lock"' in main and '"mac_unlock"' in main)


# ---- v6.07 rn changes ----
check("QR parallel candidates + platform routing",
      "Hub.pingCandidates" in main
      and 'payload.platform' in main
      and 'val pc = payload.platform == "windows"' in main)
check("remembered pairing auto-connect (v6.09)",
      "discoveryAutoConnectLoop" not in sync
      and "rememberedDevice" in sync
      and "isValidSecret(savedPin)" in sync
      and "ensureSyncLoops()" in sync)
check("save to PC contract",
      "/api/save-to-pc" in hubkt
      and "X-MyDesk-Filename" in hubkt
      and "X-MyDesk-Token" in hubkt
      and 'optBoolean("ok"' in hubkt)
for name, src in [("PDF", pdf), ("Image", img)]:
    check(f"{name} save row Phone|PC|Mac fixed",
          '"📱 Save to Phone"' in src
          and '"🖥️ Save to PC"' in src
          and '"💻 Save to Mac"' in src
          and src.index('"📱 Save to Phone"')
          < src.index('"🖥️ Save to PC"')
          < src.index('"💻 Save to Mac"')
          and "root.addView(saveRow)" in src)
    check(f"{name} Before Size not After",
          '"Before Size ' in src
          and '"After ' not in src
          and '"Original Size ' in src)
    check(f"{name} Custom KB small centred",
          "dp(120)" in src and "Gravity.CENTER" in src)
    check(f"{name} PC not connected toast",
          "Windows PC is not connected" in src)
check("PDF compress below save format",
      pdf.index("col.addView(saveFormatRow)")
      < pdf.index("col.addView(runBtn)"))
check("Image compress below save format",
      img.index('"pdf" to "PDF"')
      < img.index('button("Compress", accent)'))
check("Image aspect presets only, no custom ratio",
      '"Aspect Ratio: Original"' in img
      and '"16:9"' in img and '"9:16"' in img
      and "Custom ratio" not in img)
check("Image crop overlay apply/reset",
      "CropOverlayView" in img
      and '"Apply Crop"' in img
      and '"Reset Crop"' in img
      and "cropBitmap" in img)
check("Image size toggle left of Size",
      img.index("sizeHead.addView(sizeToggle)")
      < img.index('label("Size", 15f'))
check("Image preview fixed-size window + crop (v6.09)",
      "fixedPreviewWindow" in img
      and "dp(320)" in img
      and "FIT_CENTER" in img
      and "FIT_XY" not in img
      and "imageRect()" in img
      and "CropOverlayView" in img)
check("no Voice Wake row, wake hamesha band",
      'settingRow("🎤", "Voice Wake"' not in main
      and "private fun wakeEnabled(): Boolean = false"
          in main)
check("settings close visible + back to previous (v6.09)",
      '"Close settings"' in main
      and "onBackPressed" in main
      and "prevPageIdx" in main
      and "showPage(prevPageIdx)" in main)
check("latency keep-alive + key cache",
      '"Connection", "keep-alive"' in hubkt
      and "explicitKeys" in hubkt)


check("Send Files multi-select picker (v6.07)",
      main.count("EXTRA_ALLOW_MULTIPLE") >= 2
      and "ACTION_OPEN_DOCUMENT" in main)
check("multi send continues + honest summary",
      "failed.add(name)" in main
      and "Sent $sent of ${uris.size}" in main)

# ---- v6.08 rn changes ----
_send_click = main[main.index('smallBtn("Send Files")'):
                   main.index("sendPhotoBtn = smallBtn")]
check("Send Files click = direct multi picker, no dialog",
      "else -> pickFile()" in _send_click
      and "AlertDialog" not in _send_click
      and "setItems" not in _send_click)
for name, src in [("PDF", pdf), ("Image", img)]:
    check(f"{name} save buttons equal w/h aligned (v6.08)",
          "weightSum = 3f" in src
          and "LinearLayout.LayoutParams(0, dp(52), 1f)" in src
          and "minWidth = 0" in src
          and "gravity = Gravity.CENTER_VERTICAL" in src
          and "root.addView(saveRow)" in src)
check("bluetooth full glyph, flexible top row (v6.08)",
      "LinearLayout.LayoutParams(0, -2, 3f)" in main
      and main.count("LinearLayout.LayoutParams(0, dp(44), 1f)") >= 6
      and "cropToPadding = false" in main
      and "adjustViewBounds = true" in main
      and "dp(48), dp(44)" not in main)

# ---- v6.10 rn changes ----
_connect = main[main.index("private fun connectTap()"):
                main.index("private fun saveConnection")]
check("connect never falls back to other device (v6.10)",
      "ConnectTarget.select(" in _connect
      and ".ifEmpty { found }" not in _connect
      and "targetPlatform" in _connect
      and "outcome.platform" in _connect)
check("discovery carries platform/deviceId (v6.10)",
      'optString("platform")' in hubkt
      and "val platform: String" in hubkt
      and "ConnectTarget.normalizePlatform" in hubkt)
check("QR without platform routes to Mac slot (v6.10)",
      'val pc = payload.platform == "windows"' in main)
check("Sleep control removed both tabs (v6.10)",
      '"Sleep"' not in main and "mac_sleep" not in main
      and "🌙" not in main.split("paintSelectedPanel")[1]
          .split("paintMesh")[0])
check("Image Size default Disable (v6.10)",
      "isChecked = false" in img
      and "isChecked = true" not in img)
for name, src in [("PDF", pdf), ("Image", img)]:
    check(f"{name} save buttons carry device symbols (v6.10)",
          '"📱 Save to Phone"' in src
          and '"🖥️ Save to PC"' in src
          and '"💻 Save to Mac"' in src)
check("Extend removed both tabs (Change 25)",
      "Extend Mac" not in main and "Extend PC" not in main)
check("no Lock Phone / Connect Your entry",
      "Lock Phone" not in main
      and "Connect Your" not in main)


# Change 22: Clipboard Send to Mac top par, sirf latest item
_clip = main.split("fun clipboardHistoryDialog")[1].split(
    "fun macControlFullscreen")[0]
check("Clipboard Send to Mac in top header (Change 22)",
      'smallBtn("Send to Mac")' in _clip
      and _clip.index('smallBtn("Send to Mac")')
          < _clip.index('smallBtn("Clear")'))
check("Clipboard no bottom Send to Mac button (Change 22)",
      'setPositiveButton("Send to Mac")' not in _clip)
check("Clipboard send = latest item only (Change 22)",
      "clipboardHistory(this)" in _clip
      and ".firstOrNull()" in _clip
      and "sendClipboardTextToMac(latest)" in _clip)

# Change 24: Disconnect Storage ke neeche, dono device,
# sirf connected par dikhe, asal disconnect chale
check("Mac Disconnect below Storage (Change 24)",
      "macNode.addView(macDisconnectBtn)" in main
      and main.index("macNode.addView(storagePill)")
          < main.index("macNode.addView(macDisconnectBtn)"))
check("PC Disconnect below Storage (Change 24)",
      "pcNode.addView(pcDisconnectBtn)" in main
      and main.index("pcNode.addView(pcStoragePill)")
          < main.index("pcNode.addView(pcDisconnectBtn)"))
check("Disconnect only when connected (Change 24)",
      "if (connected) View.VISIBLE else View.GONE" in main
      and "if (pcConnected) View.VISIBLE else View.GONE" in main)
check("Disconnect calls real disconnect (Change 24)",
      "disconnectButton { disconnect() }" in main
      and "disconnectButton { disconnectPc() }" in main
      and "disconnectBtn" not in main.replace(
          "macDisconnectBtn", "").replace(
          "pcDisconnectBtn", ""))

# Change 25 correction: Extend Mac premium nahi, REMOVE
check("Extend Mac removed, Clipboard stays (Change 25)",
      "Extend Mac" not in main and "Extend PC" not in main
      and 'smallBtn("📋 Clipboard")' in main
      and "macControlFullscreen(secondMonitor = true)"
          in main)


print()
if fails:
    print(f"{len(fails)} FAILED: {fails}")
    sys.exit(1)
print("ALL PASS")
