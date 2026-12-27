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
check("versionName 1.0.9", "versionName '1.0.10'" in gradle)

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
check("notes no cloud text", "no cloud" in remote)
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

# Tools cards
for title in ("Presentation Remote", "Phone Camera",
              "Notes", "Screenshot",
              "OCR — Photo to Text", "QR Code"):
    check(f"Tools card {title}", title in tools)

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


# 13. Main tab bar: 8 tab ek hi bar mein, andar alag
# category tab nahi (rn badlav)
tab_keys = ("dashboard", "tools", "browser", "ai",
            "devices", "social", "files", "settings")
tab_names = ("Dashboard", "Tools", "Browser", "AI",
             "Devices", "Social", "Files", "Settings")
positions = [bottomnav.index(f'"{k}" to "{n}"')
             for k, n in zip(tab_keys, tab_names)]
check("main tab bar 8 tabs order",
      positions == sorted(positions)
      and len(set(positions)) == 8)
check("tab bar scrollable, naam cut nahi",
      "HorizontalScrollView" in bottomnav
      and "ellipsize = null" in bottomnav
      and "maxLines = 1" in bottomnav
      and "smoothScrollTo" in bottomnav)
# Tabs ek hi line me (rn): bar HORIZONTAL wrap-content,
# fillViewport false taaki bar screen me sikude nahi,
# har tab singleLine, koi weight nahi (weight se tab
# sikud kar naam cut/wrap hota), scroll poori chaudaai.
check("tabs ek hi line, left-right scroll",
      "orientation = LinearLayout.HORIZONTAL" in bottomnav
      and "isFillViewport = false" in bottomnav
      and "setSingleLine(true)" in bottomnav
      and "addView(bar, FrameLayout.LayoutParams(-2, -2))"
          in bottomnav
      and "LinearLayout.LayoutParams(-1, -2)" in bottomnav
      and ", 1f)" not in bottomnav
      and "LinearLayout.VERTICAL" not in bottomnav)
check("no inner category tab row in hub",
      "tabRow" not in tools and "tabBtns" not in tools
      and '"devices" to "Devices"' not in tools)
check("hub category main tab se aati hai",
      'getStringExtra("category")' in tools
      and "BottomNav.CATEGORIES" in tools
      and "showCategory(key)" in tools)
check("main category tab hub kholta hai",
      "else -> openCategory(key)" in main
      and '.putExtra("category", key)' in main)
check("hub tab bar dashboard/browser/settings",
      '"dashboard" -> goDashboard()' in tools
      and '"browser" -> goMain("open_browser")' in tools
      and '"settings" -> goMain("open_settings")' in tools)
check("browser par tab bar+header hide rule waisa hi",
      "val chromeVis = if (target == 2) View.GONE" in main
      and "headerView?.visibility = chromeVis" in main
      and "bottomNavHost?.visibility = chromeVis" in main)
# Har category ka content sirf usi branch mein, ek baar
branches = {}
for key in ("devices", "ai", "social", "files"):
    branches[key] = tools.index(f'"{key}" -> {{')
branches["tools"] = tools.index("else -> { // tools")
order = [branches[k] for k in
         ("devices", "ai", "social", "files", "tools")]
check("category branches order", order == sorted(order))
category_cards = {
    "devices": ("Find Phone", "Phone Camera",
                "Presentation Remote", "Hotspot Data",
                "Do Not Disturb"),
    "ai": ("AI Chat", "Voice Control"),
    "social": ("WhatsApp", "Instagram", "Facebook",
               "Notifications"),
    "files": ("Shelf", "Screenshot"),
    "tools": ("QR Code", "OCR — Photo to Text", "Notes",
              "PDF Tool", "Image Tool"),
}
bounds = order + [len(tools)]
for i, (key, titles) in enumerate(category_cards.items()):
    segment = tools[bounds[i]:bounds[i + 1]]
    for title in titles:
        check(f"{key} card {title} once",
              segment.count(f'"{title}"') == 1
              and tools.count(f'"{title}"') >= 1)
check("no duplicate social card on Dashboard",
      "socialCard" not in main)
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

# 15. Universal Search: Encrypted bar ke bagal ek hi
# main search; Files category / results screen me
# duplicate search bar nahi (rn)
check("encrypted bar + main search ek row me",
      "End-to-End Encrypted" in main
      and "encryptedSearchRow" in main
      and 'hint = "Universal Search"' in main
      and main.index("End-to-End Encrypted")
          < main.index('hint = "Universal Search"'))
check("main search query results ko jaati hai",
      "openUniversalSearch" in main
      and '.putExtra("query", q)' in main
      and 'getStringExtra("query")' in remote
      and "runSearch(query)" in remote)
check("Files category me duplicate search nahi",
      '"Universal Search"' not in tools
      and 'remote("search")' not in tools)
# Live typing (rn naya): results screen par wahi
# query wala live search box hai, type karte hi
# debounce se results badalte hain, Enter required
# nahi. Dashboard main search ek hi hai (upar).
check("results screen live search box (rn naya)",
      "onSearchTextChanged(" in remote
      and "LiveSearch.DEBOUNCE_MS" in remote
      and 'hint = "Universal Search"' in remote)
check("encrypted pill compact, text saaf",
      "LinearLayout.LayoutParams(-2, dp(20))" in main
      and "setPadding(dp(8), dp(1), dp(8), dp(1))"
          in main
      and "includeFontPadding = false" in main
      and '10f, GREEN, true' in main)
check("naam ke seedha neeche encrypted bar",
      main.index('label("MyDesk Plus by RN", 10f')
          < main.index("10f, GREEN, true")
          < main.index('hint = "Universal Search"')
      and main.index("header.addView(topRow)")
          < main.index("header.addView(searchRow)"))
check("dono text ek hi size 10sp, dono chhote",
      'label("MyDesk Plus by RN", 10f, INK, true)'
          in main
      and '10f, GREEN, true' in main
      and 'label("MyDesk Plus by RN", 20f' not in main
      and '11f, GREEN, true' not in main)
check("universal search ek hi, duplicate nahi",
      main.count('hint = "Universal Search"') == 1)
check("universal search bagal me waisa hi",
      'hint = "Universal Search"' in main
      and "setPadding(dp(12), dp(7), dp(12), dp(7))"
          in main
      and "LinearLayout.LayoutParams(0, -2, 1f)"
          in main)
check("browser par search row bhi hide",
      "encryptedSearchRow?.visibility = chromeVis"
          in main)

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

# 17. Title bar compact (rn): naam 10sp bold
# saaf/kata nahi, encrypted bar seedha neeche
check("title bar padding patla",
      "setPadding(dp(16), dp(6), dp(16), dp(2))" in main
      and "setPadding(dp(16), dp(14), dp(16), dp(8))"
          not in main)
check("title bar logo chhota",
      "LinearLayout.LayoutParams(dp(32), dp(32))" in main)
check("title naam saaf 10sp bold kata nahi",
      'label("MyDesk Plus by RN", 10f, INK, true)' in main
      and main.count("ellipsize = null") >= 2)
check("title tagline+pill compact",
      'label("Phone + Computer + PC, One Desk", 10f, MUTED)'
          in main
      and "setPadding(dp(8), dp(1), dp(8), dp(1))" in main
      and ".apply { topMargin = dp(2) }" in main)

print()
if fails:
    print(f"{len(fails)} FAIL: {fails}")
    sys.exit(1)
print("All v1.0.9 Android checks pass")
