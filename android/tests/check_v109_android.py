#!/usr/bin/env python3
"""MyDesk Plus Android v1.0.9 feature guards.

Find Phone, Presentation Remote, Phone Camera MJPEG,
Universal Search + Save-to-device, Notes sync,
Screenshot, OCR, hotspot data, browser extension
switches. Source-level checks only — device par asal
test rn ke phone/Mac/PC par hoga.

Run: python3 tests/check_v109_android.py
"""
import pathlib
import sys
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parent.parent
SRC = ROOT / "app/src/main/java/com/rn/twindesk"


def read(name):
    return (SRC / name).read_text()


sync = read("SyncService.kt")
dnd = read("DndSync.kt")
aivoice = read("AiVoice.kt")
remote = read("RemoteToolsActivity.kt")
camera = read("CameraStream.kt")
search = read("UniversalSearch.kt")
notes = read("NotesSync.kt")
shot = read("ScreenshotSend.kt")
browser = read("BrowserSection.kt")
hub = read("Hub.kt")
main = read("MainActivity.kt")
tools = read("ToolsHubActivity.kt")
pdftool = read("ToolsActivity.kt")
imgtool = read("ImageToolActivity.kt")
bottomnav = read("BottomNav.kt")
manifest = (ROOT / "app/src/main/AndroidManifest.xml").read_text()
gradle = (ROOT / "app/build.gradle").read_text()

fails = []


def check(name, cond):
    print(("PASS " if cond else "FAIL ") + name)
    if not cond:
        fails.append(name)


# Version nahi badla
check("versionName 1.0.13", "versionName '1.0.13'" in gradle)

# Manifest XML valid + permissions/classes
ET.parse(ROOT / "app/src/main/AndroidManifest.xml")
check("manifest CAMERA permission",
      "android.permission.CAMERA" in manifest)
check("manifest FGS camera permission",
      "FOREGROUND_SERVICE_CAMERA" in manifest)
check("manifest RemoteToolsActivity",
      ".RemoteToolsActivity" in manifest)
check("manifest ScreenshotService mediaProjection",
      ".ScreenshotService" in manifest
      and "mediaProjection" in manifest)
check("SyncService type camera",
      "dataSync|microphone|camera" in manifest)

# 1. Find Phone
check("find_phone command", '"find_phone" -> startFindPhone()' in sync)
check("find_phone alarm volume max",
      "STREAM_ALARM" in sync
      and "getStreamMaxVolume" in sync)
check("find_phone auto-stop 60s",
      "findPhoneStopRunnable" in sync and "60_000L" in sync)
check("find_phone stop button+tap",
      '"Stop", stopIntent' in sync
      and "setContentIntent(stopIntent)" in sync)
check("find_phone PC dispatch",
      "DesktopCommandDispatch" in main)

# 2. Presentation remote
for cmd in ("next", "previous", "start", "stop"):
    check(f"presentation {cmd}",
          f'sendPresentation("{cmd}"' in remote)
check("presentation action name",
      '"presentation_$command"' in remote)
check("presentation only connected",
      "connectedDesktops()" in remote
      and "notConnectedText" in remote)

# 3. Phone camera MJPEG
check("camera endpoint path", '"/camera.mjpeg"' in camera)
check("camera served on hub port", "CameraStream.PATH" in sync
      and "serveMjpeg" in sync)
check("camera token/IP auth", "givenToken == CameraStream.token" in sync)
check("camera not virtual camera text",
      "does not " in remote
      and "system virtual camera" in remote)
check("camera stop option", "Stop camera" in remote
      and "camera_stop" in sync)
check("camera notify desktop", '"camera_webcam"' in remote)

# 4. Browser extensions alag switch
check("uBlock own switch default on",
      '"ublock_origin"' in browser
      and "browser_ext_on_ublock_origin" in browser)
check("Adaptive Tab Color own switch",
      '"adaptive_tab_color"' in browser
      and "browser_ext_on_adaptive_tab_color" in browser)
check("Adaptive theme-color fetch",
      "theme-color" in browser and "fetchTabThemeColor" in browser)
check("Muse own switch enabled",
      '"claude_in_chrome"' in browser
      and "canTurnOn = false" not in browser)
check("adblock needs both switches",
      "adBlockPluginOn() && ublockOn()" in browser)

# 5. Universal Search + save copy
check("search request contract",
      '"file_search_request"' in search
      or '"file_search_request"' in remote)
check("search results contract",
      '"file_search_results"' in search)
check("search phone local", "fun searchPhone" in search)
check("search device+folder",
      "deviceName" in search and "folder" in remote)
check("search disconnected clear",
      "not connected — not searched" in remote)
check("send to device options (rn naya)",
      '"Send File"' in remote and "saveCopy" in search
      and "SendDestinations.forSource(" in remote)
check("copy relay contract",
      '"file_search_send"' in search
      and '"file_search_copy"' in search)
check("copy progress", "copyProgress" in search)

# 6. Hotspot data asal, fake nahi
check("hotspot TrafficStats", "TrafficStats.getMobileRxBytes" in sync)
check("hotspot NetworkStats today",
      "querySummaryForDevice" in sync
      and "dataUsedTodayBytes" in sync)
check("hotspot speed delta", "downloadSpeedBps" in sync
      and "uploadSpeedBps" in sync)
check("hotspot report to PC", "reportDeviceToPc" in hub
      and "reportDeviceToPc" in sync)

# 7. Notes sync local only
check("notes upsert/delete/list/request",
      all(x in notes for x in
          ('"note_upsert"', '"note_delete"',
           '"notes_list"', '"notes_request"')))
check("notes redesign: no paragraph, sync logo + cards",
      "Notes sync between this phone" not in remote
      and "ic_sync" in remote
      and "noteDateLabel" in remote)
check("notes merge last-write-wins",
      "incoming.updatedAt > all[idx].updatedAt" in notes)

# 8. Screenshot
check("screenshot MediaProjection permission text",
      "MediaProjection" in remote
      and "createScreenCaptureIntent" in remote)
check("screenshot send Mac/PC",
      "uploadDetailed" in shot and "saveToPcFile" in shot)
check("screenshot progress", "ScreenshotSend" in shot)

# 9. OCR copy -> note
check("OCR ML Kit dep",
      "com.google.mlkit:text-recognition" in gradle)
check("OCR on-device", "TextRecognition.getClient" in remote)
check("OCR copy saves note",
      "copyOcrText" in remote and "NotesSync.upsert" in remote)

# 10. QR banana + scan, link MyDesk Browser me
check("QR ZXing dep", "com.google.zxing:core" in gradle)
check("QR make", "QRCodeWriter" in remote)
check("QR scan camera", "GmsBarcodeScanning" in remote)
check("QR link opens in MyDesk Browser",
      'offerBrowserTab("phone", link)' in remote
      and "Open link in MyDesk Browser" in remote)
check("QR phone tab no desktop ack",
      'source == "phone"' in main)

# Tools cards (rn, 28 Dec 2026: Devices/Files/AI/
# Social tab delete, sirf Tools category bachi)
for title in ("Notes", "OCR — Photo & PDF to Text",
              "PDF Tool", "Image Tool"):
    check(f"Tools card {title}", title in tools)
for title in ("Presentation Remote", "Phone Camera",
              "Screenshot", "Voice Control", "AI Chat",
              "Find Phone", "Hotspot Data"):
    check(f"deleted card absent {title}",
          f'"{title}"' not in tools)

# 11. DND sync teeno device + permission fallback
check("DND policy access check",
      "isNotificationPolicyAccessGranted" in dnd)
check("DND setInterruptionFilter priority/all",
      "INTERRUPTION_FILTER_PRIORITY" in dnd
      and "INTERRUPTION_FILTER_ALL" in dnd)
check("DND broadcast Mac+PC dnd_state",
      '"dnd_state"' in dnd and "hasValidPin" in dnd
      and "hasValidPcPin" in dnd)
check("DND remote apply + result",
      "applyFromRemote" in dnd and '"dnd_result"' in dnd)
check("DND fallback silent channel, no fake success",
      "SILENT_CHANNEL_ID" in dnd
      and "setSound(null, null)" in dnd
      and "DND is still OFF" in dnd)
check("DND system change receiver+listener+report",
      "ACTION_INTERRUPTION_FILTER_CHANGED" in sync
      and "onInterruptionFilterChanged" in read("NotifListener.kt")
      and "addToReport" in sync)
check("DND settings switch + permission settings",
      "Do Not Disturb" in main
      and "ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS" in main)
check("manifest DND policy permission",
      "ACCESS_NOTIFICATION_POLICY" in manifest)

# 12. Privacy: voice offline, extension off gate
check("voice no online retry",
      "listen(preferOffline = false)" not in aivoice
      and "EXTRA_PREFER_OFFLINE" in aivoice
      and "createOnDeviceSpeechRecognizer" in aivoice)
check("DeepSeek off gates page read/insert",
      browser.count("if (!deepSeekOn())") >= 3)
check("AI third-party cookies off",
      "setAcceptThirdPartyCookies(this, false)" in aivoice
      and "setAcceptThirdPartyCookies(view, true)" not in browser)


# 13. Main tab bar (rn, 28 Dec 2026): sirf
# Dashboard, Tools, Settings ek bar mein search
# bar ke seedha neeche. Browser, AI, Devices,
# Social, Files tab permanently delete.
tab_keys = ("dashboard", "tools", "settings")
tab_names = ("Dashboard", "Tools", "Settings")
positions = [bottomnav.index(f'"{k}" to "{n}"')
             for k, n in zip(tab_keys, tab_names)]
check("main tab bar 3 tabs order",
      positions == sorted(positions)
      and len(set(positions)) == 3)
for dead in ("browser", "ai", "devices", "social",
             "files"):
    check(f"deleted tab absent {dead}",
          f'"{dead}" to "' not in bottomnav
          and f'"{dead}" ->' not in tools)
check("categories sirf tools",
      'val CATEGORIES = listOf("tools")' in bottomnav)
check("teen tab+search ek bar",
      "orientation = LinearLayout.HORIZONTAL" in bottomnav
      and "weights[key] ?: 1f" in bottomnav
      and "searchView" in bottomnav
      and "setPadding(dp(16), dp(6), dp(16), dp(8))"
          in bottomnav
      and "HorizontalScrollView" not in bottomnav)
check("active tab saaf dikhe",
      "val selected = key == active" in bottomnav
      and '"#4F6BFF"' in bottomnav
      and "DEFAULT_BOLD" in bottomnav)
check("no inner category tab row in hub",
      "tabRow" not in tools and "tabBtns" not in tools)
check("hub category main tab se aati hai",
      'getStringExtra("category")' in tools
      and "BottomNav.CATEGORIES" in tools
      and "showCategory(key)" in tools)
check("main Tools tab hub kholta hai",
      "else -> openCategory(key)" in main
      and '.putExtra("category", key)' in main)
check("hub tab bar dashboard/settings, browser nahi",
      '"dashboard" -> goDashboard()' in tools
      and '"settings" -> goMain("open_settings")' in tools
      and "open_browser" not in tools)
check("tab+search ek bar (Main)",
      "searchRow" not in main
      and "searchBoxView) { key ->" in main
      and main.index("header.addView(tabBarHost)")
          < main.index("root.addView(header)"))
check("tab bar Tools screen ke upar, bottom duplicate nahi",
      tools.index("root.addView(navHost)")
          < tools.index("root.addView(contentScroll")
      and tools.count("BottomNav.build") == 1)
check("browser par header+tab bar hide rule waisa hi",
      "val chromeVis = if (target == 2) View.GONE" in main
      and "headerView?.visibility = chromeVis" in main
      and "tabBarHost?.visibility = chromeVis" in main)
check("received tab se Browser phir bhi khule",
      "drainBrowserTabs()" in main
      and "openReceivedTab" in main)
# Swipe se window/tab change band (rn, 28 Dec 2026)
check("swipe-nav delete Main+Tools",
      "override fun dispatchTouchEvent" not in main
      and "override fun dispatchTouchEvent" not in tools
      and "swipeFired" not in main
      and "swipeFired" not in tools)
# Tools category ke card sirf ek baar
for title in ("OCR — Photo & PDF to Text",
              "Notes", "PDF Tool", "Image Tool"):
    check(f"tools card {title} once",
          tools.count(f'"{title}"') == 1)
check("Voice Control entry kahin nahi",
      '"Voice Control"' not in tools
      and "Voice control —" not in browser
      and "onVoice" not in browser
      and "onVoice" not in main)
check("no duplicate AI row in header",
      "aiVoiceRow" not in main)

# 14. Save rule: disconnected gayab, Phone hamesha
for name, src in (("PDF", pdftool), ("Image", imgtool)):
    check(f"{name} save phone always",
          "savePhoneBtn.visibility = View.VISIBLE" in src)
    check(f"{name} save PC only connected",
          "if (AppState.pcConnected) View.VISIBLE" in src
          and "savePcBtn.visibility" in src)
    check(f"{name} save Mac only connected",
          "if (AppState.connected) View.VISIBLE" in src
          and "saveMacBtn.visibility" in src)
    check(f"{name} save repaint on connection change",
          "AppState.addListener(saveConnListener)" in src
          and "AppState.removeListener(saveConnListener)"
          in src)
check("Universal Search send connected only",
      "SendDestinations.forSource(" in remote
      and "AppState.pcConnected" in remote)
check("Shelf send connected only",
      "if (mac) View.VISIBLE else View.GONE" in main
      and "if (pc) View.VISIBLE else View.GONE" in main)
check("clipboard Send to Mac connected only",
      "if (AppState.connected) headerBtns.addView(" in main)

# 15. Header + search (rn, 28 Dec 2026, approved
# preview): logo left, bold naam, neeche conn pill,
# top-right Encrypted pill, full-width
# "Search file & settings", round button delete,
# tagline header se delete.
_header = main[main.index("// Header (rn, 28 Dec 2026"):
               main.index("val home = buildHome()")]
check("header order logo<naam<conn<encrypted<search<tab",
      _header.index("headerLogo = ImageView")
          < _header.index('label("MyDesk Plus by RN", 14.5f')
          < _header.index("connPill = label")
          < _header.index("val encryptedPill = label(")
          < _header.index('hint = "Search file & settings"')
          < _header.index("header.addView(tabBarHost)"))
check("tagline header me nahi",
      "Phone + Computer + PC, One Desk" not in _header)
check("search bar ke andar, hint naya naam",
      'hint = "Search file & settings"' in main
      and 'contentDescription = "Search file & settings"'
          in main
      and "searchRow" not in _header)
check("round search button delete",
      "universalSearchBtn" not in main
      and "\\uD83D\\uDD0D" not in main)
check("main search results isi window mein",
      "openUniversalSearch" in main
      and "searchPanelView" in main
      and "paintInlineSearch()" in main
      and "runInlineSearch(q)" in main)
check("results screen title+hint naya naam, live box",
      'label("Search file & settings", 26f' in remote
      and 'hint = "Search file & settings"' in remote
      and "onSearchTextChanged(" in remote
      and "LiveSearch.DEBOUNCE_MS" in remote)
check("live typing header me waisi hi",
      "universalSearchBox.addTextChangedListener" in main
      and "openUniversalSearchLive(q)" in main)
check("encrypted plain top-right, pill nahi",
      "9.5f, GREEN, true" in main
      and "topRow.addView(encryptedPill)" in main
      and "End-to-End Encrypted" in _header)
check("search ek hi, duplicate nahi",
      main.count('hint = "Search file & settings"') == 1
      and 'hint = "Universal Search"' not in main
      and 'hint = "Universal Search"' not in remote)
check("browser par header+bar hide",
      "headerView?.visibility = chromeVis" in main
      and "tabBarHost?.visibility = chromeVis" in main)
# Settings badlav (rn, 28 Dec 2026)
check("Theme Connected Devices ke upar",
      main.index('settingRow("🌙", "Theme"')
          < main.index('settingRow("🔗", "Connected Devices"')
      and "reopen_settings" in main)
check("Clipboard paragraph delete, row+switch bacha",
      "On: clipboard copied on the Mac" not in main
      and 'settingRow("📋", "Clipboard · Auto Sync"'
          in main
      and "clipboardHistoryDialog()" in main)
check("Voice Wake/Wake Phrase rows delete",
      'settingRow("🎤", "Voice Wake"' not in main
      and '"Wake Phrase"' not in main
      and "private fun wakeEnabled(): Boolean = false"
          in main)
check("wake pref band + service listener rukta hai",
      "WakePhrase.PREF_ENABLED, false" in main
      and "WakePhrase.PREF_ENABLED, false" in sync
      and "wakeListener?.stop()" in sync
      and "setWakeListening(false)" in sync)
# Status box: label delete, file naam+source/
# destination, tap par file khule (rn)
check("Live Activity label delete",
      '"● Live Activity"' not in main
      and 'contentDescription = "Live Activity"'
          not in main
      and "liveBarTitleTv" not in main)
check("received file naam+source, tap khule",
      "(received from $sourceName)" in sync
      and "setLiveFileStatus(" in sync
      and "fun openLiveFile()" in main
      and "FLAG_GRANT_READ_URI_PERMISSION" in main)
check("sent file naam+destination (storage+shelf)",
      "(sent to ${destName(dest)})" in sync
      and '(sent to ${destName("mac")})' in sync
      and "(sent to $destName)" in main)
check("preview status file nahi banta",
      "Preview sent to" in sync)

# 16. Temp/Save: notch-right ek hi chhota switch,
# active green; purana settings-row design nahi (rn)
check("Temp/Save ek hi switch notch-right",
      browser.count("modeSwitchBtn = Button") == 1
      and "topRow.addView(modeSwitchBtn)" in browser
      and "setTempMode(!isTempMode())" in browser)
check("Temp/Save active mode green",
      'btn.text = if (temp) "Temp" else "Save"'
          in browser
      and '"#16A34A"' in browser
      and "paintModeSwitch" in browser)
# Temp/Save sirf Browser khula ho tab dikhe (rn):
# band hote hi GONE, khulte hi VISIBLE, repaint/
# rebuild bahar use wapas nahi la sakta, aur
# BrowserSection ke bahar koi Temp switch nahi.
check("Temp/Save browserOpen gate",
      "private var browserOpen = false" in browser
      and "btn.visibility = if (browserOpen) View.VISIBLE"
          in browser)
check("Temp/Save band hote hi GONE",
      "browserOpen = false" in browser
      and "modeSwitchBtn?.visibility = View.GONE"
          in browser)
check("Temp/Save khulte hi VISIBLE",
      "browserOpen = true" in browser
      and browser.index("browserOpen = true")
          < browser.index("paintModeSwitch()",
              browser.index("fun onBrowserOpened")))
check("Temp/Save bante hi gate se band",
      "visibility = if (browserOpen) View.VISIBLE"
          in browser)
others = [f for f in SRC.glob("*.kt")
          if f.name != "BrowserSection.kt"]
check("Temp switch Browser ke bahar kahin nahi",
      all('"Temp"' not in f.read_text()
          and "modeSwitch" not in f.read_text()
          for f in others))
check("purana Temp/Save design kahin nahi",
      'row("Temp / Save"' not in browser
      and "paintModeButtons" not in browser
      and "tempBtn" not in browser
      and "saveBtn" not in browser)

# 17. Header size (rn, 28 Dec 2026 preview):
# logo 40dp, naam 16sp bold ellipsize, conn pill
# naam ke neeche, side padding 16dp.
check("header padding 16dp side",
      "setPadding(dp(16), dp(8), dp(16), dp(2))" in main)
check("header logo 34dp",
      "LinearLayout.LayoutParams(dp(34), dp(34))" in main)
check("naam bold 14.5sp, kata nahi ellipsize",
      'label("MyDesk Plus by RN", 14.5f, INK, true)' in main
      and "TruncateAt.END" in main)
check("conn plain naam ke neeche",
      main.index('label("MyDesk Plus by RN", 14.5f')
          < main.index("connPill = label")
      and "● Mac offline · PC offline" in main)

print()
if fails:
    print(f"{len(fails)} FAIL: {fails}")
    sys.exit(1)
print("All v1.0.9 Android checks pass")
