package com.rn.twindesk

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Shared in-memory state between the UI (MainActivity) and the background
 * sync service. Writers update the fields and call [notifyChanged];
 * listeners are always invoked on the main thread.
 */
object AppState {

    // ------------------------------------------------------------ connection

    @Volatile var connected: Boolean = false
    @Volatile var uiVisible: Boolean = false
    @Volatile var uiHiddenAt: Long = 0L
    @Volatile var macName: String = ""
    @Volatile var macVersion: String = ""  // live, mac_status se
    @Volatile var pcVersion: String = ""   // live, PC status se
    @Volatile var macBattery: Int = -1          // percent, -1 = unknown
    @Volatile var macCharging: Boolean = false
    @Volatile var macMuted: Boolean? = null      // null = unknown yet
    @Volatile var macLocked: Boolean? = null     // Mac bheje tabhi
    @Volatile var macStorage: String = ""       // e.g. "120 GB free of 512 GB"
    @Volatile var macStoragePct: Int = -1
    @Volatile var macDiskPct: Int = -1
    @Volatile var internet: String = ""         // e.g. "↓ 12.4 Mbps  ↑ 3.1 Mbps"
    @Volatile var latencyMs: Long = -1          // -1 = unknown
    /** "Wi-Fi" | "Bluetooth" | "" — abhi kis raste se jude hain.
     *  Wi-Fi na ho to Bluetooth, Wi-Fi wapas aate hi Wi-Fi (rn).
     *  Internet dono mein hi nahi chahiye — offline bhi chalta hai. */
    @Volatile var transport: String = ""
    @Volatile var btConnected: Boolean = false
    @Volatile var btDevice: String = ""

    // Windows PC: Mac se alag dusri connection (v6.06 rn —
    // Mac connected ho tab bhi PC connect ho sake). PC ki
    // pairing alag prefs (pc_ip/pc_pin/pc_port) mein hai,
    // Mac wali pairing kabhi overwrite nahi hoti.
    @Volatile var pcConnected: Boolean = false
    @Volatile var pcName: String = ""
    @Volatile var pcLatencyMs: Long = -1
    @Volatile var pcBattery: Int = -1
    @Volatile var pcCharging: Boolean = false
    @Volatile var pcStorage: String = ""
    @Volatile var pcStoragePct: Int = -1
    @Volatile var pcDiskPct: Int = -1
    @Volatile var pcMuted: Boolean? = null
    @Volatile var pcLocked: Boolean? = null
    @Volatile var pcCpu: Int = -1
    @Volatile var pcGpu: Int = -1
    @Volatile var pcRam: Int = -1
    @Volatile var pcStatusAt: Long = 0L

    // ------------------------------------------------------- task manager
    // Live CPU/GPU/RAM/Disk + running apps, sirf jab desktop
    // asal mein bheje (mac_status ke optional fields ya alag
    // "task_manager" command). -1 / khaali = data nahi aaya;
    // UI wahan "—" dikhata hai, mock value kabhi nahi.
    @Volatile var macCpu: Int = -1
    @Volatile var macGpu: Int = -1
    @Volatile var macRam: Int = -1
    @Volatile var macDisk: Int = -1
    /** JSON array string: [{"name":..,"cpu":..,"ram":..}] */
    @Volatile var taskProcessesJson: String = ""
    @Volatile var taskManagerAt: Long = 0L

    // ------------------------------------------------------------- mac media

    @Volatile var macMediaTitle: String = ""
    @Volatile var macMediaArtist: String = ""
    @Volatile var macMediaPlaying: Boolean = false
    @Volatile var macMediaPositionMs: Long = -1
    @Volatile var macMediaDurationMs: Long = -1
    @Volatile var macMediaAt: Long = 0L   // last mac_media report
    @Volatile var macStatusAt: Long = 0L  // last mac_status report

    // ------------------------------------------------- phone screen sharing
    // Mac se mirror_start aaya ya phone button se shuru hua — UI
    // bada button isi se highlight karta hai, aur Mac window ko
    // trace status isi state se jaata hai (rn, 24 Dec 2026 raat:
    // Allow prompt phone par aaya hi nahi, preview blank raha).
    @Volatile var mirrorRequestedAt: Long = 0L
    // Mac se second monitor band hua: phone view apne aap band.
    @Volatile var secondMonitorCloseAt: Long = 0L
    // Mac ne second monitor kholne ko kaha / view asal mein khula
    // kab — retry aur Mac ko ack isi se hota hai (rn: ek click
    // par full screen khulna chahiye tha, khula hi nahi).
    @Volatile var secondMonitorOpenRequestedAt: Long = 0L
    @Volatile var secondMonitorViewOpenedAt: Long = 0L
    /** waiting_allow | started | fallback | denied | stopped | error */
    @Volatile var mirrorState: String = ""
    /** mediaprojection | accessibility | "" */
    @Volatile var mirrorMode: String = ""
    /** Current mirror session id (Mac Start ya phone button). */
    @Volatile var mirrorSession: String = ""

    // Single-app cast (Android 14 partial sharing): frame sirf
    // app ka hota hai, poori screen ka nahi. Content size yahan
    // rehta hai taaki Mac ke tap app window par sahi map hon —
    // pehle ratio poori screen (status bar samet) par map hota
    // tha, isliye single app ke andar tap/scroll galat padta tha.
    @Volatile var mirrorContentW: Int = 0
    @Volatile var mirrorContentH: Int = 0
    @Volatile var mirrorSingleApp: Boolean = false

    fun setMirror(state: String, mode: String = mirrorMode) {
        mirrorState = state
        mirrorMode = mode
        notifyChanged()
    }

    // ------------------------------------------------------------ live status

    /** Short status line ("File sent to MacBook", ...); UI shows it ~3 seconds. */
    @Volatile var liveStatus: String = ""
        private set

    /** When [liveStatus] was set (epoch millis), so the UI can hide it after 3s. */
    @Volatile var liveStatusAt: Long = 0L
        private set

    /** Transfer progress: 100% tak dikhe, 3s mein na hate (rn). */
    @Volatile var liveStatusHold: Boolean = false
        private set

    // Transfer cancel (rn): chalti file bhejna/lena rokna.
    @Volatile var transferActive: Boolean = false
        private set
    @Volatile var transferCancelRequested: Boolean = false
        private set
    private var transferCount = 0
    @Synchronized fun beginTransfer() {
        if (transferCount == 0) transferCancelRequested = false
        transferCount++; transferActive = true; notifyChanged()
    }
    @Synchronized fun endTransfer() {
        transferCount = maxOf(0, transferCount - 1)
        if (transferCount == 0) {
            transferActive = false; transferCancelRequested = false
        }
        notifyChanged()
    }
    fun requestTransferCancel() {
        transferCancelRequested = true
        setLiveStatus("Cancelling transfer…", hold = true)
        notifyChanged()
    }

    /** Voice Wake band hai (rn, 28 Dec 2026: option
     *  delete) — ye hamesha false rehta hai, koi
     *  indicator nahi dikhta. Dormant code ke liye
     *  field rakha hai taaki purane call site na
     *  tootein. */
    @Volatile var wakeListening: Boolean = false
        private set
    fun setWakeListening(on: Boolean) {
        if (wakeListening == on) return
        wakeListening = on
        notifyChanged()
    }

    // Live status box mein file (rn, 28 Dec 2026):
    // file received/sent par naam + source/destination
    // dikhta hai aur box tap karne par file khulti
    // hai. Uri/path yahan rehta hai; aam status aate
    // hi ye saaf ho jata hai taaki purani file tap par
    // galti se na khule.
    @Volatile var liveFileName: String = ""
        private set
    @Volatile var liveFileUri: String = ""
        private set
    /** Tap par file na khule to ye jagah batayi jati hai. */
    @Volatile var liveFileLocation: String = ""
        private set

    fun setLiveStatus(text: String, hold: Boolean = false) {
        liveStatus = text
        liveStatusHold = hold
        liveStatusAt = System.currentTimeMillis()
        liveFileName = ""
        liveFileUri = ""
        liveFileLocation = ""
        notifyChanged()
    }

    /** File wala status: tap par [uri] khulega. */
    fun setLiveFileStatus(text: String, fileName: String,
                          uri: String,
                          location: String = "") {
        liveStatus = text
        liveStatusHold = false
        liveStatusAt = System.currentTimeMillis()
        liveFileName = fileName
        liveFileUri = uri
        liveFileLocation = location
        notifyChanged()
    }

    // -------------------------------------------------------------- listeners

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun addListener(listener: () -> Unit) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    /** Notifies all listeners on the main thread. Safe to call from anywhere. */
    fun notifyChanged() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            listeners.forEach { it() }
        } else {
            mainHandler.post { listeners.forEach { it() } }
        }
    }

    // ------------------------------------------------------- browser tab
    // Desktop se aaya tab (browserTabUrl): source "mac" |
    // "pc" + url. Queue isliye ki Mac aur PC dono bhej
    // dein to ek bhi na khoye; wahi url dobara poll me
    // aaye (ack se pehle) to duplicate na khule.
    private val browserTabQueue =
        ArrayDeque<Pair<String, String>>()

    /** Naya tab queue me; pehle se ho to false. */
    @Synchronized fun offerBrowserTab(
        source: String, url: String
    ): Boolean {
        val clean = url.trim()
        if (!(clean.startsWith("http://", true) ||
                clean.startsWith("https://", true)))
            return false
        val item = source to clean
        if (browserTabQueue.contains(item)) return false
        browserTabQueue.addLast(item)
        notifyChanged()
        return true
    }

    @Synchronized fun peekBrowserTab():
        Pair<String, String>? = browserTabQueue.firstOrNull()

    @Synchronized fun popBrowserTab(
        source: String, url: String
    ) {
        browserTabQueue.remove(source to url)
    }

    // ------------------------------------------------------- clipboard history

    private const val CLIP_HISTORY_KEY = "clip_history"
    private const val CLIP_HISTORY_MAX = 50

    /** Newest first. Stored in the "twindesk" prefs as a JSON array. */
    fun clipboardHistory(ctx: Context): List<String> {
        val raw = Hub.prefs(ctx).getString(CLIP_HISTORY_KEY, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            List(array.length()) { array.optString(it) }
                .filter { it.isNotEmpty() }.take(CLIP_HISTORY_MAX)
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * Clear asal mein mitaye (rn): pehle Clear ke baad clipboard
     * watcher maujooda clipboard text turant wapas jod deta tha,
     * history khaali hoti hi nahi thi. Clear ke waqt ka text
     * yaad rakho; auto-add use dobara na jode. User khud copy/
     * send kare (force) to jodega.
     */
    fun clearClipboardHistory(ctx: Context, currentText: String) {
        Hub.prefs(ctx).edit()
            .remove(CLIP_HISTORY_KEY)
            .putString("clip_history_cleared", currentText.trim())
            .commit()
        notifyChanged()
    }

    /** Adds [text] to the front, de-duplicated, capped at 50 entries. */
    fun addClipboardHistory(ctx: Context, text: String,
                            force: Boolean = false) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        if (!force && trimmed == Hub.prefs(ctx)
                .getString("clip_history_cleared", null)) return
        if (force) Hub.prefs(ctx).edit()
            .remove("clip_history_cleared").apply()
        val history = clipboardHistory(ctx).toMutableList()
        history.removeAll { it == trimmed }
        history.add(0, trimmed)
        while (history.size > CLIP_HISTORY_MAX) history.removeAt(history.size - 1)
        Hub.prefs(ctx).edit()
            .putString(CLIP_HISTORY_KEY, JSONArray(history).toString())
            .apply()
        // Clipboard -> Shelf sync (existing behavior; rn
        // v4.07: naya clipboard change cancel).
        if (shelfEnabled(ctx) &&
                autoClipboardSyncEnabled(ctx)) {
            try {
                val cutoff = System.currentTimeMillis() -
                    7L * 24 * 60 * 60 * 1000
                val arr = JSONArray(Hub.prefs(ctx)
                    .getString("drop_items", "[]"))
                val rows = mutableListOf<JSONObject>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (o.optLong("at", 0) < cutoff) continue
                    if (o.optString("text") == trimmed) continue
                    rows.add(o)
                }
                rows.add(0, JSONObject()
                    .put("uri", "").put("text", trimmed)
                    .put("at", System.currentTimeMillis()))
                val out = JSONArray()
                rows.take(50).forEach { out.put(it) }
                Hub.prefs(ctx).edit()
                    .putString("drop_items", out.toString())
                    .apply()
            } catch (_: Exception) {}
            try { MainActivity.refreshDropOverlay() }
            catch (_: Exception) {}
        }
        notifyChanged()
    }

    // --------------------------------------------------------------- settings

    fun getBool(ctx: Context, key: String, default: Boolean = false): Boolean =
        Hub.prefs(ctx).getBoolean(key, default)

    fun setBool(ctx: Context, key: String, value: Boolean) {
        Hub.prefs(ctx).edit().putBoolean(key, value).apply()
    }

    /**
     * Shelf on/off (rn, Settings toggle): default ON,
     * SharedPreferences mein saved, restart par yaad
     * rahe. Off ho to Shelf shake/share/edge se nahi
     * khulta aur clipboard bhi Shelf mein nahi jaata.
     */
    fun shelfEnabled(ctx: Context): Boolean =
        getBool(ctx, "shelf_enabled", true)

    /**
     * Auto Clipboard Sync (rn, Settings toggle): default ON
     * (Mac jaisa), SharedPreferences ("clipboard_sync") mein
     * saved, restart par yaad rahe. Har auto path — Mac
     * clipboard poll, phone clipboard listener, foreground
     * capture, Clipboard->Shelf — isi ek gate se guzre; off
     * ho to auto sync band, manual send phir bhi chale.
     */
    fun autoClipboardSyncEnabled(ctx: Context): Boolean =
        getBool(ctx, "clipboard_sync", true)

    /**
     * Notifications (rn, Settings toggle): default ON,
     * SharedPreferences ("notifications_enabled") mein
     * saved, restart par yaad rahe. Off ho to phone
     * notification dusre device (Mac/PC) par na jayein/
     * na dikhen — NotifListener forward aur pending
     * queue flush dono isi gate se rukte hain. On ho to
     * pehle jaisa.
     */
    fun notificationsEnabled(ctx: Context): Boolean =
        getBool(ctx, "notifications_enabled", true)
}
