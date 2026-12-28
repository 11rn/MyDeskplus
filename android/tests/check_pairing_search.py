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
browser = read("BrowserSection.kt")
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


check("versionName 1.0.13",
      "versionName '1.0.13'" in gradle)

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

# ---- 3. Tools window not blank (rn, 28 Dec 2026:
# Browser/AI/Devices/Social/Files tab delete,
# sirf Tools category) ----
check("hub in manifest", ".ToolsHubActivity" in manifest)
check("categories sirf tools",
      'val CATEGORIES = listOf("tools")' in bottomnav)
for dead in ("browser", "ai", "devices", "social",
             "files"):
    check(f"deleted tab/category absent {dead}",
          f'"{dead}" to "' not in bottomnav
          and f'"{dead}" -> {{' not in tools)
check("hub defaults to tools, intent category used",
      'getStringExtra("category")' in tools
      and "BottomNav.CATEGORIES" in tools
      and 'private var category = "tools"' in tools)
check("showCategory called in onCreate before setContentView",
      tools.index("showCategory(category)")
          < tools.index("setContentView(root)"))
check("tools category 4 cards (not blank)",
      tools.count("content.addView(toolCard(") == 4)
check("category content full width, no collapse",
      "FrameLayout.LayoutParams(-1, -2)" in tools
      and "content = LinearLayout" in tools)
check("slide animation ends at translation 0",
      "withEndAction" in tools
      and "contentScroll.translationX = 0f" in tools)
check("category content never GONE",
      "content.visibility = View.GONE" not in tools)
check("tab bar Tools screen ke upar, ek hi",
      tools.index("root.addView(navHost)")
          < tools.index("root.addView(contentScroll")
      and tools.count("BottomNav.build") == 1)
check("swipe-nav delete Main+Tools",
      "override fun dispatchTouchEvent" not in main
      and "override fun dispatchTouchEvent" not in tools)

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

# ---- 5. Status box (rn, 28 Dec 2026: "Live
# Activity" label delete) ----
check("status box page ke neeche, tab bar header me",
      "liveBarView = liveBar" in main
      and main.index("header.addView(tabBarHost)")
          < main.index("liveBarView = liveBar"))
check("status box asal liveStatus, label nahi",
      "AppState.liveStatus" in main
      and '"● Live Activity"' not in main
      and "liveBarTitleTv" not in main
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
check("status box hides on Browser, returns after",
      "liveBarView?.visibility = chromeVis" in main)
check("received file naam+source, tap khule",
      "(received from $sourceName)" in sync
      and "AppState.macName" in sync
      and "setLiveFileStatus(" in sync
      and "fun openLiveFile()" in main
      and "setOnClickListener { openLiveFile() }"
          in main
      and "FLAG_GRANT_READ_URI_PERMISSION" in main
      and "Could not open $name" in main)
check("sent file naam+destination",
      "(sent to ${destName(dest)})" in sync
      and '(sent to ${destName("mac")})' in sync
      and "(sent to $destName)" in main
      and "firstSentUri" in main)
check("aam status purani file saaf kare",
      "liveFileUri = \"\"" in appstate
      and "fun setLiveFileStatus" in appstate)
check("preview status file nahi banta",
      "Preview sent to" in sync)

# ---- 6. Header layout (rn, 28 Dec 2026 preview) ----
_header = main[main.index("// Header (rn, 28 Dec 2026"):
               main.index("val home = buildHome()")]
check("header logo<naam<conn<encrypted<search<tab",
      _header.index("headerLogo = ImageView")
          < _header.index('label("MyDesk Plus by RN", 14.5f')
          < _header.index("connPill = label")
          < _header.index("val encryptedPill = label(")
          < _header.index('hint = "Search file & settings"')
          < _header.index("header.addView(tabBarHost)"))
check("tagline header me nahi, round button nahi",
      "Phone + Computer + PC, One Desk" not in _header
      and "universalSearchBtn" not in main)
check("encrypted plain top-right, chhota text",
      "topRow.addView(encryptedPill)" in main
      and "9.5f, GREEN, true" in main
      and "TruncateAt.END" in _header)
check("search bar ke andar naya naam",
      'hint = "Search file & settings"' in main
      and 'contentDescription = "Search file & settings"'
          in main
      and 'hint = "Universal Search"' not in main
      and 'label("Search file & settings", 26f' in remote
      and 'hint = "Search file & settings"' in remote)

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
      and len(index_titles) == 13
      and index_titles[0] == "Theme"
      and index_titles[1] == "Connected Devices"
      and "Voice Wake" not in index_titles
      and "Wake Phrase" not in index_titles)
check("Theme Connected Devices ke upar, reopen waisa",
      main.index('settingRow("🌙", "Theme"')
          < main.index('settingRow("🔗", "Connected Devices"')
      and "reopen_settings" in main)
check("Clipboard paragraph delete",
      "On: clipboard copied on the Mac" not in main
      and 'settingRow("📋", "Clipboard · Auto Sync"'
          in main)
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

# ---- 12. Tab order (rn, 28 Dec 2026: sirf teen
# tab, ek bar search ke neeche) ----
tab_pairs = re.findall(r'"(\w+)" to "([^"]+)"', bottomnav)
check("tab order Dashboard Tools Settings",
      tab_pairs == [("dashboard", "Dashboard"),
                    ("tools", "Tools"),
                    ("settings", "Settings")])
check("teen tab+search ek bar, 16dp side",
      "orientation = LinearLayout.HORIZONTAL" in bottomnav
      and "weights[key] ?: 1f" in bottomnav
      and "searchView" in bottomnav
      and "setPadding(dp(16), dp(6), dp(16), dp(8))"
          in bottomnav
      and "HorizontalScrollView" not in bottomnav
      and "setSingleLine(true)" in bottomnav)
check("active tab state saaf",
      "val selected = key == active" in bottomnav
      and '"#4F6BFF"' in bottomnav
      and "DEFAULT_BOLD" in bottomnav)
check("categories sirf tools (tab order me)",
      'val CATEGORIES = listOf("tools")' in bottomnav)
check("tab+search ek bar, bottom nahi",
      "header.addView(tabBarHost)" in main
      and "searchRow" not in main
      and "searchBoxView) { key ->" in main
      and "bottomNavHost" not in main
      and "paintTabBar()" in main)

# ---- 13. Voice Control delete (rn, 28 Dec 2026):
# koi visible card/mic/option nahi; dormant code
# compile/protocol ke liye reh sakta hai ----
check("Voice Control card/mic kahin nahi",
      '"Voice Control"' not in tools
      and "Voice control —" not in browser
      and "onVoice" not in browser
      and "onVoice" not in main)
check("voice code dormant, entry point nahi",
      "handleHeardVoice" in main
      and "parseVoiceCommand" in main)

# ---- 14. Voice Wake delete (rn, 28 Dec 2026):
# rows gayi, wake hamesha band, purani pref bhi
# band ho jati hai, chhupa mic nahi sunta ----
check("wake rows + search index se gayi",
      'settingRow("🎤", "Voice Wake"' not in main
      and '"Wake Phrase"' not in main
      and '"Voice Wake"' not in live
      and '"Wake Phrase"' not in live)
check("wakeEnabled hamesha false",
      "private fun wakeEnabled(): Boolean = false"
          in main)
check("purani wake pref startup par band",
      "WakePhrase.PREF_ENABLED, false" in main
      and "WakePhrase.PREF_ENABLED, false" in sync)
check("service wake listener hamesha rukta hai",
      "wakeListener?.stop()" in sync
      and "wakeListener = null" in sync
      and "setWakeListening(false)" in sync
      and "Wake listening" not in main)
check("wake background gate wajah nahi",
      "val wakeOn" not in sync)

# ---- PC controls (rn, 28 Dec 2026): PC selected +
# connected ho to controls PC slot par hi jayein,
# Send Files/Photo PC par band na hon, asal
# desktop_result PC se bhi dikhe ----
check("PC controls selected slot only",
      'if (selectedDevice != "pc")' in main
      and "Hub.sendCommandTo(host, port, code, action, data)"
          in main
      and "Hub.pcIp(this)" in main
      and "Hub.pcPin(this)" in main)
check("PC controls enabled when pcConnected",
      "val connected = selectedConnected()" in main
      and "pcConnected, AppState.macMuted" in main
      and "b.isEnabled = connected" in main)
check("Send Files/Photo PC route, not blocked",
      "Send Files is not available for PC" not in main
      and "Send Photo is not available for PC" not in main
      and "fun sendPickedToPc(uris: List<Uri>)" in main
      and "Hub.saveToPcFile(this, name, size" in main
      and 'pickDest = selectedDevice' in main)
check("PC desktop_result shown, no fake success",
      '"desktop_result" -> {' in sync
      and "Done on Windows PC" in sync)
check("device name heading above controls removed",
      "addView(macNameTv); addView(macSubTv)" not in main
      and "addView(macSubTv)" in main)
check("tab+search ek bar final design",
      "searchView: View? = null" in bottomnav
      and '"#4F6BFF"' in bottomnav
      and "searchBoxView) { key ->" in main
      and "searchBoxView) { key ->" in tools
      and "searchRow" not in main
      and "searchRow" not in tools)

check("Clipboard paragraph Dashboard se delete",
      "offlineNoteTv" not in main
      and "its features stay off until it connects"
          not in main
      and 'smallBtn("📋 Clipboard")' in main)

print()
if fails:
    print(f"{len(fails)} FAIL: {fails}")
    sys.exit(1)
print("All pairing/search Android checks pass")
