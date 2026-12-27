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
manifest = (ROOT / "app/src/main/AndroidManifest.xml").read_text()
gradle = (ROOT / "app/build.gradle").read_text()

fails = []


def check(name, cond):
    print(("PASS " if cond else "FAIL ") + name)
    if not cond:
        fails.append(name)


# Version nahi badla
check("versionName 1.0.9", "versionName '1.0.9'" in gradle)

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
check("save to device options",
      '"Save to "' in remote and "saveCopy" in search)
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
              "Universal Search", "Notes", "Screenshot",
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

print()
if fails:
    print(f"{len(fails)} FAIL: {fails}")
    sys.exit(1)
print("All v1.0.9 Android checks pass")
