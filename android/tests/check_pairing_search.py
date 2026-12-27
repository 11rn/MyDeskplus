#!/usr/bin/env python3
"""MyDesk Plus Android guards (rn v1.0.9, 27 Dec 2026):
pairing code entry + QR slot routing, category
windows not blank, shortcuts under device, Live
Activity bar expand/shrink, E2E pill layout,
Universal Search live typing + Settings results +
Send destinations + Find/reveal.

Source-level checks only — asal device test rn ke
phone/Mac/PC par hoga.
Run: python3 tests/check_pairing_search.py
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
SRC = ROOT / "app/src/main/java/com/rn/twindesk"


def read(name):
    return (SRC / name).read_text()


main = read("MainActivity.kt")
hub = read("Hub.kt")
tools = read("ToolsHubActivity.kt")
bottomnav = read("BottomNav.kt")
remote = read("RemoteToolsActivity.kt")
search = read("UniversalSearch.kt")
live = read("UniversalSearchLive.kt")
pairing = read("PairingCode.kt")
livebar = read("LiveActivityBar.kt")
sync = read("SyncService.kt")
aivoice = read("AiVoice.kt")
wake = read("WakePhrase.kt")
appstate = read("AppState.kt")
manifest = (ROOT / "app/src/main/AndroidManifest.xml").read_text()
gradle = (ROOT / "app/build.gradle").read_text()

fails = []


def check(name, cond):
    print(("PASS " if cond else "FAIL ") + name)
    if not cond:
        fails.append(name)


def segment(src, start, end=None):
    i = src.index(start)
    j = src.index(end, i) if end else len(src)
    return src[i:j]


check("versionName 1.0.10",
      "versionName '1.0.10'" in gradle)

# ---- 1. Pairing code entry in connect panel ----
panel = segment(main, "connectActions = LinearLayout",
                "macCard.addView(connectPanel)")
check("panel order Scan QR < code < Connect with code < Tap",
      panel.index('btn("Scan QR code")')
      < panel.index("pairCodeInput = EditText")
      < panel.index('btn("Connect with code")')
      < panel.index('btn("Tap to connect"'))
check("code entry numeric, 123-456 accepted shape",
      "hint = \"6-digit pairing code\"" in panel
      and "InputType.TYPE_CLASS_NUMBER" in panel
      and '"0123456789- "' in panel
      and "LengthFilter(7)" in panel)
code_fn = segment(main, "private fun connectWithCode()",
                  "private fun saveConnection")
check("code normalized before any send",
      "PairingCode.normalize(" in code_fn
      and "Enter the 6-digit pairing code shown" in code_fn)
check("candidates only via ConnectTarget guard",
      "PairingCode.candidatesForCode(" in code_fn
      and "ConnectTarget.select(" in pairing)
check("saved-IP fallback same slot only",
      "savedIp == otherIp" in pairing
      and "identifiedAsOther" in pairing)
check("ping verify before saveConnection",
      code_fn.index("Hub.pingCandidates(")
      < code_fn.index("saveConnection(pc, hit.first, code"))
check("wrong code clear error, nothing changed",
      "That pairing code does not" in code_fn
      and "Nothing" in code_fn
      and "was changed." in code_fn)
check("no device clear error",
      "found on" in code_fn and "this Wi-Fi" in code_fn)
check("code not sent to other device message",
      "not sent to any other" in code_fn)
check("busy guard + slot change clears code",
      "pairCodeBusy" in main
      and "pairCodeSlot != selectedDevice" in main)
check("connect sub mentions QR + code",
      main.count("enter the 6-digit pairing") >= 2)
check("QR errors mention code option",
      "enter its 6-digit pairing code" in main
      or "enter its pairing code" in main)

# ---- 2. QR slot routing (desktop new payload) ----
qr_fn = segment(main, "private fun applyPairUri",
                "private fun handleIntent")
check("QR slot from QR platform, not selected slot",
      "PairingCode.qrSlotIsPc(payload.platform)" in qr_fn
      and "selectedDevice = if (pc)" in qr_fn)
check("QR discovery fallback excludes other platform",
      "it.platform == wanted" in qr_fn
      and "it.ip != otherIp" in qr_fn)
check("QR save only after ping hit",
      qr_fn.index("Hub.pingCandidates(")
      < qr_fn.index("saveConnection(pc, hitIp"))

# ---- 3. Category windows not blank ----
check("hub in manifest", ".ToolsHubActivity" in manifest)
check("categories list", all(
    f'"{k}"' in bottomnav
    for k in ("devices", "ai", "social", "files", "tools")))
check("hub defaults to tools, intent category used",
      'getStringExtra("category")' in tools
      and "BottomNav.CATEGORIES" in tools
      and 'private var category = "tools"' in tools)
check("showCategory called in onCreate before setContentView",
      tools.index("showCategory(category)")
      < tools.index("setContentView(root)"))
branches = {}
for key in ("devices", "ai", "social", "files"):
    branches[key] = tools.index(f'"{key}" -> {{')
branches["tools"] = tools.index("else -> { // tools")
order = [branches[k] for k in
         ("devices", "ai", "social", "files", "tools")]
bounds = order + [len(tools)]
for i, key in enumerate(
        ("devices", "ai", "social", "files", "tools")):
    seg = tools[bounds[i]:bounds[i + 1]]
    check(f"category {key} adds >=2 cards (not blank)",
          seg.count("content.addView(toolCard(") >= 2)
check("category content full width, no collapse",
      "FrameLayout.LayoutParams(-1, -2)" in tools
      and "content = LinearLayout" in tools)
check("slide animation ends at translation 0",
      "withEndAction" in tools
      and "contentScroll.translationX = 0f" in tools)
check("category content never GONE",
      "content.visibility = View.GONE" not in tools)

# ---- 4. Shortcuts under device ----
check("controls row Lock/Mute/Volume",
      '"Unlock"' in main and '"Lock"' in main
      and '"Mute"' in main
      and 'contentDescription = "Volume"' in main
      and "topDynamicHost.addView(lockBtn)" in main
      and "topDynamicHost.addView(muteBtn)" in main)
check("Wi-Fi + Bluetooth shortcuts in controls row",
      "topControlRow.addView(wifiBtn)" in main
      and "topControlRow.addView(btBtn)" in main)
check("Send Files + Send Photo shortcuts",
      '"📁 Send Files"' in main
      and '"📷 Send Photo"' in main
      and "sendRow = row(sendFilesBtn, sendPhotoBtn" in main)
check("Clipboard shortcut under device",
      'smallBtn("📋 Clipboard")' in main
      and "primaryHost.addView(b," in main)
check("shortcuts enabled only when connected",
      "b.isEnabled = connected" in main
      and "isEnabled = en" in main
      and "macWifiBtn?.apply" in main)

# ---- 5. Live Activity bar ----
check("live bar built above tab bar",
      main.index("liveBarView = liveBar")
      < main.index("bottomNavHost = LinearLayout"))
check("live bar shows real liveStatus",
      "AppState.liveStatus" in main
      and '"● Live Activity"' in main
      and "paintLiveActivity()" in main)
check("paintLiveActivity driven by refreshUi poll",
      segment(main, "private fun refreshUi()")
      .count("paintLiveActivity()") >= 1)
check("big activity expands, then original size",
      "EXPANDED_HEIGHT_DP" in livebar
      and "COMPACT_HEIGHT_DP" in livebar
      and "EXPAND_MS" in livebar
      and "HOLD_STALE_MS" in livebar
      and "ValueAnimator" in main)
check("live bar hides on Browser, returns after",
      "liveBarView?.visibility = chromeVis" in main)

# ---- 6. E2E pill layout (phone approved spec) ----
# Phone par E2E pill 'MyDesk Plus by RN' ke bagal
# upar wali line me NAHI hai; title ke seedha neeche
# wali row me hai, dono 10sp. Desktop wala upar-bagal
# rule phone par nahi toda gaya.
check("E2E pill below title line on phone",
      main.index('label("MyDesk Plus by RN", 10f')
      < main.index(r'"\uD83D\uDD12 End-to-End Encrypted"')
      < main.index('hint = "Universal Search"'))
check("E2E + title same size 10sp",
      'label("MyDesk Plus by RN", 10f, INK, true)' in main
      and "10f, GREEN, true" in main)
check("E2E pill not cut (wrap width, one line)",
      "LinearLayout.LayoutParams(-2, dp(20))" in main
      and "ellipsize = null" in main)

# ---- 7. Universal Search live typing ----
check("header typing debounce opens live results",
      "universalSearchBox.addTextChangedListener" in main
      and "LiveSearch.DEBOUNCE_MS" in main
      and "openUniversalSearchLive(q)" in main)
check("results box live typing, Enter not required",
      "addTextChangedListener" in remote
      and "onSearchTextChanged(" in remote
      and "LiveSearch.DEBOUNCE_MS" in remote)
check("stale guard phone + desktop replies",
      "LiveSearch.isStale(requestId" in remote
      and "seq != searchSeq" in remote
      and "Stale search results ignored" in search
      and "query mismatch" in search)
check("scope phone + connected Mac/PC only",
      "fun connectedDesktops()" in remote
      and 'if (AppState.connected) out.add("mac")' in remote
      and 'if (AppState.pcConnected) out.add("pc")' in remote
      and "not connected — not searched" in remote)
check("short query clears stale results",
      "Keep typing to search" in remote
      and "UniversalSearch.begin(" in remote)

# ---- 8. Settings results ----
setting_titles = re.findall(
    r'settingRow\("[^"]*", "([^"]+)"', main)
index_titles = re.findall(r'Entry\("([^"]+)"', live)
check("settings index = asal Settings options",
      setting_titles == index_titles
      and len(index_titles) == 15)
settings_seg = segment(remote,
                       "private fun paintSettingsResults",
                       "private fun openSetting")
check("settings result tap opens Settings option",
      "openSetting(entry.title)" in settings_seg
      and '"settings_highlight"' in remote)
check("settings result has no Send/Find",
      "Send File" not in settings_seg
      and '"Find"' not in settings_seg)
check("settings highlight scroll + green, then restore",
      "fun highlightSetting(title: String)" in main
      and "smoothScrollTo" in main
      and "greenBg(this), 16, GREEN, 2" in main
      and "settingsRows[title] = r" in main)

# ---- 9. Send destinations (sabse naya correction) ----
check("send button only for connected device",
      "macConnected" in live and "pcConnected" in live
      and 'source != "mac" && macConnected' in live
      and 'source != "pc" && pcConnected' in live)
check("no Offline disabled send button",
      "Offline" not in live
      and "Send to Mac" in live
      and "Send to Windows PC" in live)
check("row Send File only when destination exists",
      "hasDestination" in remote
      and 'plainButton("Send File")' in remote)
check("chooser uses SendDestinations + asal saveCopy",
      "SendDestinations.forSource(" in remote
      and "UniversalSearch.saveCopy(" in remote)
check("send success only after real upload/save",
      "Hub.uploadDetailed(" in search
      and "Hub.saveToPcFile(" in search
      and "copyDone(" in search
      and "copyFailed(" in search)

# ---- 10. Find / reveal ----
check("Find button beside Send File",
      remote.index('plainButton("Find")')
      < remote.index('plainButton("Send File")'))
check("phone Find opens folder in Files, fallback view",
      "vnd.android.document/directory" in remote
      and "showPhoneFolder(hit, file)" in remote
      and "your file" in remote)
check("reveal protocol names phone->desktop->confirm",
      '"file_search_reveal"' in search
      and '"file_search_reveal_result"' in remote
      and '"file_search_reveal_result"' in sync)
check("reveal success only on desktop confirm",
      "fun onRevealReply" in search
      and 'optBoolean("ok", false)' in search
      and "Shown on" in search
      and "did \" +\n                        \"not confirm" in search
      or "not confirm showing" in search)
check("reveal authenticated existing channel",
      "sendToDesktop(" in search
      and "file_search_reveal" in search)
# Desktop Universal Search Find -> phone: desktop
# "file_reveal" {id,name,path,dir} bhejta hai, phone
# folder khol/highlight karke "file_reveal_result"
# {id,ok,message} confirm bhejta hai (server.rs).
check("desktop file_reveal handler both routes",
      '"file_reveal" ->' in remote
      and '"file_reveal",' in sync
      and "fun handleDesktopFileReveal" in search)
check("file_reveal_result exact payload id/ok/message",
      '"file_reveal_result"' in search
      and '.put("id", id)' in search
      and '.put("ok", ok)' in search
      and '.put("message", message)' in search)
check("file_reveal reuses phone Find, confirm after open",
      "findOnPhone(hit)" in remote
      and "sendFileRevealResult" in remote
      and '"file_search_reveal"' in search)

# ---- 11. Notification duplicate (ek hi send) ----
notif = read("NotifListener.kt")
check("notification single caller route",
      notif.count("Hub.postNotification(") == 1
      and hub.count('postEnc(ctx, "/api/notifications"') == 2)
check("stable notifId in payload + queue",
      '"notifId"' in hub
      and "notificationId(obj)" in hub)
check("delivered/in-flight registry blocks 2nd route",
      "claimNotification(ctx, notifId)" in hub
      and "Duplicate notification" in hub
      and "finishNotification(ctx, notifId, true)" in hub)
check("pending queue dedupes same notification",
      "Wahi notification queue" in hub)
check("flush claims before resend",
      segment(hub, "fun flushPendingNotifications")
      .count("claimNotification") >= 1)
check("no BT second send on ambiguous Wi-Fi timeout",
      "ambiguousDelivery" in hub
      and 'path == "/api/notifications"' in hub)
check("listener content dedupe still there",
      "alreadySent(sentKey)" in notif
      and "recentContent" in notif)

# ---- 12. Tab order (rn naya) ----
tab_pairs = re.findall(r'"(\w+)" to "([^"]+)"', bottomnav)
check("tab order Dashboard Tools Browser AI Devices Social Files Settings",
      tab_pairs == [("dashboard", "Dashboard"),
                    ("tools", "Tools"),
                    ("browser", "Browser"),
                    ("ai", "AI"),
                    ("devices", "Devices"),
                    ("social", "Social"),
                    ("files", "Files"),
                    ("settings", "Settings")])
check("tabs one line left-right scroll, align sahi",
      "orientation = LinearLayout.HORIZONTAL" in bottomnav
      and "HorizontalScrollView" in bottomnav
      and "isFillViewport = false" in bottomnav
      and "setSingleLine(true)" in bottomnav
      and "ellipsize = null" in bottomnav)
check("active tab state + scroll into view",
      "val selected = key == active" in bottomnav
      and "smoothScrollTo" in bottomnav
      and "activeBtn" in bottomnav)
check("categories in tab order",
      '"tools", "ai", "devices", "social", "files"'
      in bottomnav)

# ---- 13. Mic / voice control (rn bug) ----
check("mic permission + recognition service query",
      "RECORD_AUDIO" in manifest
      and "android.speech.RecognitionService" in manifest)
check("mic tap turant sunna + feedback",
      "fun start()" in aivoice
      and "Sun raha hoon" in aivoice
      and "EXTRA_PREFER_OFFLINE" in aivoice)
check("dobara tap toggle stop, cancel+restart race nahi",
      "stopListening()" in aivoice
      and "if (listening) recognizer?.cancel()" not in aivoice)
check("busy result/error tak, endOfSpeech par nahi",
      "override fun onEndOfSpeech() {}" in aivoice)
check("error par recognizer recreate (retry chale)",
      aivoice.count("destroyRecognizer()") >= 3)
check("on-device fail par offline-prefer fallback, online nahi",
      "forceRegular = true" in aivoice
      and "online retry kabhi nahi" in aivoice)
check("permission hamesha band ho to app settings",
      "ACTION_APPLICATION_DETAILS_SETTINGS" in aivoice
      and "mic_permission_asked" in aivoice)
check("command execute path wired",
      "handleHeardVoice" in main
      and "parseVoiceCommand" in main
      and "executeVoice(cmd)" in main)

# ---- 14. Voice Wake (rn: default Hey Desk) ----
check("default wake phrase Hey Desk",
      'DEFAULT_PHRASE = "Hey Desk"' in wake)
check("wake toggle + phrase saved, default off",
      "WakePhrase.PREF_ENABLED, false" in main
      and "WakePhrase.PREF_PHRASE" in main)
check("settings rows Voice Wake + Wake Phrase",
      '"Voice Wake"' in main and '"Wake Phrase"' in main
      and '"Voice Wake"' in live
      and '"Wake Phrase"' in live)
check("phrase sunte hi command activate",
      "class WakeListener" in aivoice
      and "commandAfterPhrase" in aivoice
      and "onCommand(listOf(remainder))" in aivoice
      and "commandMode = true" in aivoice)
check("off ho to mic band, on ho to indicator",
      "wakeListener?.stop()" in main
      and "AppState.wakeListening" in main
      and "Wake listening" in main
      and "setWakeListening" in appstate)
check("wake sirf foreground, pause par stop",
      "override fun onPause()" in main
      and "startWakeIfEnabled()" in main)
check("battery limit saaf likha",
      "uses more battery" in main
      and "app open only" in main)


print()
if fails:
    print(f"{len(fails)} FAIL: {fails}")
    sys.exit(1)
print("All pairing/search Android checks pass")
