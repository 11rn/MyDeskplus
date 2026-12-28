package com.rn.twindesk

import android.Manifest
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.app.usage.NetworkStatsManager
import android.net.ConnectivityManager
import android.net.TrafficStats
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.StatFs
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import android.util.Base64
import android.util.Log
import android.view.KeyEvent
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.round

/**
 * Main MyDesk sync service (foreground, dataSync).
 *
 * - Announces this phone on UDP 8766 every 2 s so the Mac can detect it.
 * - Listens for Allow-based connect requests (HTTP hub
 *   port 8765 /api/connect-request, plus legacy UDP 8767)
 *   and asks the user with a high-priority Allow/Deny
 *   notification. No pairing code is shown or typed.
 * - Long-polls desktop commands for target "phone" and call commands.
 * - Reports device state (10 s), media state (2 s on change), call state,
 *   and polls the Mac clipboard (3 s, when clipboard sync is enabled).
 * - Phone clipboard auto-syncs to the Mac when Auto Clipboard Sync
 *   is on and Android lets this app read it (foreground/focused);
 *   Android blocks background clipboard reads, so a copy made in
 *   another app is captured when MyDesk next comes to the
 *   foreground. Manual send (notification action, QS tile, in-app
 *   button) always works, even with auto sync off.
 */
class SyncService : Service() {

    companion object {
        private const val TAG = "MyDeskSync"
        private const val CHANNEL_ID = "mydesk"
        // Persistent foreground notification: MIN importance =
        // no status-bar icon (rn). The notification stays in the
        // shade (collapsed) with its Send clipboard action.
        private const val QUIET_CHANNEL_ID = "mydesk_quiet"
        private const val CONNECT_CHANNEL_ID = "mydesk_connect"
        // Mirror/screenshot Allow prompt ke liye alag HIGH channel.
        // Pehle ye prompt IMPORTANCE_LOW wale "mydesk" channel par
        // jaata tha — notification chup-chaap shade mein pad jaati
        // thi, phone par Allow dialog kabhi dikhta hi nahi tha, isliye
        // Mac par control chal raha tha lekin preview frame kabhi
        // aaya hi nahi (rn, 24 Dec 2026 raat).
        private const val PROMPT_CHANNEL_ID = "mydesk_prompt"
        private const val NOTIFICATION_ID = 1001
        private const val CONNECT_NOTIFICATION_ID = 1003
        private const val PROMPT_NOTIFICATION_ID = 1004
        private const val FIND_NOTIFICATION_ID = 1005
        private const val CAMERA_NOTIFICATION_ID = 1008
        private const val FIND_CHANNEL_ID = "mydesk_find_phone"
        private const val FILE_NOTIFICATION_ID = 1006
        // Second monitor ke liye apna HIGH channel (naya id):
        // purana prompt channel user/OEM ne neeche kar diya ho
        // to full-screen intent heads-up bhi nahi banta tha aur
        // Mac click par phone khulta hi nahi tha (rn).
        private const val SECOND_MONITOR_CHANNEL_ID =
            "mydesk_second_monitor"
        private const val SECOND_MONITOR_NOTIFICATION_ID = 1007
        private const val PRESENCE_PORT = 8766
        private const val CONNECT_LISTEN_PORT = 8767
        private const val CONNECT_HTTP_PORT = 8765

        fun start(ctx: Context) {
            val intent = Intent(ctx, SyncService::class.java).setAction("start")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent)
            } else {
                ctx.startService(intent)
            }
        }

        fun stop(ctx: Context) {
            try {
                ctx.startService(Intent(ctx, SyncService::class.java).setAction("stop"))
            } catch (e: Exception) {
                Log.w(TAG, "Stop request could not be delivered", e)
            }
        }

        fun sendClipboard(ctx: Context) {
            try {
                ctx.startService(
                    Intent(ctx, SyncService::class.java).setAction("send_clipboard")
                )
            } catch (e: Exception) {
                Log.w(TAG, "Send-clipboard request could not be delivered", e)
            }
        }
    }

    private val running = AtomicBoolean(false)
    @Volatile private var serviceStartedAt = 0L
    @Volatile private var prevCpuTotal = -1L
    @Volatile private var prevCpuIdle = -1L
    @Volatile private var backgroundStopPosted = false
    @Volatile private var lastMirrorPromptAt = 0L
    private val syncRunning = AtomicBoolean(false)
    private val threads = mutableListOf<Thread>()
    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "mydesk-sync-task").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var lastSentClip: String? = null
    @Volatile private var lastAppliedClip: String? = null
    @Volatile private var wallpaperAttemptedForConnection = false
    @Volatile private var wallpaperSentForConnection = false
    @Volatile private var wallpaperLastAttemptAt = 0L
    @Volatile private var lastPingOk = false
    @Volatile private var lastReconnectAttemptAt = 0L
    @Volatile private var lastWakeAttemptAt = 0L
    @Volatile private var lastConnectPromptKey: String? = null
    @Volatile private var lastConnectPromptAt = 0L
    @Volatile private var lastMediaSignature: String? = null
    @Volatile private var lastMediaReportAt: Long = 0L
    @Volatile private var lastAlbumArtKey: String? = null
    @Volatile private var lastAlbumArtB64: String = ""
    @Volatile private var lastAlbumArtSentAt: Long = 0L
    @Volatile private var hadMediaSession = false
    @Volatile private var lastCallReport: String? = null
    @Volatile private var callStateNow: String = "idle"
    @Volatile private var callNumberNow: String = ""
    @Volatile private var ringMuted: Boolean = false
    @Volatile private var lastDialAt: Long = 0L
    @Volatile private var lastCallForceAt: Long = 0L
    // Mac se maangi speaker/mute haalat kuch second tak
    // pakdi rakho: Telecom pehli koshish wapas palat de to
    // poll dobara laga de (rn: Speaker/Mute kaam nahi).
    @Volatile private var desiredSpeaker: Boolean? = null
    @Volatile private var desiredMute: Boolean? = null
    @Volatile private var desiredAudioUntil: Long = 0L
    // Mac mic/speaker call route (rn v3.73)
    @Volatile private var macCallAudioDesired: Boolean = false
    @Volatile private var previousVoiceCallVolume: Int? = null
    private val callAudioBridge by lazy { CallAudioBridge(this) }

    // System DND badle (Quick Settings/schedule) to
    // Mac/PC sync (rn v1.0.9). Asal haalat DndSync
    // khud padhta hai; broadcast sirf jagata hai.
    private val dndReceiver = object :
        android.content.BroadcastReceiver() {
        override fun onReceive(
            context: Context?, intent: Intent?
        ) {
            DndSync.checkSystemChanged(this@SyncService)
        }
    }
    @Volatile private var dndReceiverRegistered = false

    private var findRingtone: Ringtone? = null
    private var previousRingVolume: Int? = null
    private var previousAlarmVolume: Int? = null
    @Volatile private var findPhoneUntil: Long = 0L
    private val findPhoneStopRunnable = Runnable {
        // Auto band (60 second): phone mil jaye ya na
        // mile, ring hamesha ke liye nahi bajegi.
        if (findRingtone != null) {
            stopFindPhone()
            AppState.setLiveStatus(
                "Find Phone stopped automatically")
            AppState.notifyChanged()
        }
    }
    // Hotspot/data speed: pichhle sample se asal delta.
    @Volatile private var lastDataSampleAt: Long = 0L
    @Volatile private var lastMobileRx: Long = -1L
    @Volatile private var lastMobileTx: Long = -1L
    @Volatile private var lastTotalRx: Long = -1L
    @Volatile private var lastTotalTx: Long = -1L
    @Volatile private var lastDownBps: Long = -1L
    @Volatile private var lastUpBps: Long = -1L
    private var phoneListener: PhoneStateListener? = null
    private var clipListener: ClipboardManager.OnPrimaryClipChangedListener? = null


    // Shelf shake shortcut (rn): phone hilaao, Shelf
    // khul jaye — saare app mein, financial app mein bhi.
    // Service hamesha sunta hai; khulna Android ke
    // "Display over other apps" permission par nirbhar hai.
    private var dropShakeSensor:
        android.hardware.SensorManager? = null
    private var dropShakePeaks = 0
    private var dropShakePeakAt = 0L
    private var dropShakeOpenedAt = 0L
    private var lastDropPermPromptAt = 0L
    private var dropShakeRegistered = false
    private val dropShakeListener =
        object : android.hardware.SensorEventListener {
            override fun onAccuracyChanged(
                sensor: android.hardware.Sensor?,
                accuracy: Int) {}
            override fun onSensorChanged(
                event: android.hardware.SensorEvent?) {
                val v = event?.values ?: return
                val g = kotlin.math.sqrt(
                    (v[0] * v[0] + v[1] * v[1] +
                        v[2] * v[2]).toDouble()) / 9.81
                val now = System.currentTimeMillis()
                // Smooth shake (rn: work nahi karta tha):
                // 2.6g bahut sakht tha. 2.1g par do peak,
                // beech mein kam se kam 120ms (ek hi jhatka
                // do baar na gine), 800ms ke andar.
                if (g < 1.8) return
                if (now - dropShakePeakAt < 120) return
                // Double shake open, single shake close
                // (rn v5.63): Shelf band ho to do peak
                // (double shake) par hi khule, ek shake
                // par nahi. Shelf khula ho to ek hi peak
                // (single shake) par band ho jaye.
                // Open/close ke baad 1200ms cooldown taaki
                // double shake ka bacha hua jhatka khuli
                // Shelf ko turant band na kar de.
                if (now - dropShakeOpenedAt <= 1200) {
                    dropShakePeaks = 0
                    dropShakePeakAt = now
                    return
                }
                if (now - dropShakePeakAt > 1400)
                    dropShakePeaks = 0
                dropShakePeakAt = now
                dropShakePeaks++
                // v1.0.5 (rn): teen shake = Shelf open,
                // do shake = Shelf close.
                val requiredPeaks =
                    if (MainActivity.isDropOverlayShowing())
                        2 else 3
                if (dropShakePeaks >= requiredPeaks) {
                    dropShakePeaks = 0
                    dropShakeOpenedAt = now
                    // Shelf off (Settings): shake se nahi
                    // khulegi, toast bhi nahi (har shake par
                    // pareshan na kare). Khuli ho to do-shake
                    // band wala rasta phir bhi chale.
                    if (!AppState.shelfEnabled(this@SyncService) &&
                            !MainActivity
                                .isDropOverlayShowing()) return
                    // Khula overlay dobara shake = band,
                    // activity khole bina (rn toggle).
                    if (MainActivity.isDropOverlayShowing()) {
                        mainHandler.post {
                            MainActivity
                                .closeDropOverlay(this@SyncService)
                        }
                        return
                    }
                    if (!Settings.canDrawOverlays(this@SyncService)) {
                        if (now - lastDropPermPromptAt < 30000)
                            return
                        lastDropPermPromptAt = now
                        // Jad (rn repeat): overlay permission
                        // bina Android background se Shelf kholne
                        // hi nahi deta — chup-chaap fail hota
                        // tha, sirf app ke andar dikhta tha.
                        // Ab saaf toast + ek-tap prompt.
                        toast("Allow Display over other apps " +
                            "so Shelf opens on home and other apps")
                        promptMainActivityPermission(
                            "drop_overlay_permissions",
                            "Allow Shelf on home & other apps",
                            "Tap to allow Display over other " +
                            "apps, then triple-shake — Shelf will " +
                            "open on the home screen and in " +
                            "every app.")
                        return
                    }
                    try {
                        // Sirf Shelf, poora app nahi (rn
                        // repeat): DropActivity alag task
                        // mein, MainActivity ka task saamne
                        // laane wala CLEAR_TOP/SINGLE_TOP
                        // bilkul nahi. Shelf overlay bankar
                        // activity task samet gayab.
                        startActivity(
                            Intent(this@SyncService,
                                DropActivity::class.java)
                                .putExtra("open_drop", true)
                                .addFlags(
                                    Intent.FLAG_ACTIVITY_NEW_TASK or
                                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                                    Intent.FLAG_ACTIVITY_NO_ANIMATION))
                    } catch (e: Exception) {
                        Log.w(TAG, "Shelf shake open failed", e)
                    }
                }
            }
        }
    // Shelf sidebar handle (rn approved preview): right
    // kinare apna chhota handle, kheenchne/tap par Shelf
    // har app/home par khule. File ko left/right kinare
    // par drag karo to Shelf auto-open, wahi drop karo.
    // Android seema saaf: drag shuru hone ke baad khuli
    // nayi window ko kuch app/Android drop nahi dete —
    // isliye kinare wali strip par seedha chhodne par bhi
    // file Shelf mein jaati hai (strip khud drop leti hai).
    private var dropEdgeViews = mutableListOf<android.view.View>()
    private var dropEdgeOpenedForDrag = false
    private fun dpS(v: Int) =
        (v * resources.displayMetrics.density).toInt()
    private fun openDropFromEdge() {
        if (!AppState.shelfEnabled(this)) return
        if (MainActivity.isDropOverlayShowing()) return
        if (!Settings.canDrawOverlays(this)) {
            toast("Allow Display over other apps so Shelf " +
                "opens on home and other apps")
            return
        }
        try {
            startActivity(Intent(this,
                DropActivity::class.java)
                .putExtra("open_drop", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION))
        } catch (e: Exception) {
            Log.w(TAG, "Shelf edge open failed", e)
        }
    }
    private fun addDragToDrop(e: android.view.DragEvent) {
        if (!AppState.shelfEnabled(this)) return
        try {
            val clip = e.clipData ?: return
            val uris = mutableListOf<Uri>()
            var text = ""
            for (i in 0 until clip.itemCount) {
                val it = clip.getItemAt(i)
                if (it.uri != null) uris.add(it.uri)
                else if (it.text != null)
                    text = it.text.toString()
            }
            if (uris.isEmpty() && text.isBlank()) return
            val arr = org.json.JSONArray(
                Hub.prefs(this).getString("drop_items", "[]"))
            val existing = mutableSetOf<String>()
            for (i in 0 until arr.length())
                existing.add(arr.optJSONObject(i)
                    ?.optString("uri") ?: "")
            for (u in uris) {
                try {
                    contentResolver.takePersistableUriPermission(
                        u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) {}
                if (u.toString() !in existing)
                    arr.put(org.json.JSONObject()
                        .put("uri", u.toString()).put("text", "")
                        .put("at", System.currentTimeMillis()))
            }
            if (text.isNotBlank())
                arr.put(org.json.JSONObject().put("uri", "")
                    .put("text", text)
                    .put("at", System.currentTimeMillis()))
            Hub.prefs(this).edit()
                .putString("drop_items", arr.toString()).apply()
            MainActivity.refreshDropOverlay()
            toast("Added to Shelf \u2713")
        } catch (ex: Exception) {
            Log.w(TAG, "Edge shelf add failed", ex)
        }
    }
    private fun edgeDragListener() =
        android.view.View.OnDragListener { _, e ->
            when (e.action) {
                android.view.DragEvent.ACTION_DRAG_STARTED -> {
                    dropEdgeOpenedForDrag = false; true }
                android.view.DragEvent.ACTION_DRAG_ENTERED,
                android.view.DragEvent.ACTION_DRAG_LOCATION -> {
                    // Kinare par file aate hi Shelf khul jaye,
                    // phir file usi Shelf mein drag-drop karo.
                    if (!dropEdgeOpenedForDrag) {
                        dropEdgeOpenedForDrag = true
                        openDropFromEdge()
                    }
                    true }
                android.view.DragEvent.ACTION_DROP -> {
                    addDragToDrop(e)
                    openDropFromEdge()
                    // Kaam complete: Shelf apne aap gayab (rn).
                    mainHandler.postDelayed({
                        MainActivity.closeDropOverlay(
                            this@SyncService) }, 1500)
                    true }
                android.view.DragEvent.ACTION_DRAG_ENDED -> {
                    dropEdgeOpenedForDrag = false; true }
                else -> true
            }
        }
    private fun ensureDropEdgeHandle() {
        // Shelf off ho to kinare wali strip hi na lage,
        // warna drag wahan atak sakta hai.
        if (!AppState.shelfEnabled(this)) {
            removeDropEdgeHandle(); return
        }
        if (dropEdgeViews.isNotEmpty()) return
        if (!Settings.canDrawOverlays(this)) return
        try {
            val wm = getSystemService(WINDOW_SERVICE)
                as android.view.WindowManager
            val dm = resources.displayMetrics
            fun overlayLp(w: Int, h: Int, gravity: Int,
                          x: Int, y: Int, touchable: Boolean) =
                android.view.WindowManager.LayoutParams(
                    w, h,
                    android.view.WindowManager.LayoutParams
                        .TYPE_APPLICATION_OVERLAY,
                    android.view.WindowManager.LayoutParams
                        .FLAG_NOT_TOUCH_MODAL or
                    android.view.WindowManager.LayoutParams
                        .FLAG_NOT_FOCUSABLE or
                    android.view.WindowManager.LayoutParams
                        .FLAG_LAYOUT_IN_SCREEN or
                    if (touchable) 0 else
                        android.view.WindowManager.LayoutParams
                            .FLAG_NOT_TOUCHABLE,
                    android.graphics.PixelFormat.TRANSLUCENT)
                    .apply {
                        this.gravity = gravity
                        this.x = x; this.y = y }
            // Side handle bilkul invisible (rn): dikhne
            // wala handle hata diya. Sirf kinare ki
            // transparent strip hai — file left/right
            // drag par hi Shelf auto-open hoga, warna
            // screen par kuch nahi dikhega.
            // Left/right kinara drag strip: file kinare par
            // laate hi Shelf auto-open. Strip touch nahi leti
            // (back gesture salamat), sirf drag sunti hai.
            for (side in listOf(
                    android.view.Gravity.LEFT,
                    android.view.Gravity.RIGHT)) {
                val strip = android.view.View(this).apply {
                    setBackgroundColor(
                        android.graphics.Color.TRANSPARENT)
                    setOnDragListener(edgeDragListener())
                }
                wm.addView(strip, overlayLp(dpS(20),
                    android.view.WindowManager.LayoutParams
                        .MATCH_PARENT,
                    android.view.Gravity.TOP or side,
                    0, 0, false))
                dropEdgeViews.add(strip)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Shelf edge handle failed", e)
            removeDropEdgeHandle()
        }
    }
    private fun removeDropEdgeHandle() {
        try {
            val wm = getSystemService(WINDOW_SERVICE)
                as android.view.WindowManager
            dropEdgeViews.forEach {
                try { wm.removeView(it) } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
        dropEdgeViews.clear()
    }

    private fun startDropShakeWatch() {
        if (dropShakeRegistered) return
        try {
            val sm = getSystemService(Context.SENSOR_SERVICE)
                as android.hardware.SensorManager
            dropShakeSensor = sm
            sm.getDefaultSensor(
                android.hardware.Sensor.TYPE_ACCELEROMETER)
                ?.let {
                    sm.registerListener(dropShakeListener, it,
                        android.hardware.SensorManager
                            .SENSOR_DELAY_GAME)
                    dropShakeRegistered = true
                }
        } catch (_: Exception) {}
    }
    private fun stopDropShakeWatch() {
        try {
            dropShakeSensor?.unregisterListener(dropShakeListener)
        } catch (_: Exception) {}
        dropShakeSensor = null
        dropShakeRegistered = false
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // v1.0.5 (rn): device connect ho to app band karne
        // par bhi background me chale (Phone Storage load
        // ho); connect na ho to background gate band karega.
        if (AppState.connected || AppState.pcConnected ||
                Hub.hasValidPin(this) ||
                Hub.hasValidPcPin(this)) {
            try {
                startForegroundService(
                    Intent(this, SyncService::class.java))
            } catch (_: Exception) {}
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
        try {
            val filter = IntentFilter(
                NotificationManager
                    .ACTION_INTERRUPTION_FILTER_CHANGED)
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(dndReceiver, filter,
                    Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(dndReceiver, filter)
            }
            dndReceiverRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "DND receiver register failed", e)
        }
        DndSync.checkSystemChanged(this)
        MyDeskWidgetProvider.ensureHook(this)
        startDropShakeWatch()
        mainHandler.post {
            if (AppState.shelfEnabled(this@SyncService))
                ensureDropEdgeHandle()
            else removeDropEdgeHandle()
        }
        registerPhoneListenerIfNeeded()
        registerClipboardHistoryCapture()
    }

    // Copy kiya text history mein save ho (rn): clipboard badalte hi
    // padhne ki koshish; Android background mein padhna rok de to
    // MainActivity foreground aane par wahi text pakad leta hai.
    // Hindi text UTF-8 mein prefs mein rehta hai, restart ke baad bhi.
    private fun registerClipboardHistoryCapture() {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE)
                as ClipboardManager
            val listener = ClipboardManager.OnPrimaryClipChangedListener {
                // Auto Clipboard Sync off = auto history/send
                // band (rn); manual send is gate se bahar hai.
                // Pref har change par padho taaki Settings
                // toggle turant lage, restart na chahiye.
                if (!AppState.autoClipboardSyncEnabled(this)) {
                    return@OnPrimaryClipChangedListener
                }
                val text = currentClipboardText()
                if (text.isNotBlank() && text != lastAppliedClip) {
                    val isNew = AppState.clipboardHistory(this)
                        .firstOrNull() != text
                    AppState.addClipboardHistory(this, text)
                    if (isNew && Hub.hasValidPin(this)) {
                        executor.execute {
                            sendDesktop("clipboard_history_item",
                                JSONObject().put("text", text)
                                    .put("at", System.currentTimeMillis()))
                        }
                    }
                }
            }
            clipListener = listener
            cm.addPrimaryClipChangedListener(listener)
        } catch (e: Exception) {
            Log.w(TAG, "Clipboard history capture register failed", e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "stop" -> {
                stopEverything()
                return START_NOT_STICKY
            }
            "deny_connect" -> {
                val denyId = intent.getStringExtra("deviceId")
                    .orEmpty()
                if (denyId.isNotBlank()) denyConnectRequest(denyId)
                else {
                    cancelNotification(CONNECT_NOTIFICATION_ID)
                    AppState.setLiveStatus(
                        "Connection request declined")
                    AppState.notifyChanged()
                }
                if (!running.get()) stopSelf()
                return START_STICKY
            }
            "find_phone_stop" -> {
                stopFindPhone()
                return START_STICKY
            }
            "find_phone" -> {
                // PC se bhi (pollPc dispatch yahan bhejta
                // hai) — Mac wala rasta handleCommand hai.
                startInForeground()
                startFindPhone()
                return START_STICKY
            }
            "camera_started" -> {
                startInForeground()
                showCameraNotification()
                return START_STICKY
            }
            "camera_stopped" -> {
                cancelNotification(CAMERA_NOTIFICATION_ID)
                startInForeground()
                return START_STICKY
            }
            "wake_refresh" -> {
                // Voice Wake delete (rn, 28 Dec 2026):
                // service wala listener hamesha rukta hai.
                startInForeground()
                refreshWakeListener()
                return START_STICKY
            }
            "camera_stop" -> {
                // Notification ka Stop button.
                if (CameraStream.isRunning) {
                    CameraStream.stop()
                    RemoteToolsActivity.notifyCameraState(
                        this, false)
                }
                cancelNotification(CAMERA_NOTIFICATION_ID)
                startInForeground()
                return START_STICKY
            }
        }

        if (serviceStartedAt == 0L)
            serviceStartedAt = System.currentTimeMillis()
        startInForeground()
        scheduleBackgroundGate()
        startDropShakeWatch()
        mainHandler.post {
            if (AppState.shelfEnabled(this@SyncService))
                ensureDropEdgeHandle()
            else removeDropEdgeHandle()
        }
        // Offline Bluetooth: pairing se pehle bhi phone ka
        // MyDesk Bluetooth service sunta rahe, taaki Mac
        // bina Wi-Fi/internet ke seedha jud sake (rn).
        try { BtLink.ensureStarted(this) } catch (_: Exception) {}
        ensureBaseLoops()
        registerPhoneListenerIfNeeded()
        mainHandler.post { refreshWakeListener() }

        when (intent?.action) {
            "allow_connect" -> handleAllowConnect(intent)
            "disconnect_wait" -> enterWaitingForPairing(
                "Disconnected. New pairing needed — on the MacBook " +
                    "Wi-Fi auto-connect, Connect · One tap, " +
                    "and tap Allow here.")
            "send_clipboard" -> mainHandler.post {
                sendClipboardNoApp() }
            "send_clipboard_overlay" -> mainHandler.post {
                sendClipboardNoApp() }
            "send_clipboard_text" -> executor.execute {
                sendClipboardNow(intent.getStringExtra("text"))
            }
            else -> {
                // "start" (and any restart with a null intent)
                // PC-only pairing par bhi loops (v1.0.10).
                if (Hub.hasValidPin(this) ||
                    Hub.hasValidPcPin(this)) {
                    ensureSyncLoops()
                } else {
                    AppState.setLiveStatus("Waiting for a MacBook to connect")
                    AppState.notifyChanged()
                }
            }
        }
        return START_STICKY
    }

    // Background sirf connected par (rn, Mac + Android):
    // disconnected + app band ho to grace ke baad service
    // band. Grace mein Wi-Fi auto-connect try hota rahega;
    // connected/transfer/call/mirror/Shelf par band nahi.
    private fun scheduleBackgroundGate() {
        if (backgroundStopPosted) return
        backgroundStopPosted = true
        mainHandler.postDelayed(object : Runnable {
            override fun run() {
                val now = System.currentTimeMillis()
                val hiddenSince = maxOf(
                    AppState.uiHiddenAt, serviceStartedAt)
                // v1.0.10 (rn: Phone Storage app band
                // hone par load nahi hota, slow hai):
                // pehle busy mein sirf Mac (connected)
                // tha, PC nahi — sirf PC juda ho to
                // 60s mein service band. Aur paired
                // device se pal-bhar disconnect (Wi-Fi
                // flap) par bhi service mar jaati thi,
                // phir Mac/PC storage/search ka jawab
                // dene wala koi nahi bachta tha jab tak
                // app dobara na khule. Ab paired ho to
                // service zinda rehti hai (auto-connect
                // + storage + search background mein);
                // band sirf tab jab koi pairing hi nahi.
                val paired = Hub.hasValidPin(this@SyncService) ||
                    Hub.hasValidPcPin(this@SyncService)
                // Wake delete hai: service ko zinda
                // rakhne ki wajah kabhi wake nahi hai.
                val busy = paired ||
                    AppState.connected ||
                    AppState.pcConnected ||
                    AppState.uiVisible ||
                    AppState.transferActive ||
                    callStateNow != "idle" ||
                    AppState.mirrorState == "started" ||
                    CameraStream.isRunning ||
                    findRingtone != null ||
                    MainActivity.isDropOverlayShowing()
                if (!busy && now - hiddenSince > 60_000L) {
                    Log.i(TAG, "Disconnected and app closed; " +
                        "stopping background service")
                    backgroundStopPosted = false
                    stopEverything()
                    return
                }
                mainHandler.postDelayed(this, 5_000L)
            }
        }, 5_000L)
    }

    override fun onDestroy() {
        if (dndReceiverRegistered) {
            try { unregisterReceiver(dndReceiver) }
            catch (_: Exception) {}
            dndReceiverRegistered = false
        }
        try { callAudioBridge.stop() } catch (_: Exception) {}
        wakeListener?.stop(); wakeListener = null
        removeDropEdgeHandle()
        stopDropShakeWatch()
        running.set(false)
        syncRunning.set(false)
        macLoopsStarted.set(false)
        pcLoopStarted.set(false)
        synchronized(threads) {
            threads.forEach { it.interrupt() }
            threads.clear()
        }
        stopFindPhone()
        if (CameraStream.isRunning) CameraStream.stop()
        unregisterPhoneListener()
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE)
                as ClipboardManager
            clipListener?.let { cm.removePrimaryClipChangedListener(it) }
        } catch (_: Exception) {}
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun stopEverything() {
        try { callAudioBridge.stop() } catch (_: Exception) {}
        wakeListener?.stop(); wakeListener = null
        running.set(false)
        syncRunning.set(false)
        macLoopsStarted.set(false)
        pcLoopStarted.set(false)
        AppState.connected = false
        synchronized(threads) {
            threads.forEach { it.interrupt() }
            threads.clear()
        }
        stopFindPhone()
        if (CameraStream.isRunning) CameraStream.stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ------------------------------------------------------------------
    // Connect request (UDP 8767) / allow / deny
    // ------------------------------------------------------------------

    // ---- Allow-based pairing responder (v6.09) ----
    // Pending/answered requests persist in prefs so the
    // initiator's status poll works across a service
    // restart. The token is only ever returned to the
    // same IP that asked, after Allow (or for an
    // already-remembered device from its known IP).
    private fun connectRequestRecord(
        deviceId: String): JSONObject? {
        if (deviceId.isBlank()) return null
        val raw = Hub.prefs(this)
            .getString("connect_request_$deviceId", "") ?: ""
        if (raw.isBlank()) return null
        return try { JSONObject(raw) } catch (_: Exception) { null }
    }

    private fun saveConnectRequest(deviceId: String,
                                   record: JSONObject) {
        Hub.prefs(this).edit()
            .putString("connect_request_$deviceId",
                record.toString()).apply()
    }

    private fun isPcPlatform(platform: String): Boolean =
        platform.lowercase().let {
            it.contains("win") || it == "pc" }

    /** Apply an Allow: store token + device in the
     *  right slot (Mac/PC), remember the grant, and
     *  start syncing. Returns the token. */
    private fun applyAllowedPairing(
        deviceId: String, token: String, platform: String,
        ip: String, port: Int, name: String): String {
        val pc = isPcPlatform(platform)
        if (pc) {
            Hub.savePc(this, ip, token, port)
            Hub.prefs(this).edit()
                .putString("pc_name",
                    if (name.lowercase().let {
                        it.endsWith(".local") ||
                        it.contains("macbook") })
                        "Windows PC" else name)
                .putString("pc_device_id", deviceId).apply()
            AppState.pcName =
                if (name.lowercase().let {
                    it.endsWith(".local") ||
                    it.contains("macbook") })
                    "Windows PC" else name
            AppState.pcConnected = true
        } else {
            Hub.save(this, ip, token, port)
            Hub.prefs(this).edit()
                .putString("mac_name", name)
                .putString("mac_device_id", deviceId).apply()
            AppState.macName = name
            AppState.connected = true
            lastPingOk = false
            wallpaperAttemptedForConnection = false
            wallpaperSentForConnection = false
        }
        Hub.rememberDevice(this, deviceId, token,
            platform, ip, port, name)
        AppState.setLiveStatus("Connected to $name \u2713")
        AppState.notifyChanged()
        if (!pc) ensureSyncLoops()
        return token
    }

    private fun allowConnectRequest(deviceId: String) {
        cancelNotification(CONNECT_NOTIFICATION_ID)
        val record = connectRequestRecord(deviceId)
        if (record == null) {
            val message = "That connection request has expired. " +
                "Tap Connect on the other device again."
            AppState.setLiveStatus(message)
            AppState.notifyChanged()
            toast(message)
            return
        }
        val name = record.optString("name")
            .ifBlank { "Computer" }
        val platform = record.optString("platform")
        val ip = record.optString("ip")
        val port = record.optInt("port", CONNECT_HTTP_PORT)
            .let { if (it in 1..65535) it else CONNECT_HTTP_PORT }
        // Legacy UDP requests carry their secret; new
        // Allow requests get a fresh long token here.
        val token = record.optString("token")
            .takeIf { Hub.isValidSecret(it) }
            ?: Hub.rememberedDevice(this, deviceId)
                ?.optString("token")
                ?.takeIf { Hub.isValidSecret(it) }
            ?: Hub.newPairingToken()
        record.put("status", "allowed").put("token", token)
        saveConnectRequest(deviceId, record)
        applyAllowedPairing(deviceId, token, platform,
            ip, port, name)
        openMainActivity(null)
    }

    private fun denyConnectRequest(deviceId: String) {
        cancelNotification(CONNECT_NOTIFICATION_ID)
        connectRequestRecord(deviceId)?.let { record ->
            record.put("status", "denied").remove("token")
            saveConnectRequest(deviceId, record)
        }
        AppState.setLiveStatus("Connection request declined")
        AppState.notifyChanged()
    }

    private fun handleAllowConnect(intent: Intent) {
        val deviceId = intent.getStringExtra("deviceId").orEmpty()
        if (deviceId.isNotBlank() &&
            connectRequestRecord(deviceId) != null) {
            allowConnectRequest(deviceId)
            return
        }
        // Legacy intent shape (pre-v6.09 prompt).
        val ip = intent.getStringExtra("ip").orEmpty()
        val port = intent.getIntExtra("port", CONNECT_HTTP_PORT)
        val code = intent.getStringExtra("code").orEmpty()
        val name = intent.getStringExtra("name").orEmpty()
            .ifBlank { "MacBook" }
        cancelNotification(CONNECT_NOTIFICATION_ID)
        if (ip.isBlank() || !Hub.isValidSecret(code)) {
            val message = "Connection request was invalid. " +
                "Tap Connect on the other device again."
            AppState.setLiveStatus(message)
            AppState.notifyChanged()
            toast(message)
            return
        }
        applyAllowedPairing("legacy-$ip", code, "mac",
            ip, port, name)
        openMainActivity(null)
    }

    private fun showConnectPrompt(name: String, ip: String,
                                  port: Int, deviceId: String,
                                  platform: String) {
        val key = "$deviceId|$ip|$port|$name"
        val now = System.currentTimeMillis()
        if (key == lastConnectPromptKey &&
            now - lastConnectPromptAt < 20_000L) return
        lastConnectPromptKey = key
        lastConnectPromptAt = now

        val allowIntent = PendingIntent.getService(
            this,
            key.hashCode(),
            Intent(this, SyncService::class.java).apply {
                action = "allow_connect"
                putExtra("deviceId", deviceId)
                putExtra("ip", ip)
                putExtra("port", port)
                putExtra("name", name)
                putExtra("platform", platform)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )
        val denyIntent = PendingIntent.getService(
            this,
            key.hashCode() + 1,
            Intent(this, SyncService::class.java).apply {
                action = "deny_connect"
                putExtra("deviceId", deviceId)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )
        val notification = notificationBuilder(CONNECT_CHANNEL_ID)
            .setContentTitle("Connect to $name?")
            .setContentText(
                "Allow $name to connect to your phone?")
            .setStyle(
                Notification.BigTextStyle().bigText(
                    "Allow $name ($ip) to connect to your " +
                        "phone? This device will be " +
                        "remembered for auto-connect."
                )
            )
            .setCategory(Notification.CATEGORY_CALL)
            .setPriority(Notification.PRIORITY_HIGH)
            .setAutoCancel(true)
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_call,
                    "Allow", allowIntent
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "Deny", denyIntent
                ).build()
            )
            .build()
        notify(CONNECT_NOTIFICATION_ID, notification)
        AppState.setLiveStatus("$name wants to connect")
        AppState.notifyChanged()
    }

    /** POST /api/connect-request from Mac/PC (or phone). */
    private fun onHttpConnectRequest(
        body: JSONObject, remoteIp: String): JSONObject {
        val deviceId = body.optString("deviceId").trim()
        val name = body.optString("name").ifBlank { "Computer" }
        val platform = body.optString("platform")
            .ifBlank { "mac" }
        val port = body.optInt("port", CONNECT_HTTP_PORT)
            .let { if (it in 1..65535) it else CONNECT_HTTP_PORT }
        if (deviceId.isBlank() || remoteIp.isBlank())
            return JSONObject().put("status", "denied")
        // Already allowed and asking from its known IP:
        // auto-allow with the same token (remembered
        // pairing / auto-connect, no prompt again).
        val remembered = Hub.rememberedDevice(this, deviceId)
        if (remembered != null) {
            val token = remembered.optString("token")
            val knownIp = remembered.optString("ip")
            if (Hub.isValidSecret(token) &&
                (knownIp.isBlank() || knownIp == remoteIp)) {
                applyAllowedPairing(deviceId, token,
                    remembered.optString("platform")
                        .ifBlank { platform },
                    remoteIp, port, name)
                saveConnectRequest(deviceId, JSONObject()
                    .put("name", name).put("platform", platform)
                    .put("ip", remoteIp).put("port", port)
                    .put("status", "allowed")
                    .put("token", token)
                    .put("at", System.currentTimeMillis()))
                return JSONObject().put("status", "allowed")
                    .put("token", token)
                    .put("name", Hub.phoneName(this))
                    .put("deviceId", Hub.deviceId(this))
            }
        }
        saveConnectRequest(deviceId, JSONObject()
            .put("name", name).put("platform", platform)
            .put("ip", remoteIp).put("port", port)
            .put("status", "pending")
            .put("at", System.currentTimeMillis()))
        showConnectPrompt(name, remoteIp, port,
            deviceId, platform)
        return JSONObject().put("status", "pending")
            .put("name", Hub.phoneName(this))
                    .put("deviceId", Hub.deviceId(this))
    }

    /** GET /api/connect-request/status?deviceId= */
    private fun onHttpConnectStatus(
        deviceId: String, remoteIp: String): JSONObject {
        val record = connectRequestRecord(deviceId)
            ?: return JSONObject().put("status", "denied")
        // Never hand the token to a different IP than
        // the one that asked.
        if (record.optString("ip") != remoteIp)
            return JSONObject().put("status", "pending")
        val status = record.optString("status", "pending")
        val age = System.currentTimeMillis() -
            record.optLong("at", 0L)
        if (status == "pending" && age > 5 * 60_000L)
            return JSONObject().put("status", "denied")
        val out = JSONObject().put("status", status)
            .put("name", Hub.phoneName(this))
                    .put("deviceId", Hub.deviceId(this))
        if (status == "allowed") {
            val token = record.optString("token")
            if (Hub.isValidSecret(token)) out.put("token", token)
            else out.put("status", "denied")
        }
        return out
    }

    /** Tiny HTTP server on the hub port for Allow
     *  pairing only: POST /api/connect-request and
     *  GET /api/connect-request/status. Everything
     *  else is 404 — sync still runs phone -> hub. */
    private fun connectHttpLoop() {
        var server: ServerSocket? = null
        try {
            server = ServerSocket().apply {
                reuseAddress = true
                bind(java.net.InetSocketAddress(
                    CONNECT_HTTP_PORT))
                soTimeout = 2_000
            }
            while (running.get()) {
                val socket = try {
                    server.accept()
                } catch (_: java.net.SocketTimeoutException) {
                    continue
                } catch (e: Exception) {
                    if (running.get()) {
                        Log.w(TAG, "Connect HTTP accept " +
                            "failed: ${e.message}")
                        sleepInterruptibly(1_000L)
                    }
                    continue
                }
                Thread {
                    try { handleConnectHttp(socket) }
                    catch (e: Exception) {
                        Log.w(TAG, "Connect HTTP request " +
                            "failed: ${e.message}")
                    } finally {
                        try { socket.close() }
                        catch (_: Exception) {}
                    }
                }.apply { isDaemon = true }.start()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not listen for connect " +
                "requests on $CONNECT_HTTP_PORT", e)
        } finally {
            try { server?.close() } catch (_: Exception) {}
        }
    }

    private fun handleConnectHttp(socket: Socket) {
        socket.soTimeout = 6_000
        val input = socket.getInputStream().buffered()
        val header = StringBuilder()
        var matched = 0
        while (header.length < 16_384) {
            val b = input.read()
            if (b < 0) break
            header.append(b.toChar())
            matched = when {
                matched == 0 && b == '\r'.code -> 1
                matched == 1 && b == '\n'.code -> 2
                matched == 2 && b == '\r'.code -> 3
                matched == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (matched == 4) break
        }
        val lines = header.toString().split("\r\n")
        val requestLine = lines.firstOrNull().orEmpty()
        val parts = requestLine.split(" ")
        val method = parts.getOrNull(0).orEmpty()
        val target = parts.getOrNull(1).orEmpty()
        val path = target.substringBefore('?')
        var contentLength = 0
        for (line in lines.drop(1)) {
            val idx = line.indexOf(':')
            if (idx > 0 && line.substring(0, idx).trim()
                    .equals("Content-Length", true))
                contentLength = line.substring(idx + 1)
                    .trim().toIntOrNull() ?: 0
        }
        val bodyBytes = if (contentLength in 1..65_536) {
            val buf = ByteArray(contentLength)
            var filled = 0
            while (filled < contentLength) {
                val n = input.read(buf, filled,
                    contentLength - filled)
                if (n < 0) break
                filled += n
            }
            buf.copyOf(filled)
        } else ByteArray(0)
        val remoteIp = socket.inetAddress?.hostAddress.orEmpty()
        // Phone camera MJPEG (v1.0.9): desktop MyDesk
        // app ke andar ye endpoint kholta hai. Token
        // (encrypted command se gaya) ya paired Mac/PC
        // ka apna address — baaki Wi-Fi device ko 403.
        if (method == "GET" && path == CameraStream.PATH) {
            val query = target.substringAfter('?', "")
            var givenToken = ""
            for (pair in query.split('&')) {
                val eq = pair.indexOf('=')
                if (eq > 0 && pair.substring(0, eq) == "token")
                    givenToken = try {
                        URLDecoder.decode(
                            pair.substring(eq + 1), "UTF-8")
                    } catch (_: Exception) {
                        pair.substring(eq + 1)
                    }
            }
            val authorized = CameraStream.isRunning &&
                ((givenToken.isNotBlank() &&
                    givenToken == CameraStream.token) ||
                    remoteIp == Hub.ip(this) ||
                    remoteIp == Hub.pcIp(this))
            val out = socket.getOutputStream()
            when {
                !CameraStream.isRunning -> {
                    val body = "Phone camera is off. " +
                        "Start it in MyDesk Plus > Tools " +
                        "> Phone Camera on the phone."
                    out.write(
                        ("HTTP/1.1 503 Service Unavailable\r\n" +
                            "Content-Type: text/plain\r\n" +
                            "Content-Length: ${body.length}\r\n" +
                            "Connection: close\r\n\r\n" + body)
                            .toByteArray(Charsets.UTF_8))
                    out.flush()
                }
                !authorized -> {
                    val body = "Not allowed. Open the " +
                        "camera inside MyDesk Plus on the " +
                        "connected Mac/PC."
                    out.write(
                        ("HTTP/1.1 403 Forbidden\r\n" +
                            "Content-Type: text/plain\r\n" +
                            "Content-Length: ${body.length}\r\n" +
                            "Connection: close\r\n\r\n" + body)
                            .toByteArray(Charsets.UTF_8))
                    out.flush()
                }
                else -> {
                    socket.soTimeout = 0
                    CameraStream.serveMjpeg(out)
                }
            }
            return
        }
        var code = 200
        val response: JSONObject = when {
            method == "POST" &&
                path == "/api/connect-request" -> {
                val body = try {
                    JSONObject(String(bodyBytes,
                        Charsets.UTF_8))
                } catch (_: Exception) { JSONObject() }
                onHttpConnectRequest(body, remoteIp)
            }
            method == "GET" &&
                path == "/api/connect-request/status" -> {
                val query = target.substringAfter('?', "")
                var deviceId = ""
                for (pair in query.split('&')) {
                    val eq = pair.indexOf('=')
                    if (eq > 0 && pair.substring(0, eq) ==
                            "deviceId")
                        deviceId = try {
                            URLDecoder.decode(
                                pair.substring(eq + 1), "UTF-8")
                        } catch (_: Exception) {
                            pair.substring(eq + 1)
                        }
                }
                onHttpConnectStatus(deviceId, remoteIp)
            }
            else -> {
                code = 404
                JSONObject().put("status", "denied")
                    .put("error", "not found")
            }
        }
        val payload = response.toString()
            .toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code " +
            (if (code == 200) "OK" else "Not Found") +
            "\r\nContent-Type: application/json" +
            "\r\nContent-Length: ${payload.size}" +
            "\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().apply {
            write(head.toByteArray(Charsets.UTF_8))
            write(payload)
            flush()
        }
    }

    // ------------------------------------------------------------------
    // Loops
    // ------------------------------------------------------------------

    private fun startLoop(name: String, body: () -> Unit) {
        val thread = Thread({
            try {
                body()
            } catch (e: InterruptedException) {
                Log.i(TAG, "Loop $name interrupted")
            } catch (e: Exception) {
                Log.e(TAG, "Loop $name crashed", e)
            }
        }, "mydesk-$name").apply { isDaemon = true }
        synchronized(threads) { threads.add(thread) }
        thread.start()
    }

    private fun ensureBaseLoops() {
        if (!running.compareAndSet(false, true)) return
        startLoop("presence") { presenceLoop() }
        startLoop("connect-listen") { connectListenLoop() }
        startLoop("connect-http") { connectHttpLoop() }
    }

    // Voice Wake delete (rn, 28 Dec 2026): Settings
    // rows aur saare entry point gaye, wake hamesha
    // band hai. Pehle on raha ho to pref yahin false
    // karke listener rok do — chhupa mic kabhi nahi
    // sunta. WakeListener code dormant rakha hai
    // (compile/protocol), yahan se kabhi start nahi
    // hota.
    private var wakeListener: WakeListener? = null

    private fun refreshWakeListener() {
        try {
            Hub.prefs(this).edit().putBoolean(
                WakePhrase.PREF_ENABLED, false).apply()
        } catch (_: Exception) {}
        wakeListener?.stop()
        wakeListener = null
        AppState.setWakeListening(false)
    }

    private val macLoopsStarted = AtomicBoolean(false)
    private val pcLoopStarted = AtomicBoolean(false)

    private fun ensureSyncLoops() {
        // Bluetooth fallback (rn): Wi-Fi na ho to bhi connect,
        // file/notification/call/clipboard sab chale, internet
        // bilkul na chahiye. Phone MyDesk Bluetooth service
        // sunta hai, Mac khud judta hai.
        try { BtLink.ensureStarted(this) } catch (_: Exception) {}
        // v1.0.10: pehle sirf Mac pin par loops chalte
        // the — sirf Windows PC paired ho to background
        // mein kuch bhi nahi sunta tha (storage/search
        // PC se app band hone par kabhi jawab nahi).
        if (!Hub.hasValidPin(this) &&
            !Hub.hasValidPcPin(this)) return
        syncRunning.set(true)
        if (Hub.hasValidPin(this) &&
            macLoopsStarted.compareAndSet(false, true)) {
            startLoop("commands") { commandLoop() }
            startLoop("call-commands") { callCommandLoop() }
            startLoop("device-report") { deviceReportLoop() }
            startLoop("media-report") { mediaReportLoop() }
            startLoop("clipboard-poll") { clipboardPollLoop() }
            startLoop("ping") { pingLoop() }
        }
        if (pcLoopStarted.compareAndSet(false, true))
            startLoop("pc-commands") { pcCommandLoop() }
    }

    /**
     * Windows PC ke command background mein (v1.0.10).
     * Pehle PC poll sirf MainActivity mein tha — app
     * band ho to PC se Phone Storage / Universal
     * Search / Second Monitor ka command queue mein
     * pada rehta tha, jawab kabhi nahi jaata tha.
     * App saamne ho to UI poll hi PC queue ka malik
     * hai (stats wahi sambhalta hai), isliye ye loop
     * tab rukta hai; app band hote hi ye sambhalta
     * hai. Storage/search ka jawab usi PC ko jaata
     * hai jisne maanga, Mac ko nahi.
     */
    private var pcFailCountSvc = 0
    private var pcLastOkSvc = 0L
    private val pcLatencySvc = mutableListOf<Long>()
    private fun pcCommandLoop() {
        while (syncRunning.get()) {
            try {
                val host = Hub.pcIp(this)
                val code = Hub.pcPin(this)
                if (AppState.uiVisible || host.isBlank() ||
                    !Hub.isValidSecret(code) ||
                    host == Hub.ip(this)) {
                    sleepInterruptibly(1_000L)
                    continue
                }
                val t0 = System.nanoTime()
                val (ok, name) = Hub.pingAt(host,
                    Hub.pcPort(this), code,
                    timeoutMs = 2000, lite = true)
                if (!ok) {
                    pcFailCountSvc++
                    if (AppState.pcConnected &&
                        (pcFailCountSvc >= 3 ||
                         System.currentTimeMillis() -
                             pcLastOkSvc > 10_000)) {
                        AppState.pcConnected = false
                        AppState.pcLatencyMs = -1
                        synchronized(pcLatencySvc) {
                            pcLatencySvc.clear() }
                        AppState.notifyChanged()
                    }
                    sleepInterruptibly(3_000L)
                    continue
                }
                pcFailCountSvc = 0
                pcLastOkSvc = System.currentTimeMillis()
                AppState.pcConnected = true
                synchronized(pcLatencySvc) {
                    pcLatencySvc.add(
                        (System.nanoTime() - t0) / 1_000_000)
                    while (pcLatencySvc.size > 3)
                        pcLatencySvc.removeAt(0)
                    AppState.pcLatencyMs =
                        pcLatencySvc.sorted()[
                            pcLatencySvc.size / 2]
                }
                if (name.isNotBlank() && name != "Computer")
                    AppState.pcName = name
                val commands = Hub.pollCommandsFrom(
                    host, Hub.pcPort(this), code,
                    waitMs = 8_000)
                for (cmd in commands) {
                    if (!syncRunning.get()) break
                    try {
                        handlePcCommand(cmd.action, cmd.data)
                    } catch (e: Exception) {
                        Log.e(TAG, "PC command " +
                            "${cmd.action} failed", e)
                    }
                }
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "PC command poll failed", e)
                sleepInterruptibly(2_000L)
            }
        }
    }

    private fun handlePcCommand(
        action: String, data: JSONObject
    ) {
        when (action) {
            // Stats UI poll ka kaam hai; background
            // mein purane jawab chup-chaap chhodo.
            "mac_status", "task_manager" -> {
                parsePct(data, "cpu")?.let {
                    AppState.pcCpu = it }
                parsePct(data, "gpu")?.let {
                    AppState.pcGpu = it }
                parsePct(data, "ram")?.let {
                    AppState.pcRam = it }
                parsePct(data, "battery")?.let {
                    AppState.pcBattery = it }
                if (!data.isNull("charging"))
                    AppState.pcCharging =
                        data.optBoolean("charging", false)
                val st = data.optString("storage")
                if (st.isNotBlank())
                    AppState.pcStorage = st
                parsePct(data, "disk")?.let {
                    AppState.pcDiskPct = it
                    AppState.pcStoragePct = it }
                val u = data.optLong("storage_used", -1)
                val t = data.optLong("storage_total", -1)
                if (u >= 0 && t > 0)
                    AppState.pcStoragePct =
                        (u * 100 / t).toInt()
                if (data.has("appVersion"))
                    AppState.pcVersion =
                        data.optString("appVersion")
                AppState.pcStatusAt =
                    System.currentTimeMillis()
                AppState.notifyChanged()
            }
            "phone_files_request" -> executor.execute {
                sendPhoneStorageList(
                    stringField(data, "", "path"), "pc")
            }
            "phone_file_request" -> executor.execute {
                sendPhoneStorageFile(
                    stringField(data, "", "path"),
                    stringField(data, "", "name",
                        "fileName"),
                    data.optBoolean("preview", false),
                    "pc")
            }
            // PC control ka asal result (rn PC bug):
            // pehle desktop_result PC se aakar ignore
            // ho jaata tha, phone jhoothi success
            // dikhata tha. Ab asal message dikhega.
            "desktop_result" -> {
                val message = stringField(data, "",
                    "message", "text")
                    .ifBlank { "Done on Windows PC" }
                AppState.setLiveStatus(message)
                AppState.notifyChanged()
                toast(message)
            }
            "second_monitor_open" ->
                openSecondMonitorOnPhone("pc")
            "second_monitor_close" -> {
                AppState.secondMonitorCloseAt =
                    System.currentTimeMillis()
                cancelNotification(
                    SECOND_MONITOR_NOTIFICATION_ID)
                AppState.setLiveStatus(
                    "Second monitor is off")
                AppState.notifyChanged()
            }
            else -> DesktopCommandDispatch.handle(
                this, "pc", action, data)
        }
    }

    private fun sleepInterruptibly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        }
    }

    private fun deviceName(): String {
        val global = try {
            Settings.Global.getString(contentResolver, "device_name")
        } catch (e: Exception) {
            null
        }
        return global?.takeIf { it.isNotBlank() } ?: Build.MODEL
    }

    private fun presenceLoop() {
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket().apply { broadcast = true }
            while (running.get()) {
                try {
                    val payload = JSONObject()
                        .put("app", "MyDeskPhone")
                        .put("platform", "android")
                        .put("port", CONNECT_HTTP_PORT)
                        .put("deviceId", Hub.deviceId(this@SyncService))
                        .put("name", deviceName())
                        .put("model", Build.MODEL)
                        .toString()
                        .toByteArray(Charsets.UTF_8)
                    for (address in broadcastAddresses()) {
                        try {
                            socket.send(
                                DatagramPacket(payload, payload.size, address, PRESENCE_PORT)
                            )
                        } catch (e: Exception) {
                            Log.w(TAG, "Presence broadcast to $address failed", e)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Presence broadcast failed", e)
                }
                sleepInterruptibly(1_000L)
            }
        } finally {
            socket?.close()
        }
    }

    private fun broadcastAddresses(): List<InetAddress> {
        val addresses = mutableListOf<InetAddress>()
        try {
            addresses.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
        }
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val networkInterface = interfaces.nextElement()
                if (!networkInterface.isUp || networkInterface.isLoopback) continue
                for (interfaceAddress in networkInterface.interfaceAddresses) {
                    interfaceAddress.broadcast?.let { addresses.add(it) }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Reading broadcast addresses failed", e)
        }
        return addresses.distinctBy { it.hostAddress }
    }

    private fun connectListenLoop() {
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket(CONNECT_LISTEN_PORT).apply {
                reuseAddress = true
                soTimeout = 2_000
            }
            val buffer = ByteArray(4096)
            while (running.get()) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (e: java.net.SocketTimeoutException) {
                    continue
                } catch (e: Exception) {
                    if (running.get()) {
                        Log.w(TAG, "Connect-request listen failed", e)
                        sleepInterruptibly(1_000L)
                    }
                    continue
                }
                try {
                    val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val json = JSONObject(text)
                    if (json.optString("app") != "MyDesk") continue
                    val code = json.optString("code").trim()
                    if (!Hub.isValidSecret(code)) {
                        Log.w(TAG, "Ignoring legacy connect " +
                            "request without a valid secret")
                        continue
                    }
                    val name = json.optString("name")
                        .ifBlank { "MacBook" }
                    val ip = json.optString("ip").ifBlank {
                        packet.address?.hostAddress.orEmpty()
                    }
                    val port = json.optInt("port", 8765)
                    if (ip.isBlank()) continue
                    // Already paired with this exact Mac:
                    // nothing to ask.
                    if (Hub.hasValidPin(this) &&
                        Hub.ip(this) == ip &&
                        Hub.pin(this) == code) {
                        continue
                    }
                    // Legacy Mac request: same Allow/Deny
                    // prompt, secret never shown. Allow
                    // stores it as the pairing secret so
                    // the old Mac keeps working.
                    val legacyId = "legacy-$ip"
                    saveConnectRequest(legacyId, JSONObject()
                        .put("name", name)
                        .put("platform", "mac")
                        .put("ip", ip).put("port", port)
                        .put("status", "pending")
                        .put("token", code)
                        .put("at", System.currentTimeMillis()))
                    showConnectPrompt(name, ip, port, legacyId, "mac")
                } catch (e: Exception) {
                    Log.w(TAG, "Ignoring malformed connect request", e)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not listen for connect requests on $CONNECT_LISTEN_PORT", e)
            AppState.setLiveStatus(
                "Could not listen for Mac connection requests. " +
                    "Check Wi-Fi and restart MyDesk."
            )
            AppState.notifyChanged()
        } finally {
            socket?.close()
        }
    }

    @Volatile private var lastBrowserTabLaunchUrl = ""
    @Volatile private var lastBrowserTabLaunchAt = 0L

    private fun commandLoop() {
        while (syncRunning.get() &&
            macLoopsStarted.get()) {
            try {
                val commands = Hub.pollCommandsLong(this, "phone", 20_000L)
                // Desktop se tab aaya ho aur app saamne
                // na ho to Browser ke liye app kholo;
                // MainActivity page kholkar ack karega.
                // Background start block ho jaye to tab
                // queue me rehta hai (ack nahi gaya),
                // app khulte hi khul jayega.
                val pendingTab = AppState.peekBrowserTab()
                if (pendingTab != null &&
                        !AppState.uiVisible) {
                    val now = System.currentTimeMillis()
                    if (pendingTab.second !=
                            lastBrowserTabLaunchUrl ||
                            now - lastBrowserTabLaunchAt >
                            15_000L) {
                        lastBrowserTabLaunchUrl =
                            pendingTab.second
                        lastBrowserTabLaunchAt = now
                        openMainActivity("open_browser_tab")
                    }
                }
                if (commands.isEmpty()) {
                    sleepInterruptibly(100L)
                    continue
                }
                for (command in commands) {
                    if (!syncRunning.get()) break
                    try {
                        handleCommand(command.action, command.data)
                    } catch (e: Exception) {
                        Log.e(TAG, "Handling command ${command.action} failed", e)
                        AppState.setLiveStatus(
                            "Command ${command.action} failed: ${e.message ?: "unknown error"}"
                        )
                        AppState.notifyChanged()
                    }
                }
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Command poll failed", e)
                sleepInterruptibly(2_000L)
            }
        }
    }

    private fun callCommandLoop() {
        while (syncRunning.get() &&
            macLoopsStarted.get()) {
            try {
                val commands = Hub.pollCallCommandsLong(this, 20_000L)
                if (commands.isEmpty()) {
                    sleepInterruptibly(100L)
                    continue
                }
                for (action in commands) {
                    try {
                        handleCallCommand(action.trim())
                    } catch (e: Exception) {
                        Log.e(TAG, "Call command $action failed", e)
                        reportCallError(action, e.message ?: "Call command failed")
                    }
                }
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Call command poll failed", e)
                sleepInterruptibly(2_000L)
            }
        }
    }

    private fun deviceReportLoop() {
        var tick = 0
        while (syncRunning.get() &&
            macLoopsStarted.get()) {
            try {
                val report = buildDeviceReport()
                Hub.reportDevice(this, report)
                // PC ko bhi wahi report (hotspot data
                // usage/speed PC par bhi dikhe). Alag
                // thread: PC slow ho to Mac report na ruke.
                if (AppState.pcConnected) {
                    executor.execute {
                        try {
                            Hub.reportDeviceToPc(
                                this@SyncService, report)
                        } catch (_: Exception) {}
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Device report failed", e)
            }
            // Call Live status (rn, 25 Dec 02:27): chalti call
            // har second jaanchi jaye, har 3 s Mac ko dobara
            // report ho — ek report chootne se Live status
            // gayab nahi hoga, poori call tak dikhega.
            try { pollCallStateFallback() } catch (_: Exception) {}
            // System DND bahar se badla ho to Mac/PC
            // sync (broadcast choot jaye to ye pakdega).
            try { DndSync.checkSystemChanged(this) }
            catch (_: Exception) {}
            // Har ~10 second: notification listener zinda hai
            // ya nahi (ColorOS maar deta hai) + pending
            // notification Mac ko dobara bhejo.
            if (++tick % 10 == 0) {
                try { NotifListener.ensureBound(this) }
                catch (_: Exception) {}
                // Callback chup ho (ColorOS) to bhi khade
                // notification Mac jayein (rn: WhatsApp samet
                // koi notification Mac show nahi ho raha tha).
                try { NotifListener.sweepActive(this) }
                catch (_: Exception) {}
                try { Hub.flushPendingNotifications(this) }
                catch (_: Exception) {}
                // Call state (rn: calling feature dikha hi nahi):
                // permission baad mein mili ho to listener ab
                // jud jaye; ColorOS callback chup ho to asal
                // haalat poll karke Mac ko batao; chalti call
                // har 10 s dobara report ho taaki ek fail hua
                // report Mac ko andha na rakhe.
                try { registerPhoneListenerIfNeeded() }
                catch (_: Exception) {}
            }
            sleepInterruptibly(1_000L)   // saare status live: 1 s
        }
    }

    private fun mediaReportLoop() {
        while (syncRunning.get() &&
            macLoopsStarted.get()) {
            try {
                reportMediaIfChanged()
            } catch (e: Exception) {
                Log.w(TAG, "Media report failed", e)
            }
            sleepInterruptibly(500L)   // media status live: 500 ms
        }
    }

    private fun clipboardPollLoop() {
        while (syncRunning.get() &&
            macLoopsStarted.get()) {
            try {
                if (AppState.autoClipboardSyncEnabled(this)) {
                    val remote = Hub.getClip(this)?.trim().orEmpty()
                    if (remote.isNotEmpty() &&
                        remote != lastAppliedClip &&
                        remote != lastSentClip &&
                        remote != currentClipboardText()
                    ) {
                        lastAppliedClip = remote
                        mainHandler.post {
                            try {
                                val clipboard =
                                    getSystemService(Context.CLIPBOARD_SERVICE)
                                        as ClipboardManager
                                clipboard.setPrimaryClip(
                                    ClipData.newPlainText("MyDesk", remote)
                                )
                            } catch (e: Exception) {
                                Log.e(TAG, "Setting phone clipboard failed", e)
                            }
                        }
                        AppState.addClipboardHistory(this, remote)
                        AppState.setLiveStatus("Clipboard received from MacBook")
                        AppState.notifyChanged()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Clipboard poll failed", e)
            }
            sleepInterruptibly(500L)
        }
    }

    private val latencySamples = ArrayDeque<Long>()

    private fun pingLoop() {
        while (syncRunning.get() &&
            macLoopsStarted.get()) {
            try {
                val pingStartedAt = System.nanoTime()
                // 1.0.9 latency: halka lite ping, bhaari
                // full ping se latency nahi naapte.
                val ok = Hub.pingLite(this)
                val message = ""
                // rn (27 Dec 2026): latency 1-5 ms ke paas
                // rahe. Ek akela ping Wi-Fi spike se 30-40 ms
                // dikha deta tha; aakhri 3 ping ka median asal
                // sthiti ke zyada paas hai. Jhoothi kam
                // reading kabhi nahi — median bhi asal
                // measured values se hi banta hai.
                AppState.latencyMs = if (ok) {
                    val sample =
                        (System.nanoTime() - pingStartedAt) / 1_000_000
                    latencySamples.addLast(sample)
                    while (latencySamples.size > 3)
                        latencySamples.removeFirst()
                    latencySamples.sorted()[latencySamples.size / 2]
                } else {
                    latencySamples.clear()
                    -1L
                }
                if (ok) {
                    if (!lastPingOk) {
                        wallpaperAttemptedForConnection = false
        wallpaperSentForConnection = false
                        AppState.setLiveStatus(
                            if (AppState.transport == "Bluetooth")
                                "Connected to ${AppState.macName.ifBlank { "MacBook" }} " +
                                    "by Bluetooth — no Wi-Fi or " +
                                    "internet needed. Screen will " +
                                    "be slow; clipboard, " +
                                    "notifications, calls, media " +
                                    "and files work."
                            else
                                "Connected to ${AppState.macName.ifBlank { "MacBook" }}"
                        )
                    }
                    lastPingOk = true
                    AppState.connected = true
                    // Wallpaper connected state mein Mac phone section
                    // mein dikhna hai (rn): ek baar fail ho jaye to
                    // har 20 s mein dobara try, jab tak pahunch na jaye.
                    if (!wallpaperSentForConnection &&
                        System.currentTimeMillis() - wallpaperLastAttemptAt > 20_000L) {
                        wallpaperAttemptedForConnection = true
                        wallpaperLastAttemptAt = System.currentTimeMillis()
                        executor.execute { sendPhoneWallpaper() }
                    }
                } else {
                    if (lastPingOk) {
                        AppState.setLiveStatus(
                            "Connection to MacBook lost. Trying to reconnect…"
                        )
                    }
                    lastPingOk = false
                    AppState.connected = false
                    maybeWakeMac()
                    maybeAutoReconnect()
                }
                if (message.isNotBlank() && !ok) {
                    Log.w(TAG, "Ping failed: $message")
                }
                AppState.notifyChanged()
            } catch (e: Exception) {
                Log.w(TAG, "Ping loop failed", e)
            }
            sleepInterruptibly(1_000L)   // latency/connected live: 1 s
        }
    }

    private fun maybeWakeMac() {
        val now = System.currentTimeMillis()
        if (now - lastWakeAttemptAt < 60_000L) return
        lastWakeAttemptAt = now
        try {
            Hub.sendWakeOnLan(this)
        } catch (e: Exception) {
            Log.w(TAG, "Auto-reconnect packet failed", e)
        }
    }

    /**
     * The Mac's IP may have changed (DHCP). Discover MyDesk computers on
     * the LAN and try each with the saved pairing secret; keep the first
     * address that answers a ping, otherwise restore the old address.
     */
    private fun maybeAutoReconnect() {
        if (!AppState.getBool(this, "auto_connect", true)) return
        val now = System.currentTimeMillis()
        if (now - lastReconnectAttemptAt < 15_000L) return
        lastReconnectAttemptAt = now
        val savedPin = Hub.pin(this)
        if (!Hub.isValidSecret(savedPin)) return
        val originalIp = Hub.ip(this)
        val originalPort = Hub.port(this)
        val originalName = AppState.macName
        val candidates = try {
            Hub.discover(this)
        } catch (e: Exception) {
            Log.w(TAG, "Discovery for auto-reconnect failed", e)
            emptyList()
        }.filter {
            // Mac auto-reconnect sirf Mac ko: Windows
            // platform wala ya PC slot wala address kabhi
            // Mac slot mein nahi (v6.10).
            it.ip.isNotBlank() && it.ip != originalIp &&
                it.platform != "windows" &&
                it.ip != Hub.pcIp(this)
        }
        if (candidates.isEmpty()) return
        val ordered = candidates.sortedByDescending {
            originalName.isNotBlank() && it.name.equals(originalName, ignoreCase = true)
        }
        for (candidate in ordered) {
            if (!syncRunning.get()) return
            // Pehle bina save kiye pingAt se verify karo;
            // purana tareeka candidate IP Mac slot mein
            // save karke ping karta tha, jisse beech mein
            // Mac commands galat device ko ja sakte the.
            val (ok, _) = try {
                Hub.pingAt(candidate.ip, candidate.port,
                    savedPin, timeoutMs = 2000)
            } catch (e: Exception) {
                false to (e.message ?: "")
            }
            if (ok) {
                Hub.save(this, candidate.ip, savedPin,
                    candidate.port)
                AppState.macName = candidate.name.ifBlank { originalName }
                AppState.connected = true
                lastPingOk = true
                wallpaperAttemptedForConnection = false
        wallpaperSentForConnection = false
                AppState.setLiveStatus("Reconnected to ${AppState.macName}")
                AppState.notifyChanged()
                Log.i(TAG, "Auto-reconnected at ${candidate.ip}:${candidate.port}")
                return
            }
        }
        Log.w(TAG, "Auto-reconnect found no reachable Mac; kept $originalIp")
    }

    // ------------------------------------------------------------------
    // Desktop commands (target "phone")
    // ------------------------------------------------------------------

    private fun handleCommand(action: String, data: JSONObject) {
        val json: JSONObject? = data
        // Universal Search / Notes / camera (v1.0.9):
        // Mac aur PC dono ka ek hi dispatch. file_ready
        // sirf pending search-copy match ho tab yahan
        // rukta hai, warna neeche purana download.
        if (action in setOf(
                "file_search_results", "file_search_request",
                "file_search_copy_result",
                "file_search_send_result",
                "file_search_reveal_result",
                "file_reveal",
                "note_upsert", "note_delete",
                "notes_list", "notes_request",
                "camera_webcam_start", "camera_webcam_stop",
                "dnd_toggle", "dnd_set", "dnd_state",
                "set_dnd", "do_not_disturb", "dnd_sync",
                "file_ready") &&
            DesktopCommandDispatch.handle(
                this, "mac", action, data)
        ) return
        when (action) {
            "second_monitor_open" -> openSecondMonitorOnPhone()
            "second_monitor_close" -> {
                AppState.secondMonitorCloseAt =
                    System.currentTimeMillis()
                cancelNotification(SECOND_MONITOR_NOTIFICATION_ID)
                AppState.setLiveStatus("Second monitor is off")
                AppState.notifyChanged()
            }
            "transfer_cancel" -> AppState.requestTransferCancel()
            "find_phone" -> startFindPhone()
            "find_phone_stop" -> stopFindPhone()
            "open_link" -> openLink(stringField(json, "", "url", "link"))
            "media_play" -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
            "media_pause" -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
            "media_toggle" -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            "media_next" -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
            "media_prev" -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            "media_seek" -> mediaSeek(
                longField(json, "", "positionMs", "position", "ms")
            )
            "open_notif_access" -> {
                // Hamesha settings kholo (rn: Mac par Allow dabane
                // se kuch hota hi nahi tha). Access on ho par
                // listener juda na ho to wahi page par MyDesk
                // band karke dobara on karna hi asal ilaaj hai —
                // pehle ye rasta band tha, isliye notification
                // atke rehte the.
                val access = NotifListener.hasAccess(this)
                val connected = NotifListener.isConnected()
                AppState.setLiveStatus(
                    if (!access)
                        "Allow Notification Access for MyDesk so " +
                            "notifications reach the MacBook"
                    else if (!connected)
                        "Notification Access is on but not connected. " +
                            "Turn MyDesk off and on again on the page " +
                            "that opens."
                    else
                        "Notifications are connected. If they still " +
                            "do not reach the Mac, turn MyDesk off " +
                            "and on again on the page that opens.")
                AppState.notifyChanged()
                openSettingsOrNotify(
                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
                    "Allow Notification Access",
                    "Tap to open Notification Access. Turn MyDesk " +
                        "off and on again so notifications reach " +
                        "the MacBook.")
            }
            "media_vol_up" -> adjustMusicVolume(AudioManager.ADJUST_RAISE)
            "media_vol_down" -> adjustMusicVolume(AudioManager.ADJUST_LOWER)
            // Dono naam: purana Mac "media_volume_set" bhejta tha,
            // phone sirf "volume_set" samajhta tha — exact % set
            // kabhi hua hi nahi.
            "volume_set", "media_volume_set" -> setMusicVolumePercent(
                intField(json, "", "percent", "volume", "value")
            )
            // DND (rn v1.0.9): upar DesktopCommandDispatch
            // sambhalta hai — Mac se aaye to phone par
            // lage, PC ko aage jaye. Yahan branch nahi.
            "ringer_cycle" -> cycleRingerMode()
            "bluetooth_toggle" -> setBluetooth(boolField(json, "", "on", "enabled"))
            "autorotate_toggle" -> setAutoRotate(boolField(json, "", "on", "enabled"))
            // Auto screenshot file band (rn): preview/mirroring se
            // photo file bankar Mac/phone kahin send/save nahi
            // hogi. Sirf rn ke Send file/folder se file jayegi.
            "phone_screenshot", "screenshot_ready" ->
                Log.i(TAG, "Auto screenshot command ignore: $action")
            "file_ready" -> executor.execute {
                downloadToDownloads(stringField(json, "", "name", "fileName"))
            }
            "phone_files_request" -> executor.execute {
                sendPhoneStorageList(
                    stringField(json, "", "path"))
            }
            "phone_file_request" -> executor.execute {
                sendPhoneStorageFile(
                    stringField(json, "", "path"),
                    stringField(json, "", "name", "fileName"),
                    json?.optBoolean("preview", false) ?: false)
            }
            "notification_dismiss" -> executor.execute {
                NotifListener.dismiss(
                    stringField(json, "", "key"))
            }
            "open_all_files_access" -> {
                // Mac storage view se ek-tap permission route.
                AppState.setLiveStatus(
                    "Allow All Files Access for MyDesk so the " +
                        "Mac can browse this phone's storage")
                AppState.notifyChanged()
                val intent = if (Build.VERSION.SDK_INT >= 30)
                    Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        android.net.Uri.parse("package:$packageName"))
                else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.parse("package:$packageName"))
                openSettingsOrNotify(intent,
                    "Allow All Files Access",
                    "Tap to allow MyDesk so the Mac can browse " +
                        "this phone's storage and download files.")
            }
            "set_call_control" -> {
                // Mac Settings toggle (rn): phone wala bhi badle.
                val enabled = json?.optBoolean("enabled", true) ?: true
                AppState.setBool(this, "call_control", enabled)
                lastCallReport = null
                AppState.setLiveStatus(
                    "Call control from Mac " +
                        if (enabled) "on" else "off")
                AppState.notifyChanged()
                reportCallStateOnce(callStateNow, callNumberNow)
                executor.execute {
                    try {
                        Hub.reportDevice(this, buildDeviceReport())
                    } catch (_: Exception) {}
                }
            }
            "open_call_permissions" -> {
                // Mac call card se ek-tap permission route (rn):
                // seedha permission dialog khule, app-settings
                // mein bhatakna na pade.
                promptMainActivityPermission(
                    "call_permissions",
                    "Allow call control",
                    "Tap to allow the Phone permissions so calls " +
                        "can be answered and dialled from the Mac.")
            }
            "open_second_monitor_permissions" -> {
                promptMainActivityPermission(
                    "second_monitor_permissions",
                    "Second monitor",
                    "Tap to allow full-screen opening and " +
                        "display over other apps so the phone " +
                        "opens by itself from the Mac.")
            }
            "phone_contacts_request" -> executor.execute {
                sendPhoneContacts()
            }
            "phone_recents_request" -> executor.execute {
                sendPhoneRecents()
            }
            "notification_reply" -> executor.execute {
                // Mac se WhatsApp/app reply (rn): asal
                // notification action se bhejo, nateeja Mac
                // ko wapas — gaya ya saaf wajah.
                val key = stringField(json, "", "key")
                val text = stringField(json, "", "text")
                val error = NotifListener.reply(
                    this, key, text,
                    stringField(json, "", "package"),
                    stringField(json, "", "title"),
                    stringField(json, "", "textBody"))
                AppState.setLiveStatus(
                    if (error.isEmpty()) "Reply sent"
                    else error)
                AppState.notifyChanged()
                try {
                    Hub.sendCommandDetailed(this, "desktop",
                        "notification_reply_result",
                        JSONObject().put("key", key)
                            .put("ok", error.isEmpty())
                            .put("error", error))
                } catch (_: Exception) {}
            }
            "apps_list_request" -> executor.execute { sendAppsList() }
            "app_launch" -> launchApp(stringField(json, "", "package", "packageName"))
            "mirror_start" -> {
                val session = stringField(json, "", "session")
                if (session.isNotBlank()) AppState.mirrorSession = session
                // Poora trace (rn: Allow prompt aaya hi nahi):
                // command phone tak pahuncha ye Mac ko turant batao,
                // phir prompt ki koshish + Accessibility fallback
                // saath-saath, taaki preview blank na rahe.
                AppState.mirrorRequestedAt = System.currentTimeMillis()
                Log.i(TAG, "mirror_start command received from Mac")
                if (MirrorService.isRunning()) {
                    executor.execute {
                        Hub.sendCommandDetailed(this, "desktop",
                            "mirror_status", JSONObject()
                                .put("status", "started")
                                .put("state", "started")
                                .put("mode", "mediaprojection")
                                .put("session", AppState.mirrorSession)
                                .put("trace", "command_received"))
                    }
                } else {
                    AppState.setMirror("waiting_allow", "")
                    executor.execute {
                        Hub.sendCommandDetailed(this, "desktop",
                            "mirror_status", JSONObject()
                                .put("status", "command_received")
                                .put("state", "command_received")
                                .put("session", AppState.mirrorSession)
                                .put("trace", "command_received")
                                .put("diag", mirrorPermissionDiag())
                                .put("message",
                                    "Command reached the phone. Tap Allow on the " +
                                    "phone if it asks. The Accessibility " +
                                    "preview is running meanwhile."))
                    }
                    // Dobara mirror_start (window auto-retry) par
                    // Allow prompt baar-baar na khule: 30s ke andar
                    // ek hi prompt. Fallback neeche phir bhi chalega.
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastMirrorPromptAt > 30000L) {
                        lastMirrorPromptAt = nowMs
                        promptMainActivityPermission(
                            "mirror",
                            "Show phone screen on Mac",
                            "Tap to Allow — your phone screen will show on the MacBook."
                        )
                    } else {
                        Log.i(TAG, "Mirror Allow prompt already shown recently; not re-prompting")
                    }
                    // Prompt na dikhe to bhi screen dikhe: fallback
                    // turant shuru, MediaProjection aate hi band.
                    AccessibilityMirror.start(this,
                        "mirror_start command from Mac")
                }
            }
            "mirror_stop" -> {
                // Purane session ka stop naye session ko na roke.
                val stopSession = stringField(json, "", "session")
                if (stopSession.isNotBlank() &&
                    AppState.mirrorSession.isNotBlank() &&
                    stopSession != AppState.mirrorSession) {
                    Log.i(TAG, "Purane session ka mirror_stop ignore")
                } else {
                    // Allow prompt notification bhi hatao, warna
                    // baad mein tap karke sharing phir shuru ho jati.
                    try {
                        getSystemService(NotificationManager::class.java)
                            ?.cancel(PROMPT_NOTIFICATION_ID)
                    } catch (_: Exception) {}
                    MirrorService.stop(this)
                    AppState.setMirror("stopped", "")
                    AppState.mirrorRequestedAt = 0L
                }
            }
            "mirror_input" -> handleMirrorInput(json, "")
            "mac_status" -> handleMacStatus(json)
            "task_manager" -> handleTaskManager(json)
            "mac_levels" -> handleMacLevels(json)
            "mac_media" -> handleMacMedia(json)
            "mac_wallpaper" -> executor.execute {
                saveMacWallpaper(stringField(json, "", "image", "wallpaper"))
            }
            "desktop_result" -> {
                val message = stringField(json, "", "message", "text")
                    .ifBlank { "Done on MacBook" }
                AppState.setLiveStatus(message)
                AppState.notifyChanged()
                toast(message)
            }
            "disconnect" -> handleDisconnect()
            else -> Log.w(TAG, "Ignoring unknown desktop command: $action")
        }
    }

    private fun handleDisconnect() {
        showSimpleNotification(
            FILE_NOTIFICATION_ID + 10,
            "Disconnected from Mac",
            "New pairing needed. Tap Connect on the MacBook " +
                "and tap Allow here, or scan the QR code on " +
                "the MacBook."
        )
        enterWaitingForPairing(
            "Disconnected from Mac — new pairing needed")
    }

    /**
     * Disconnect ke baad new pairing (rn): sync loops band, purani
     * pairing clear, lekin presence + connect-listen chalte rehte
     * hain taaki Mac ka Wi-Fi auto-discovery phone ko detect kare
     * aur Connect · One tap par Allow notification aaye. New
     * pairing hote hi auto sync dono taraf khud resume hoga.
     */
    private fun enterWaitingForPairing(message: String) {
        // Sirf Mac loops band (v1.0.10): PC paired ho
        // to uska background loop (storage/search)
        // Mac disconnect se nahi rukna chahiye.
        macLoopsStarted.set(false)
        if (!Hub.hasValidPcPin(this))
            syncRunning.set(false)
        Hub.clearPin(this)
        AppState.connected = false
        // Stale Task Manager values disconnected par nahi.
        AppState.macCpu = -1; AppState.macGpu = -1
        AppState.macRam = -1; AppState.macDisk = -1
        AppState.taskProcessesJson = ""
        AppState.taskManagerAt = 0L
        AppState.macMediaTitle = ""
        AppState.macMediaArtist = ""
        AppState.macMediaPlaying = false
        AppState.macMediaPositionMs = -1L
        AppState.macMediaDurationMs = -1L
        lastPingOk = false
        hadMediaSession = false
        lastMediaSignature = null
        lastAlbumArtKey = null
        wallpaperAttemptedForConnection = false
        wallpaperSentForConnection = false
        MirrorService.stop(this)
        stopFindPhone()
        ensureBaseLoops()
        startInForeground()
        AppState.setLiveStatus(message)
        AppState.notifyChanged()
    }

    private fun openLink(url: String) {
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            val message = "Mac sent a link that is not a web link, so it was not opened."
            AppState.setLiveStatus(message)
            AppState.notifyChanged()
            toast(message)
            return
        }
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(trimmed))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            AppState.setLiveStatus("Link opened from MacBook")
        } catch (e: Exception) {
            Log.e(TAG, "Opening link failed", e)
            showSimpleNotification(
                PROMPT_NOTIFICATION_ID,
                "Link from MacBook",
                "Tap to open: $trimmed",
                Intent(Intent.ACTION_VIEW, Uri.parse(trimmed))
            )
            AppState.setLiveStatus("Tap the notification to open the link from MacBook")
        }
        AppState.notifyChanged()
    }

    // --- Media / volume -------------------------------------------------

    private fun audioManager(): AudioManager =
        getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private fun dispatchMediaKey(keyCode: Int) {
        val audio = audioManager()
        // Prefer the active media session; media keys are the fallback
        // when no session is visible (e.g. notification access is off).
        val controller = activeMediaController()
        val handled = try {
            when {
                controller == null -> false
                keyCode == KeyEvent.KEYCODE_MEDIA_PLAY -> {
                    controller.transportControls.play(); true
                }
                keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    controller.transportControls.pause(); true
                }
                keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    if (controller.playbackState?.state == PlaybackState.STATE_PLAYING) {
                        controller.transportControls.pause()
                    } else {
                        controller.transportControls.play()
                    }
                    true
                }
                keyCode == KeyEvent.KEYCODE_MEDIA_NEXT -> {
                    controller.transportControls.skipToNext(); true
                }
                keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                    controller.transportControls.skipToPrevious(); true
                }
                else -> false
            }
        } catch (e: Exception) {
            Log.w(TAG, "Media session control failed, falling back to media keys", e)
            false
        }
        if (!handled) {
            // Bina media session (Notification Access off) ke
            // KEYCODE_MEDIA_PLAY aksar ignore ho jata hai; asal
            // halat se ulta ho tabhi PLAY_PAUSE toggle bhejo —
            // paused gaana chalega, bajta gaana rukega, aur sahi
            // halat mein toggle galti se ulta nahi karega.
            val wantPlaying = when (keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY -> true
                KeyEvent.KEYCODE_MEDIA_PAUSE -> false
                else -> null
            }
            val sendCode = if (wantPlaying != null &&
                audio.isMusicActive != wantPlaying)
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE else keyCode
            val now = android.os.SystemClock.uptimeMillis()
            audio.dispatchMediaKeyEvent(
                KeyEvent(now, now, KeyEvent.ACTION_DOWN, sendCode, 0))
            audio.dispatchMediaKeyEvent(
                KeyEvent(now, now, KeyEvent.ACTION_UP, sendCode, 0))
        }
        // Mac par naya status turant jaye (play/pause icon, naam).
        lastMediaSignature = null
    }

    private fun activeMediaController(): MediaController? {
        val controllers = NotifListener.activeMediaControllers(this)
        return controllers.firstOrNull {
            it.playbackState?.state == PlaybackState.STATE_PLAYING
        } ?: controllers.firstOrNull { it.metadata != null }
            ?: controllers.firstOrNull()
    }

    private fun mediaSeek(positionMs: Long) {
        val controller = activeMediaController()
        if (controller == null) {
            val message =
                "Seek is not available: no active media session. " +
                    "Grant Notification Access to MyDesk and start playback on the phone."
            AppState.setLiveStatus(message)
            AppState.notifyChanged()
            sendToggleError("media_seek", message)
            return
        }
        try {
            controller.transportControls.seekTo(positionMs.coerceAtLeast(0L))
            lastMediaSignature = null
        } catch (e: Exception) {
            Log.e(TAG, "Media seek failed", e)
            sendToggleError("media_seek", "Seek failed: ${e.message ?: "unknown error"}")
        }
    }

    private fun musicVolumePercent(): Int {
        val audio = audioManager()
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val current = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        return round(current * 100f / max).toInt().coerceIn(0, 100)
    }

    private fun adjustMusicVolume(direction: Int) {
        // rn: har plus tap = sirf +10%, har minus tap = sirf -10%
        // (0-100 ke andar). Mac ab yehi relative command bhejta
        // hai, taaki purani/stale bar value se galat % set na ho.
        val delta = if (direction == AudioManager.ADJUST_RAISE) 10 else -10
        val snapped = (musicVolumePercent() + 5) / 10 * 10
        val target = (snapped + delta).coerceIn(0, 100)
        setMusicVolumePercent(target)
    }

    private fun setMusicVolumePercent(percent: Int) {
        val targetPercent = percent.coerceIn(0, 100)
        val audio = audioManager()
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val target = round(targetPercent * max / 100f).toInt().coerceIn(0, max)
        var failure: String? = null
        try {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        } catch (e: Exception) {
            Log.e(TAG, "Setting phone volume failed", e)
            failure = e.message
        }
        // Read-back verify: kuch phone (ColorOS) background se
        // setStreamVolume chup-chaap ignore kar dete hain.
        // Aisa ho to step-by-step adjust karke target tak jao.
        if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) != target) {
            try {
                var guard = 0
                while (audio.getStreamVolume(AudioManager.STREAM_MUSIC) != target &&
                    guard++ < max + 2) {
                    val cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                    audio.adjustStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        if (cur < target) AudioManager.ADJUST_RAISE
                        else AudioManager.ADJUST_LOWER, 0)
                    if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) == cur)
                        break
                }
            } catch (e: Exception) {
                Log.e(TAG, "Adjusting phone volume failed", e)
                failure = e.message
            }
        }
        val actualPercent = musicVolumePercent()
        val actual = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (actual != target) {
            // Saaf wajah batao, khamoshi nahi.
            val message = "Phone volume could not be set to " +
                "$targetPercent% (it is $actualPercent%)." +
                (failure?.let { " $it" } ?: "")
            AppState.setLiveStatus(message)
            AppState.notifyChanged()
            sendToggleError("volume_set", message)
            return
        }
        AppState.setLiveStatus("Phone volume $actualPercent%")
        AppState.notifyChanged()
        // Mac bar/Live status asal % se turant sync ho: media +
        // device report abhi bhejo, agle tick ka intezaar nahi.
        lastMediaSignature = null
        executor.execute {
            try { reportMediaIfChanged() } catch (_: Exception) {}
            try { Hub.reportDevice(this, buildDeviceReport()) }
            catch (_: Exception) {}
        }
    }

    // --- Toggles --------------------------------------------------------

    private fun notificationManager(): NotificationManager =
        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    // Ring / Mute cycle (rn): Vibrate feature removed.
    // Ye Mute, DND se alag hai (DND sync DndSync mein
    // hai): Mute bina DND ke — ring + notification
    // volume zero,
    // ringer mode NORMAL rehta hai. Android ka SILENT mode
    // kai phone par DND se juda hota hai, isliye woh rasta
    // istemal hi nahi hota.
    private fun storedRingerMode(): String {
        val audio = audioManager()
        // User ne khud phone se silent kiya ho to woh mute hai.
        if (audio.ringerMode == AudioManager.RINGER_MODE_SILENT)
            return "mute"
        val stored = Hub.prefs(this).getString("ringer_mode", "") ?: ""
        if (stored in listOf("ring", "mute")) return stored
        return "ring"
    }

    private fun applyRingerMode(mode: String): Boolean {
        val audio = audioManager()
        val prefs = Hub.prefs(this)
        try {
            when (mode) {
                "mute" -> {
                    // Pehle ki ring/notification volume yaad rakho
                    // taaki Ring par wapas wahi mile.
                    if (storedRingerMode() != "mute") {
                        prefs.edit()
                            .putInt("pre_mute_ring_vol",
                                audio.getStreamVolume(AudioManager.STREAM_RING))
                            .putInt("pre_mute_notif_vol",
                                audio.getStreamVolume(
                                    AudioManager.STREAM_NOTIFICATION))
                            .apply()
                    }
                    if (audio.ringerMode == AudioManager.RINGER_MODE_SILENT)
                        audio.ringerMode = AudioManager.RINGER_MODE_NORMAL
                    audio.setStreamVolume(AudioManager.STREAM_RING, 0, 0)
                    audio.setStreamVolume(
                        AudioManager.STREAM_NOTIFICATION, 0, 0)
                }
                else -> {
                    restoreRingVolumes()
                    audio.ringerMode = AudioManager.RINGER_MODE_NORMAL
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Applying ringer mode $mode failed", e)
            return false
        }
        prefs.edit().putString("ringer_mode", mode).apply()
        return storedRingerMode() == mode ||
            (mode == "mute" &&
                audio.getStreamVolume(AudioManager.STREAM_RING) == 0)
    }

    private fun restoreRingVolumes() {
        val audio = audioManager()
        val prefs = Hub.prefs(this)
        val ringMax = audio.getStreamMaxVolume(AudioManager.STREAM_RING)
        val notifMax =
            audio.getStreamMaxVolume(AudioManager.STREAM_NOTIFICATION)
        var ring = prefs.getInt("pre_mute_ring_vol", -1)
        var notif = prefs.getInt("pre_mute_notif_vol", -1)
        if (ring <= 0) ring = maxOf(1, ringMax * 7 / 10)
        if (notif <= 0) notif = maxOf(1, notifMax * 7 / 10)
        try {
            audio.setStreamVolume(
                AudioManager.STREAM_RING, ring.coerceAtMost(ringMax), 0)
            audio.setStreamVolume(AudioManager.STREAM_NOTIFICATION,
                notif.coerceAtMost(notifMax), 0)
        } catch (e: Exception) {
            Log.w(TAG, "Restoring ring volumes failed", e)
        }
    }

    private fun cycleRingerMode() {
        val next = if (storedRingerMode() == "ring") "mute" else "ring"
        if (!applyRingerMode(next)) {
            sendToggleError(
                "ringer_cycle",
                "Phone mode could not be changed to $next.")
            return
        }
        AppState.setLiveStatus("Ringer mode: $next")
        AppState.notifyChanged()
        executor.execute {
            try { Hub.reportDevice(this, buildDeviceReport()) }
            catch (_: Exception) {}
        }
    }

    private fun setBluetooth(on: Boolean?) {
        val adapter = bluetoothAdapter()
        if (adapter == null) {
            sendToggleError("bluetooth_toggle", "This phone has no Bluetooth adapter.")
            return
        }
        val targetOn = on ?: !adapter.isEnabled
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Android 13+ removed programmatic Bluetooth on/off for apps.
            val message =
                "Android 13 and above do not let apps switch Bluetooth " +
                    (if (targetOn) "on" else "off") +
                    ". Bluetooth settings have been opened on the phone."
            AppState.setLiveStatus(message)
            AppState.notifyChanged()
            sendToggleError("bluetooth_toggle", message)
            openSettingsOrNotify(
                Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
                "Bluetooth settings",
                "Tap to switch Bluetooth ${if (targetOn) "on" else "off"}."
            )
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !hasPermission(Manifest.permission.BLUETOOTH_CONNECT)
        ) {
            val message =
                "Bluetooth could not be changed: Nearby devices permission " +
                    "is not granted to MyDesk."
            AppState.setLiveStatus(message)
            AppState.notifyChanged()
            sendToggleError("bluetooth_toggle", message)
            return
        }
        try {
            @Suppress("DEPRECATION")
            val accepted = if (targetOn) adapter.enable() else adapter.disable()
            if (!accepted) {
                sendToggleError(
                    "bluetooth_toggle",
                    "Bluetooth ${if (targetOn) "on" else "off"} request was refused by Android."
                )
                return
            }
            AppState.setLiveStatus(
                "Bluetooth turning ${if (targetOn) "on" else "off"}…"
            )
            AppState.notifyChanged()
        } catch (e: SecurityException) {
            Log.e(TAG, "Bluetooth toggle blocked", e)
            sendToggleError(
                "bluetooth_toggle",
                "Bluetooth could not be changed: permission missing."
            )
        }
    }

    private fun bluetoothAdapter(): BluetoothAdapter? {
        return try {
            val manager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            @Suppress("DEPRECATION")
            val fallback = BluetoothAdapter.getDefaultAdapter()
            manager?.adapter ?: fallback
        } catch (e: Exception) {
            Log.w(TAG, "Reading Bluetooth adapter failed", e)
            null
        }
    }

    private fun bluetoothOn(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !hasPermission(Manifest.permission.BLUETOOTH_CONNECT)
        ) {
            return false
        }
        return try {
            bluetoothAdapter()?.isEnabled == true
        } catch (e: SecurityException) {
            false
        }
    }

    private fun setAutoRotate(on: Boolean?) {
        if (!Settings.System.canWrite(this)) {
            val message =
                "Auto-rotate could not be changed: MyDesk is not allowed to " +
                    "modify system settings. Grant it in system settings."
            AppState.setLiveStatus(message)
            AppState.notifyChanged()
            sendToggleError("autorotate_toggle", message)
            openSettingsOrNotify(
                Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS)
                    .setData(Uri.parse("package:$packageName")),
                "Allow modify system settings",
                "Tap to allow MyDesk to control auto-rotate from the MacBook."
            )
            return
        }
        val current = try {
            Settings.System.getInt(
                contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0
            ) == 1
        } catch (e: Exception) {
            false
        }
        val targetOn = on ?: !current
        try {
            Settings.System.putInt(
                contentResolver,
                Settings.System.ACCELEROMETER_ROTATION,
                if (targetOn) 1 else 0
            )
            AppState.setLiveStatus(if (targetOn) "Auto-rotate on" else "Auto-rotate off")
            AppState.notifyChanged()
        } catch (e: Exception) {
            Log.e(TAG, "Changing auto-rotate failed", e)
            sendToggleError("autorotate_toggle", "Auto-rotate could not be changed.")
        }
    }

    // --- Ring phone -----------------------------------------------------

    @Synchronized
    private fun startFindPhone() {
        stopFindPhoneLocked()
        val audio = audioManager()
        try {
            previousRingVolume = audio.getStreamVolume(AudioManager.STREAM_RING)
            audio.setStreamVolume(
                AudioManager.STREAM_RING,
                audio.getStreamMaxVolume(AudioManager.STREAM_RING),
                0
            )
        } catch (e: Exception) {
            // Silent/DND without policy access can block this; vibration
            // and the alarm stream below still give the user a chance.
            Log.w(TAG, "Raising ring volume for find-phone failed", e)
        }
        try {
            // Asal awaaz alarm stream par hai: silent mode
            // mein bhi alarm volume jitna Android allow
            // kare utna full. DND mein alarm aam taur par
            // phir bhi bajta hai; kuch phone/OEM DND par
            // use bhi rok sakte hain — wahan vibration
            // aur notification hi bachta hai.
            previousAlarmVolume =
                audio.getStreamVolume(AudioManager.STREAM_ALARM)
            audio.setStreamVolume(
                AudioManager.STREAM_ALARM,
                audio.getStreamMaxVolume(
                    AudioManager.STREAM_ALARM),
                0
            )
        } catch (e: Exception) {
            Log.w(TAG, "Raising alarm volume for find-phone failed", e)
        }
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            findRingtone = RingtoneManager.getRingtone(this, uri)?.apply {
                audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    isLooping = true
                }
                play()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Playing find-phone ringtone failed", e)
        }
        try {
            val vibrator = vibrator()
            val pattern = longArrayOf(0, 600, 300, 600, 300, 600)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(
                    VibrationEffect.createWaveform(pattern, 0),
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .build()
                )
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(pattern, 0)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Find-phone vibration failed", e)
        }

        val stopIntent = PendingIntent.getService(
            this,
            FIND_NOTIFICATION_ID,
            Intent(this, SyncService::class.java).setAction("find_phone_stop"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        createChannels()
        val notification = notificationBuilder(FIND_CHANNEL_ID)
            .setContentTitle("Finding your phone")
            .setContentText(
                "Ringing from your Mac/PC. Tap Stop when " +
                    "you find it. It stops by itself in " +
                    "60 seconds.")
            .setPriority(Notification.PRIORITY_HIGH)
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setContentIntent(stopIntent)
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_media_pause, "Stop", stopIntent
                ).build()
            )
            .build()
        notify(FIND_NOTIFICATION_ID, notification)
        findPhoneUntil = System.currentTimeMillis() + 60_000L
        mainHandler.removeCallbacks(findPhoneStopRunnable)
        mainHandler.postDelayed(findPhoneStopRunnable, 60_000L)
        // Android 26-27 par Ringtone loop nahi hota:
        // beech-beech mein jaanch kar dobara bajao.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            mainHandler.postDelayed(object : Runnable {
                override fun run() {
                    val ring = findRingtone ?: return
                    if (System.currentTimeMillis() >
                        findPhoneUntil
                    ) return
                    try {
                        if (!ring.isPlaying) ring.play()
                    } catch (_: Exception) {}
                    mainHandler.postDelayed(this, 2_000L)
                }
            }, 2_000L)
        }
        AppState.setLiveStatus("Phone is ringing")
        AppState.notifyChanged()
    }

    @Synchronized
    private fun stopFindPhone() {
        stopFindPhoneLocked()
    }

    private fun stopFindPhoneLocked() {
        mainHandler.removeCallbacks(findPhoneStopRunnable)
        findPhoneUntil = 0L
        try {
            findRingtone?.stop()
        } catch (_: Exception) {
        }
        findRingtone = null
        try {
            vibrator()?.cancel()
        } catch (_: Exception) {
        }
        previousRingVolume?.let { previous ->
            try {
                audioManager().setStreamVolume(AudioManager.STREAM_RING, previous, 0)
            } catch (e: Exception) {
                Log.w(TAG, "Restoring ring volume failed", e)
            }
        }
        previousRingVolume = null
        previousAlarmVolume?.let { previous ->
            try {
                audioManager().setStreamVolume(
                    AudioManager.STREAM_ALARM, previous, 0)
            } catch (e: Exception) {
                Log.w(TAG, "Restoring alarm volume failed", e)
            }
        }
        previousAlarmVolume = null
        cancelNotification(FIND_NOTIFICATION_ID)
    }

    private fun vibrator(): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)
                ?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    // --- Files / apps ---------------------------------------------------

    private fun downloadToDownloads(name: String) {
        // Folder transfer: name "Folder/sub/file.txt" ho sakta hai —
        // Downloads mein waisa hi folder banta hai.
        val relPath = name.trim().replace('\\', '/').split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "." && it != ".." }
            .joinToString("/")
        val fileName = relPath.substringAfterLast('/')
        if (fileName.isBlank()) {
            val message = "Mac sent a file without a name, so nothing was saved."
            AppState.setLiveStatus(message)
            AppState.notifyChanged()
            toast(message)
            return
        }
        var lastShown = 0L
        val (temp, downloadError) = try {
            // Folder file server par poore relPath se rakhi hai
            // (fileId(relPath)); sirf fileName se maangne par
            // folder ki file milti hi nahi thi (rn: folder phone
            // mein nahi aaya). Hamesha relPath se download karo.
            Hub.downloadToTempFile(this, relPath) { done, _ ->
                val now = System.currentTimeMillis()
                if (now - lastShown > 1000) {
                    lastShown = now
                    AppState.setLiveStatus(
                        "Receiving $fileName from MacBook… " +
                            "${done / (1024 * 1024)} MB", hold = true)
                    AppState.notifyChanged()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Downloading $fileName failed", e)
            null to e.message
        }
        if (temp == null) {
            val message = "File $fileName could not be downloaded from the MacBook" +
                (downloadError?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ".")
            AppState.setLiveStatus(message)
            AppState.notifyChanged()
            showSimpleNotification(FILE_NOTIFICATION_ID, "File not saved", message)
            return
        }
        try {
            val (savedName, savedUri) =
                saveStreamToDownloads(relPath, temp)
            // Status box (rn, 28 Dec 2026): file naam
            // + asal source, tap par file khulti hai.
            // Notification mein saaf jagah wali baat
            // waisi hi rehti hai.
            val sourceName = AppState.macName
                .ifBlank { "MacBook" }
            AppState.setLiveFileStatus(
                "$savedName (received from $sourceName)",
                savedName, savedUri, "Downloads")
            AppState.notifyChanged()
            showSimpleNotification(FILE_NOTIFICATION_ID,
                "File received",
                "Saved to Downloads: $savedName")
        } catch (e: Exception) {
            Log.e(TAG, "Saving $fileName to Downloads failed", e)
            val message = "File $fileName could not be saved to Downloads: " +
                (e.message ?: "unknown error")
            AppState.setLiveStatus(message)
            AppState.notifyChanged()
            showSimpleNotification(FILE_NOTIFICATION_ID, "File not saved", message)
        } finally {
            try { temp.delete() } catch (_: Exception) {}
        }
    }

    /**
     * Stream-copy the downloaded temp file straight into the public
     * Downloads folder (no subfolder, never whole file in RAM).
     * Partial copies are deleted on error. Returns
     * display name to uri/path (status box tap par
     * file kholne ke liye).
     */
    private fun saveStreamToDownloads(relPath: String,
            temp: File): Pair<String, String> {
        val fileName = relPath.substringAfterLast('/')
        val relDir = relPath.substringBeforeLast('/', "")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = android.content.ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeTypeFor(fileName))
                put(MediaStore.Downloads.RELATIVE_PATH,
                    if (relDir.isEmpty()) Environment.DIRECTORY_DOWNLOADS
                    else Environment.DIRECTORY_DOWNLOADS + "/" + relDir)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
            ) ?: throw IllegalStateException("Downloads folder refused the file")
            try {
                val out = contentResolver.openOutputStream(uri)
                    ?: throw IllegalStateException("Could not open the new Downloads file")
                out.use { o ->
                    temp.inputStream().use { input ->
                        val buffer = ByteArray(256 * 1024)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            o.write(buffer, 0, n)
                        }
                    }
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
            } catch (e: Exception) {
                try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}
                throw e
            }
            return (queryDisplayName(uri) ?: fileName) to
                uri.toString()
        }
        if (!hasPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
            throw SecurityException(
                "storage permission is missing. Grant Files/Storage permission to MyDesk.")
        }
        @Suppress("DEPRECATION")
        val downloadsDir =
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!downloadsDir.exists()) downloadsDir.mkdirs()
        val targetDir = if (relDir.isEmpty()) downloadsDir
            else File(downloadsDir, relDir).apply { mkdirs() }
        var target = File(targetDir, fileName)
        if (target.exists()) {
            val base = fileName.substringBeforeLast('.', fileName)
            val ext = fileName.substringAfterLast('.', "")
            var index = 1
            while (target.exists()) {
                target = File(targetDir,
                    if (ext.isEmpty()) "$base ($index)"
                    else "$base ($index).$ext")
                index++
            }
        }
        try {
            FileOutputStream(target).use { o ->
                temp.inputStream().use { input ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        o.write(buffer, 0, n)
                    }
                }
            }
        } catch (e: Exception) {
            try { target.delete() } catch (_: Exception) {}
            throw e
        }
        return target.name to
            Uri.fromFile(target).toString()
    }

    /** Local file ki MediaStore content uri (status
     *  box tap par file kholne ke liye); na mile to
     *  file path uri, MainActivity phir jagah batata
     *  hai. */
    private fun mediaUriForFile(file: File): String {
        try {
            val external = MediaStore.Files
                .getContentUri("external")
            contentResolver.query(external,
                arrayOf(MediaStore.MediaColumns._ID),
                MediaStore.MediaColumns.DATA + " = ?",
                arrayOf(file.absolutePath), null)
                ?.use { c ->
                    if (c.moveToFirst())
                        return Uri.withAppendedPath(
                            external,
                            c.getLong(0).toString())
                            .toString()
                }
            contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Downloads._ID),
                MediaStore.Downloads.DISPLAY_NAME + " = ?",
                arrayOf(file.name),
                MediaStore.Downloads.DATE_MODIFIED +
                    " DESC")?.use { c ->
                if (c.moveToFirst())
                    return Uri.withAppendedPath(
                        MediaStore.Downloads
                            .EXTERNAL_CONTENT_URI,
                        c.getLong(0).toString()).toString()
            }
        } catch (_: Exception) {}
        return Uri.fromFile(file).toString()
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(
                uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun mimeTypeFor(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    // Mac se phone storage poori access (rn): storage par click
    // karke folder ghumo, koi bhi file Mac Downloads mein lao.
    // All Files Access on ho tabhi poori storage dikhti hai;
    // band ho to saaf error + Mac par Allow button.
    private fun storageRoot(): java.io.File =
        Environment.getExternalStorageDirectory()

    private fun storageFile(relPath: String): java.io.File? {
        val root = storageRoot().canonicalFile
        var clean = relPath.replace('\\', '/').trim('/')
        // Poora rasta aa jaye (purani list se) to jad hata do,
        // warna folder "not found" ho jaata tha.
        for (prefix in listOf("storage/emulated/0/",
                "sdcard/", "mnt/sdcard/")) {
            if (clean.startsWith(prefix)) {
                clean = clean.removePrefix(prefix)
                break
            }
        }
        if (clean == "storage/emulated/0" || clean == "sdcard")
            clean = ""
        val f = if (clean.isEmpty()) root
            else java.io.File(root, clean).canonicalFile
        // Storage ke bahar ka rasta kabhi nahi.
        return if (f.path == root.path ||
            f.path.startsWith(root.path + java.io.File.separator)) f
        else null
    }

    private fun hasAllFilesAccess(): Boolean =
        Build.VERSION.SDK_INT < 30 ||
            Environment.isExternalStorageManager()

    private fun sendPhoneStorageList(relPath: String,
            dest: String = "mac") {
        // Mac storage click (rn, baar-baar fail): har haal mein
        // jawab bhejo — exception par bhi saaf wajah + All Files
        // Access flag, taaki Mac par Allow on phone dikhe aur
        // "storage open nahi ho rahi" par atka na rahe.
        try {
            sendPhoneStorageListInner(relPath, dest)
        } catch (e: Exception) {
            Log.e(TAG, "Phone storage list failed", e)
            val needs = !hasAllFilesAccess()
            sendStorageReply(JSONObject()
                .put("files", JSONArray())
                .put("path", relPath.trim('/'))
                .put("needsAllFilesAccess", needs)
                .put("error", if (needs)
                    "Allow All Files Access on the phone so " +
                        "the Mac can browse the full storage."
                else "Phone storage could not be read: " +
                    (e.message ?: "unknown error") +
                    ". Tap Try again."), dest)
        }
    }

    private fun sendStorageReply(out: JSONObject,
            dest: String = "mac") {
        // Teen koshish (rn: storage open nahi ho rahi): jawab
        // raste mein choot jaye to Mac intezaar karke haar
        // maan leta tha. v1.0.10: jawab maangne wale ko
        // hi — PC ne maanga ho to PC ko, pehle jawab
        // hamesha Mac jaata tha isliye PC par storage
        // kabhi khulta hi nahi tha.
        repeat(3) { i ->
            val ok = if (dest == "pc")
                Hub.sendCommandTo(Hub.pcIp(this),
                    Hub.pcPort(this), Hub.pcPin(this),
                    "phone_files", out) is Hub.Result.Ok
            else sendDesktop("phone_files", out)
            if (ok) return
            if (i < 2) try { Thread.sleep(800) } catch (_: Exception) {}
        }
    }

    private fun sendPhoneStorageListInner(relPath: String,
            dest: String = "mac") {
        val dir = storageFile(relPath)
        if (dir == null || !dir.isDirectory) {
            sendStorageReply(JSONObject()
                .put("files", JSONArray())
                .put("path", relPath.trim('/'))
                .put("needsAllFilesAccess", !hasAllFilesAccess())
                .put("error", if (!hasAllFilesAccess())
                    "Allow All Files Access on the phone so " +
                        "the Mac can browse the full storage."
                else "That folder was not found on the phone."), dest)
            return
        }
        val children = try { dir.listFiles() } catch (_: Exception) { null }
        if (children == null) {
            val needs = !hasAllFilesAccess()
            sendStorageReply(JSONObject()
                .put("files", JSONArray())
                .put("path", relPath.trim('/'))
                .put("needsAllFilesAccess", needs)
                .put("error", if (needs)
                    "Allow All Files Access on the phone so the " +
                        "Mac can browse the full storage."
                else "That folder could not be read on the phone."), dest)
            return
        }
        val parentRel = relPath.trim('/')
        val files = JSONArray()
        // Tez listing (v1.0.10, rn: storage slow load
        // hota hai): isDirectory/length/lastModified
        // har file par sirf ek baar — pehle sort
        // comparator har tulna par disk stat karta tha.
        data class Row(val f: java.io.File, val dir: Boolean,
            val size: Long, val modified: Long)
        children
            .filter { !it.name.startsWith(".") }
            .map { f ->
                val dir = f.isDirectory
                Row(f, dir,
                    if (dir) 0L else try { f.length() }
                        catch (_: Exception) { 0L },
                    f.lastModified() / 1000)
            }
            .sortedWith(compareByDescending<Row> { it.dir }
                .thenBy { it.f.name.lowercase() })
            .take(500)
            .forEach { row ->
                val f = row.f
                // Relative rasta parent + naam se banao: canonical
                // prefix (symlink) alag padne par purana tareeka
                // poora rasta bhej deta tha aur folder khulta
                // hi nahi tha.
                val rel = if (parentRel.isEmpty()) f.name
                    else "$parentRel/${f.name}"
                files.put(JSONObject()
                    .put("name", f.name)
                    .put("path", rel)
                    .put("dir", row.dir)
                    .put("size", row.size)
                    .put("modified", row.modified))
            }
        val needsAccess = !hasAllFilesAccess()
        // All Files Access band + jad khaali (rn): aam folder
        // jo bina access bhi padhe ja sakte hain woh dikhao,
        // taaki storage khule aur saath mein Allow bhi dikhe —
        // khaali screen par atka na rahe.
        if (needsAccess && files.length() == 0 &&
            parentRel.isEmpty()) {
            for (name in listOf("Download", "Downloads", "DCIM",
                    "Pictures", "Documents", "Movies", "Music",
                    "WhatsApp", "Android")) {
                val f = java.io.File(storageRoot(), name)
                if (f.isDirectory && f.canRead())
                    files.put(JSONObject().put("name", name)
                        .put("path", name).put("dir", true)
                        .put("size", 0L)
                        .put("modified", f.lastModified() / 1000))
            }
        }
        val out = JSONObject()
            .put("files", files)
            .put("path", parentRel)
            .put("needsAllFilesAccess", needsAccess)
        // Access band + khaali list: "folder empty" jhooth
        // hoga — asal wajah saaf bolo, Allow on phone dikhega.
        if (needsAccess && files.length() == 0)
            out.put("error", "Allow All Files Access on the " +
                "phone so the Mac can browse the full storage.")
        sendStorageReply(out, dest)
    }

    /** File usi device ko jisne maangi (v1.0.10):
     *  Mac = encrypted upload, PC = /api/save-to-pc. */
    private fun uploadToDest(dest: String, name: String,
            size: Long, open: () -> java.io.InputStream?,
            progress: (Long, Long) -> Unit): Hub.Result? =
        try {
            if (dest == "pc")
                Hub.saveToPcFile(this, name, size, open,
                    progress)
            else Hub.uploadDetailed(this, name, size,
                open, progress)
        } catch (e: Exception) {
            Log.e(TAG, "Uploading $name to $dest failed", e)
            null
        }

    private fun fileReadyToDest(dest: String, name: String) {
        if (dest == "pc") Hub.sendCommandTo(Hub.pcIp(this),
            Hub.pcPort(this), Hub.pcPin(this), "file_ready",
            JSONObject().put("name", name))
        else sendDesktop("file_ready",
            JSONObject().put("name", name))
    }

    private fun destLabel(dest: String) =
        if (dest == "pc") "Windows PC" else "MacBook"

    /** Asal destination naam (status box ke liye),
     *  naam na aaya ho to aam label. */
    private fun destName(dest: String) =
        if (dest == "pc") AppState.pcName
            .ifBlank { "Windows PC" }
        else AppState.macName.ifBlank { "MacBook" }

    private fun sendPhoneStorageFile(relPath: String,
            name: String, preview: Boolean = false, dest: String = "mac") {
        val file = if (relPath.isNotBlank()) storageFile(relPath)
            else null
        if (file != null && file.isDirectory) {
            sendPhoneStorageFolder(file, dest); return
        }
        if (file == null || !file.isFile) {
            // Purana rasta: sirf naam aaya ho to Downloads se.
            if (name.isNotBlank()) { sendPhoneFile(name); return }
            sendDesktopError("phone_file_request",
                "That file was not found in the phone storage.")
            return
        }
        val fileName = if (preview)
            ".mydesk-preview-" + file.name else file.name
        var lastShown = 0L
        val result = uploadToDest(dest, fileName,
            file.length(),
            { java.io.FileInputStream(file) }) { done, total ->
                val now = System.currentTimeMillis()
                if (now - lastShown > 1000) {
                    lastShown = now
                    AppState.setLiveStatus(
                        (if (preview) "Sending preview of " +
                            "${file.name} to " +
                            "${destLabel(dest)}… "
                         else "Sending $fileName to " +
                            "${destLabel(dest)}… ") +
                            if (total > 0) "${done * 100 / total}%"
                            else "${done / (1024 * 1024)} MB",
                        hold = true)
                    AppState.notifyChanged()
                }
            }
        if (result is Hub.Result.Ok) {
            fileReadyToDest(dest, fileName)
            if (preview) {
                // Preview status box file nahi banta.
                AppState.setLiveStatus(
                    "Preview sent to ${destLabel(dest)}: " +
                        "${file.name} ✓")
            } else {
                // Naam + kahan bheji (rn); tap par
                // phone wali asal file khulti hai.
                AppState.setLiveFileStatus(
                    "$fileName (sent to ${destName(dest)})",
                    fileName, mediaUriForFile(file),
                    file.parent.orEmpty()
                        .ifBlank { "this phone" })
            }
        } else {
            val message = "File $fileName could not be sent to " +
                "the ${destLabel(dest)}" +
                ((result as? Hub.Result.Err)?.message
                    ?.takeIf { it.isNotBlank() }
                    ?.let { ": $it" } ?: ".")
            AppState.setLiveStatus(message)
            sendDesktopError("phone_file_request", message)
        }
        AppState.notifyChanged()
    }

    /** Folder drag-drop (rn): poora folder zip karke bhejo,
     *  Mac Downloads mein khul kar poora folder banta hai. */
    private fun sendPhoneStorageFolder(folder: java.io.File,
            dest: String = "mac") {
        val zipName = folder.name + ".mydesk-folder.zip"
        val zipFile = java.io.File(cacheDir, zipName)
        try {
            java.util.zip.ZipOutputStream(
                java.io.BufferedOutputStream(
                    java.io.FileOutputStream(zipFile))).use { zip ->
                fun add(f: java.io.File, rel: String) {
                    if (f.isDirectory) {
                        val kids = f.listFiles().orEmpty()
                        if (kids.isEmpty()) {
                            zip.putNextEntry(
                                java.util.zip.ZipEntry("$rel/"))
                            zip.closeEntry()
                        }
                        kids.forEach { add(it, "$rel/${it.name}") }
                    } else {
                        zip.putNextEntry(
                            java.util.zip.ZipEntry(rel))
                        java.io.FileInputStream(f).use {
                            it.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
                add(folder, folder.name)
            }
        } catch (e: Exception) {
            sendDesktopError("phone_file_request",
                "Folder ${folder.name} could not be packed: " +
                    (e.message ?: "unknown error"))
            return
        }
        AppState.setLiveStatus(
            "Sending folder ${folder.name} to " +
                "${destLabel(dest)}…",
            hold = true)
        AppState.notifyChanged()
        val result = uploadToDest(dest, zipName,
            zipFile.length(),
            { java.io.FileInputStream(zipFile) }) { _, _ -> }
        try { zipFile.delete() } catch (_: Exception) {}
        if (result is Hub.Result.Ok) {
            fileReadyToDest(dest, folder.name)
            AppState.setLiveStatus(
                "Sent folder to ${destLabel(dest)} " +
                    "Downloads: ${folder.name} ✓")
        } else {
            val message = "Folder ${folder.name} could not " +
                "be sent to the ${destLabel(dest)}" +
                ((result as? Hub.Result.Err)?.message
                    ?.takeIf { it.isNotBlank() }
                    ?.let { ": $it" } ?: ".")
            AppState.setLiveStatus(message)
            sendDesktopError("phone_file_request", message)
        }
        AppState.notifyChanged()
    }

    private fun sendPhoneFilesList() {
        val files = JSONArray()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(
                        MediaStore.Downloads.DISPLAY_NAME,
                        MediaStore.Downloads.SIZE
                    ),
                    null,
                    null,
                    "${MediaStore.Downloads.DATE_MODIFIED} DESC"
                )?.use { cursor ->
                    var count = 0
                    while (cursor.moveToNext() && count < 200) {
                        val name = cursor.getString(0) ?: continue
                        files.put(
                            JSONObject()
                                .put("name", name)
                                .put("size", cursor.getLong(1))
                        )
                        count++
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                val dir = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS
                )
                dir.listFiles()
                    ?.filter { it.isFile }
                    ?.sortedByDescending { it.lastModified() }
                    ?.take(200)
                    ?.forEach { file ->
                        files.put(
                            JSONObject()
                                .put("name", file.name)
                                .put("size", file.length())
                        )
                    }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Listing Downloads failed", e)
            sendDesktopError(
                "phone_files",
                "Phone Downloads could not be listed: ${e.message ?: "permission missing"}"
            )
            return
        }
        sendDesktop(
            "phone_files",
            JSONObject().put("files", files)
        )
    }

    private fun sendPhoneFile(name: String) {
        val fileName = name.trim().substringAfterLast('/').substringAfterLast('\\')
        if (fileName.isBlank()) {
            sendDesktopError("phone_file_request", "No file name was given.")
            return
        }
        val probe = openDownloadsFile(fileName)
        if (probe == null) {
            val message = "File $fileName was not found in the phone Downloads folder."
            AppState.setLiveStatus(message)
            AppState.notifyChanged()
            sendDesktopError("phone_file_request", message)
            return
        }
        try { probe.close() } catch (_: Exception) {}
        var lastShown = 0L
        val result = try {
            Hub.uploadDetailed(this, fileName,
                downloadsFileSize(fileName),
                { openDownloadsFile(fileName) }) { done, total ->
                val now = System.currentTimeMillis()
                if (now - lastShown > 1000) {
                    lastShown = now
                    AppState.setLiveStatus(
                        "Sending $fileName to MacBook… " +
                            if (total > 0) "${done * 100 / total}%"
                            else "${done / (1024 * 1024)} MB")
                    AppState.notifyChanged()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Uploading $fileName failed", e)
            null
        }
        if (result is Hub.Result.Ok) {
            sendDesktop(
                "file_ready",
                JSONObject().put("name", fileName)
            )
            // Naam + kahan bheji (rn); tap par
            // Downloads wali asal file khulti hai.
            val localFile = File(
                Environment
                    .getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS),
                fileName)
            AppState.setLiveFileStatus(
                "$fileName (sent to ${destName("mac")})",
                fileName, mediaUriForFile(localFile),
                "Downloads")
        } else {
            val message = "File $fileName could not be sent to the MacBook" +
                ((result as? Hub.Result.Err)?.message?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ".")
            AppState.setLiveStatus(message)
            sendDesktopError("phone_file_request", message)
        }
        AppState.notifyChanged()
    }

    private fun downloadsFileSize(fileName: String): Long {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.Downloads.SIZE),
                    "${MediaStore.Downloads.DISPLAY_NAME} = ?",
                    arrayOf(fileName),
                    "${MediaStore.Downloads.DATE_MODIFIED} DESC"
                )?.use { cursor ->
                    if (cursor.moveToFirst()) return cursor.getLong(0)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Reading size of $fileName failed", e)
            }
        }
        @Suppress("DEPRECATION")
        val file = File(
            Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS), fileName)
        return if (file.exists()) file.length() else -1L
    }

    private fun openDownloadsFile(fileName: String): java.io.InputStream? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.Downloads._ID),
                    "${MediaStore.Downloads.DISPLAY_NAME} = ?",
                    arrayOf(fileName),
                    "${MediaStore.Downloads.DATE_MODIFIED} DESC"
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val uri = Uri.withAppendedPath(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                            cursor.getLong(0).toString()
                        )
                        return contentResolver.openInputStream(uri)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Opening $fileName from Downloads collection failed", e)
            }
        }
        @Suppress("DEPRECATION")
        val file = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            fileName
        )
        return if (file.isFile) {
            try {
                FileInputStream(file)
            } catch (e: Exception) {
                Log.w(TAG, "Opening $fileName from Downloads folder failed", e)
                null
            }
        } else {
            null
        }
    }

    private fun sendAppsList() {
        val apps = JSONArray()
        try {
            val launcherIntent = Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = packageManager.queryIntentActivities(
                launcherIntent, PackageManager.MATCH_ALL
            )
            val seen = mutableSetOf<String>()
            for (info in resolved) {
                val packageName = info.activityInfo.packageName ?: continue
                if (!seen.add(packageName)) continue
                val label = info.loadLabel(packageManager).toString()
                val iconBase64 = try {
                    val drawable = info.loadIcon(packageManager)
                    val bitmap = drawableToBitmap(drawable, 96, 96)
                    val out = ByteArrayOutputStream()
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                    bitmap.recycle()
                    Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                } catch (e: Exception) {
                    Log.w(TAG, "Icon for $packageName could not be read", e)
                    ""
                }
                apps.put(
                    JSONObject()
                        .put("name", label)
                        .put("package", packageName)
                        .put("icon", iconBase64)
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Listing phone apps failed", e)
            sendDesktopError(
                "apps_list_request",
                "Phone apps could not be listed: ${e.message ?: "unknown error"}"
            )
            return
        }
        sendDesktop("phone_apps", JSONObject().put("apps", apps))
    }

    private fun launchApp(packageName: String) {
        val target = packageName.trim()
        if (target.isBlank()) {
            sendDesktopError("app_launch", "No app package was given.")
            return
        }
        val launchIntent = packageManager.getLaunchIntentForPackage(target)
        if (launchIntent == null) {
            val message = "App $target is not installed or cannot be opened."
            AppState.setLiveStatus(message)
            AppState.notifyChanged()
            sendDesktopError("app_launch", message)
            return
        }
        try {
            startActivity(launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            AppState.setLiveStatus("App opened from MacBook")
            AppState.notifyChanged()
        } catch (e: Exception) {
            Log.e(TAG, "Launching $target failed", e)
            showSimpleNotification(
                PROMPT_NOTIFICATION_ID,
                "Open app from MacBook",
                "Tap to open $target",
                launchIntent
            )
            AppState.setLiveStatus("Tap the notification to open the app")
            AppState.notifyChanged()
        }
    }

    private fun drawableToBitmap(drawable: Drawable, width: Int, height: Int): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            return Bitmap.createScaledBitmap(drawable.bitmap, width, height, true)
        }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        return bitmap
    }

    // --- Mirror input / Mac state ----------------------------------------

    private fun handleMirrorInput(json: JSONObject?, data: String) {
        // Gesture cancel/fail Mac ko batao (khamoshi nahi).
        LiveControlService.onGestureProblem = { msg ->
            executor.execute { sendDesktopError("mirror_input", msg) }
        }
        val control = LiveControlService.instance
        if (control == null) {
            val message =
                "Accessibility denied / Live control is off on the phone. " +
                    "Guide: on the phone open MyDesk > Settings > " +
                    "Allow Live Control (Accessibility), then in " +
                    "Accessibility settings open Installed apps > " +
                    "MyDesk Live Control > turn ON > Allow. If the switch " +
                    "is greyed out (Restricted setting): phone Settings > " +
                    "Apps > MyDesk > top-right menu > Allow restricted " +
                    "settings, then repeat. Then try again from the Mac."
            AppState.setLiveStatus(message)
            AppState.notifyChanged()
            sendDesktopError("mirror_input", message)
            return
        }
        val type = stringField(json, "", "type", "action").lowercase()
        val x = doubleField(json, "x").toFloat()
        val y = doubleField(json, "y").toFloat()
        val handled = when (type) {
            "tap", "click" -> control.tap(x, y)
            "long_press", "longpress" -> control.longPress(
                x, y, longField(json, "", "durationMs", "duration").takeIf { it > 0 } ?: 600L
            )
            "swipe", "drag" -> control.swipe(
                x,
                y,
                doubleField(json, "x2").toFloat(),
                doubleField(json, "y2").toFloat(),
                longField(json, "", "durationMs", "duration").takeIf { it > 0 } ?: 300L
            )
            "type", "text" -> control.typeText(stringField(json, "", "text"))
            "pinch" -> control.pinch(x, y,
                stringField(json, "", "direction") != "out" &&
                    doubleField(json, "scale").let { it == 0.0 || it > 1.0 })
            "key" -> when (val k = stringField(json, "", "key").lowercase()) {
                "backspace" -> control.backspace()
                "delete" -> control.deleteForward()
                "enter" -> control.enter()
                "left", "right", "up", "down", "home_cursor",
                "end_cursor", "select_all", "copy", "cut", "paste",
                "tab" -> control.editKey(k)
                else -> control.key(k)
            }
            "back", "home", "recents", "notifications",
            "quick_settings", "lock_screen" -> control.key(type)
            else -> {
                Log.w(TAG, "Unknown mirror input type: $type")
                false
            }
        }
        if (!handled) {
            Log.w(TAG, "Mirror input $type was not handled")
            sendDesktopError("mirror_input",
                "Phone could not do that ($type) in the current " +
                    "app. ${control.diagInfo()}")
        }
    }

    private fun handleMacLevels(json: JSONObject?) {
        if (json == null) return
        val prefs = Hub.prefs(this)
        val editor = prefs.edit()
        if (json.has("volume")) editor.putInt("mac_volume", json.optInt("volume"))
        if (json.has("brightness")) {
            editor.putInt("mac_brightness", json.optInt("brightness"))
        }
        if (json.has("muted") && !json.isNull("muted")) {
            AppState.macMuted = json.optBoolean("muted")
            editor.putBoolean("mac_muted", json.optBoolean("muted"))
        }
        editor.apply()
        AppState.notifyChanged()
    }

    // Percent int/float/string teeno roop me chalega;
    // -1 = data nahi (UI dash). Field na ho to null.
    private fun parsePct(json: JSONObject, key: String): Int? {
        if (json.isNull(key)) return null
        return when (val v = json.opt(key)) {
            is Number -> Math.round(v.toDouble())
                .toInt().coerceIn(-1, 100)
            is String -> v.trim().removeSuffix("%")
                .toDoubleOrNull()?.let {
                    Math.round(it).toInt().coerceIn(-1, 100) }
            else -> null
        }
    }

    private fun handleMacStatus(json: JSONObject?) {
        if (json == null) return
        // Mac battery/storage/internet, live every second from Mac.
        if (json.has("name")) AppState.macName = json.optString("name")
        if (json.has("appVersion"))
            AppState.macVersion = json.optString("appVersion")
        parsePct(json, "battery")?.let {
            AppState.macBattery = it }
        if (!json.isNull("locked"))
            AppState.macLocked = json.optBoolean("locked")
        // Halka mac_status (sirf naam/version, har ~5s)
        // charging/storage nahi bhejta — usse asal
        // battery/storage mitni nahi chahiye thi, card
        // par storage flicker hokar dash ho jaata tha.
        if (!json.isNull("charging"))
            AppState.macCharging =
                json.optBoolean("charging", false)
        val stor = json.optString("storage")
        if (stor.isNotBlank()) AppState.macStorage = stor
        parsePct(json, "disk")?.let {
            AppState.macDiskPct = it
            AppState.macStoragePct = it }
        val usedB = json.optLong("storage_used", -1)
        val totalB = json.optLong("storage_total", -1)
        if (usedB >= 0 && totalB > 0)
            AppState.macStoragePct =
                (usedB * 100 / totalB).toInt()
        // Mac Wi-Fi/Bluetooth asal haalat live sync (rn):
        // symbol rang Mac ki asal state se badle.
        val radioPrefs = Hub.prefs(this).edit()
        if (!json.isNull("wifiOn"))
            radioPrefs.putBoolean("mac_wifi_on",
                json.optBoolean("wifiOn"))
        if (!json.isNull("bluetoothOn"))
            radioPrefs.putBoolean("mac_bt_on",
                json.optBoolean("bluetoothOn"))
        radioPrefs.apply()
        AppState.internet = json.optString("internet")
        // Task Manager stats (v6.03): desktop bheje tabhi live;
        // purana Mac app ye fields nahi bhejta, tab -1 rehta
        // hai aur UI "—" dikhata hai (mock kabhi nahi).
        parsePct(json, "cpu")?.let { AppState.macCpu = it }
        parsePct(json, "gpu")?.let { AppState.macGpu = it }
        parsePct(json, "ram")?.let { AppState.macRam = it }
        if (!json.isNull("disk"))
            AppState.macDisk = json.optInt("disk", -1)
        AppState.macStatusAt = System.currentTimeMillis()
        val prefs = Hub.prefs(this)
        prefs.edit()
            .putString("mac_storage", "Storage " + AppState.macStorage)
            .putString("mac_internet", "Internet " + AppState.internet)
            .apply()
        AppState.notifyChanged()
    }

    /** Desktop ka Task Manager jawab (v6.03): CPU/GPU/RAM/
     *  Disk % + running apps. Phone "task_manager_request"
     *  bhejta hai; jawab isi action se aata hai. */
    private fun handleTaskManager(json: JSONObject?) {
        if (json == null) return
        parsePct(json, "battery")?.let {
            AppState.macBattery = it }
        if (!json.isNull("charging"))
            AppState.macCharging =
                json.optBoolean("charging", false)
        val stor2 = json.optString("storage")
        if (stor2.isNotBlank()) AppState.macStorage = stor2
        parsePct(json, "disk")?.let {
            AppState.macDiskPct = it
            AppState.macStoragePct = it }
        val used2 = json.optLong("storage_used", -1)
        val total2 = json.optLong("storage_total", -1)
        if (used2 >= 0 && total2 > 0)
            AppState.macStoragePct =
                (used2 * 100 / total2).toInt()
        parsePct(json, "cpu")?.let { AppState.macCpu = it }
        parsePct(json, "gpu")?.let { AppState.macGpu = it }
        parsePct(json, "ram")?.let { AppState.macRam = it }
        if (!json.isNull("disk"))
            AppState.macDisk = json.optInt("disk", -1)
        val procs = json.optJSONArray("processes")
        AppState.taskProcessesJson = procs?.toString() ?: ""
        AppState.taskManagerAt = System.currentTimeMillis()
        AppState.notifyChanged()
    }

    private fun handleMacMedia(json: JSONObject?) {
        if (json == null) return
        // Song ka naam sirf play hote waqt (rn): Mac par paused/
        // stopped track ka purana naam phone par nahi dikhega.
        val playing = json.optBoolean("playing", false)
        AppState.macMediaPlaying = playing
        AppState.macMediaTitle =
            if (playing) json.optString("title") else ""
        AppState.macMediaArtist =
            if (playing) json.optString("artist") else ""
        AppState.macMediaPositionMs = if (playing)
            json.optLong("positionMs", json.optLong("position", 0L))
            else -1L
        AppState.macMediaDurationMs = if (playing)
            json.optLong("durationMs", json.optLong("duration", 0L))
            else -1L
        AppState.macMediaAt = System.currentTimeMillis()
        AppState.notifyChanged()
    }

    private fun saveMacWallpaper(imageBase64: String) {
        val cleaned = imageBase64.substringAfter("base64,", imageBase64).trim()
        if (cleaned.isEmpty()) {
            Log.w(TAG, "Mac wallpaper command carried no image")
            return
        }
        try {
            val bytes = Base64.decode(cleaned, Base64.DEFAULT)
            File(filesDir, "mac_wallpaper.jpg").writeBytes(bytes)
            AppState.notifyChanged()
        } catch (e: Exception) {
            Log.e(TAG, "Saving Mac wallpaper failed", e)
            AppState.setLiveStatus("Mac wallpaper could not be saved.")
            AppState.notifyChanged()
        }
    }

    // Allow prompt kyun nahi dikha hoga — Mac window/logs ke liye
    // phone ki asal permission haalat.
    private fun mirrorPermissionDiag(): JSONObject {
        val nm = notificationManager()
        val channel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            nm.getNotificationChannel(PROMPT_CHANNEL_ID) else null
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return JSONObject()
            .put("notificationsEnabled", nm.areNotificationsEnabled())
            .put("promptChannelImportance",
                channel?.importance ?: -1)
            .put("canUseFullScreenIntent",
                if (Build.VERSION.SDK_INT >= 34)
                    nm.canUseFullScreenIntent() else true)
            .put("accessibilityOn", LiveControlService.isRunning())
            .put("liveControl",
                LiveControlService.instance?.diagInfo() ?: "off")
            .put("batteryUnrestricted",
                pm.isIgnoringBatteryOptimizations(packageName))
            .put("screenLong", maxOf(
                resources.displayMetrics.widthPixels,
                resources.displayMetrics.heightPixels))
            .put("screenShort", minOf(
                resources.displayMetrics.widthPixels,
                resources.displayMetrics.heightPixels))
            .put("androidSdk", Build.VERSION.SDK_INT)
    }

    // Mac par ek click (rn): phone full screen second monitor
    // khud khule, phone par tap/Allow na lage. Jad ye thi:
    // Android 14+ par full-screen intent ki permission calling/
    // alarm app ke alawa kisi ko apne aap nahi milti — permission
    // band ho to notification chup-chaap shade mein pad jaati
    // thi, aur background se activity kholna bhi Android/ColorOS
    // rok deta tha. Isliye: apna HIGH channel, direct open ki
    // koshish, view na khule to dobara prompt, aur Mac ko asal
    // haalat ka ack taaki Mac par saaf wajah dikhe.
    private fun secondMonitorDiag(): JSONObject {
        val nm = notificationManager()
        val channel = if (Build.VERSION.SDK_INT >=
            Build.VERSION_CODES.O)
            nm.getNotificationChannel(SECOND_MONITOR_CHANNEL_ID)
            else null
        val pm = getSystemService(Context.POWER_SERVICE)
            as PowerManager
        return JSONObject()
            .put("canUseFullScreenIntent",
                if (Build.VERSION.SDK_INT >= 34)
                    nm.canUseFullScreenIntent() else true)
            .put("notificationsEnabled",
                nm.areNotificationsEnabled())
            .put("channelImportance",
                channel?.importance ?: -1)
            .put("canDrawOverlays",
                Settings.canDrawOverlays(this))
            .put("batteryUnrestricted",
                pm.isIgnoringBatteryOptimizations(packageName))
            .put("androidSdk", Build.VERSION.SDK_INT)
    }

    private fun sendSecondMonitorStatus(state: String,
            source: String = "mac") {
        executor.execute {
            try {
                val data = JSONObject().put("state", state)
                    .put("diag", secondMonitorDiag())
                // Jawab maangne wale ko hi (v1.0.10):
                // PC ne khola ho to status PC ko, pehle
                // hamesha Mac jaata tha.
                if (source == "pc") Hub.sendCommandTo(
                    Hub.pcIp(this), Hub.pcPort(this),
                    Hub.pcPin(this),
                    "second_monitor_phone_status", data)
                else Hub.sendCommandDetailed(this, "desktop",
                    "second_monitor_phone_status", data)
            } catch (e: Exception) {
                Log.w(TAG, "Second monitor status ack failed", e)
            }
        }
    }

    private fun openSecondMonitorOnPhone(
            source: String = "mac") {
        val requestedAt = System.currentTimeMillis()
        AppState.secondMonitorOpenRequestedAt = requestedAt
        createChannels()
        fun prompt() {
            val intent = mainActivityIntent("second_monitor")
                .putExtra("second_monitor_source", source)
            val pendingIntent = PendingIntent.getActivity(
                this, SECOND_MONITOR_NOTIFICATION_ID, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE)
            val notification =
                notificationBuilder(SECOND_MONITOR_CHANNEL_ID)
                    .setContentTitle("Second monitor")
                    .setContentText(
                        "Your phone is now the " +
                        (if (source == "pc") "Windows PC's"
                         else "Mac's") +
                        " second monitor. Tap to open " +
                        "it full screen.")
                    .setPriority(Notification.PRIORITY_MAX)
                    .setCategory(Notification.CATEGORY_CALL)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setContentIntent(pendingIntent)
                    .setFullScreenIntent(pendingIntent, true)
                    .setAutoCancel(true)
                    .setTimeoutAfter(120_000)
                    .build()
            notify(SECOND_MONITOR_NOTIFICATION_ID, notification)
            // Display over other apps / auto-start allowed ho to
            // ye seedha khul jayega; block ho to upar wala
            // full-screen intent / heads-up kaam karega.
            // Wahi intent (source extra ke saath) — naya
            // intent banane se source kho jaata tha.
            try { startActivity(intent) }
            catch (e: Exception) {
                Log.w(TAG, "Second monitor open blocked", e)
            }
        }
        prompt()
        sendSecondMonitorStatus("prompted", source)
        AppState.setLiveStatus("Second monitor")
        AppState.notifyChanged()
        // View asal mein na khule to dobara prompt karo — ek
        // baar ki chup-chaap roki gayi koshish par mat ruko.
        executor.execute {
            for (waitMs in longArrayOf(2_500L, 6_000L)) {
                try { Thread.sleep(waitMs) }
                catch (_: InterruptedException) { return@execute }
                if (AppState.secondMonitorViewOpenedAt >=
                    requestedAt) return@execute
                if (AppState.secondMonitorCloseAt > requestedAt)
                    return@execute
                if (AppState.secondMonitorOpenRequestedAt !=
                    requestedAt) return@execute
                prompt()
            }
            if (AppState.secondMonitorViewOpenedAt < requestedAt &&
                AppState.secondMonitorCloseAt <= requestedAt) {
                sendSecondMonitorStatus("blocked", source)
            }
        }
    }

    private fun promptMainActivityPermission(
        extraAction: String,
        title: String,
        text: String
    ) {
        val intent = mainActivityIntent(extraAction)
        val pendingIntent = PendingIntent.getActivity(
            this,
            extraAction.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        createChannels()
        val notification = notificationBuilder(PROMPT_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setPriority(Notification.PRIORITY_MAX)
            .setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(pendingIntent)
            // Locked/idle phone par Allow screen khud khul jaye;
            // Android 14+ par ye permission restricted ho to bhi
            // HIGH channel ka heads-up notification dikhega.
            .setFullScreenIntent(pendingIntent, true)
            .setAutoCancel(true)
            .build()
        notify(PROMPT_NOTIFICATION_ID, notification)
        // Kuch phones par background se activity khul jaati hai
        // (app recently foreground / OEM allow) — koshish karo,
        // block ho to upar wali heads-up notification kaam karegi.
        // MainActivity duplicate prompt khud rokta hai.
        openMainActivity(extraAction)
        if (extraAction == "mirror") {
            // Mac window ko batao frame kyun nahi aa raha: phone par
            // Allow dabana baaki hai.
            executor.execute {
                Hub.sendCommandDetailed(this, "desktop",
                    "mirror_status", JSONObject()
                        .put("status", "waiting_allow")
                        .put("state", "waiting_allow")
                        .put("session", AppState.mirrorSession)
                        .put("diag", mirrorPermissionDiag())
                        .put("message",
                            "Tap Allow on the phone — tap the notification " +
                            "or open MyDesk and tap \"Show phone " +
                            "screen on Mac\", then Start now / Allow. " +
                            "The Accessibility preview is running meanwhile."))
            }
        }
        AppState.setLiveStatus(text)
        AppState.notifyChanged()
    }

    // ------------------------------------------------------------------
    // Calls
    // ------------------------------------------------------------------

    private fun registerPhoneListenerIfNeeded() {
        if (phoneListener != null) return
        if (!hasPermission(Manifest.permission.READ_PHONE_STATE)) {
            Log.w(TAG, "READ_PHONE_STATE not granted; call state will not be reported")
            return
        }
        try {
            val telephony =
                getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            @Suppress("DEPRECATION")
            val listener = object : PhoneStateListener() {
                override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                    val mapped = when (state) {
                        TelephonyManager.CALL_STATE_RINGING -> "ringing"
                        TelephonyManager.CALL_STATE_OFFHOOK -> "ongoing"
                        else -> "idle"
                    }
                    reportCallStateOnce(mapped, phoneNumber.orEmpty())
                }
            }
            @Suppress("DEPRECATION")
            telephony.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
            phoneListener = listener
        } catch (e: Exception) {
            Log.e(TAG, "Registering phone-state listener failed", e)
        }
    }

    private fun unregisterPhoneListener() {
        val listener = phoneListener ?: return
        phoneListener = null
        try {
            val telephony =
                getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            @Suppress("DEPRECATION")
            telephony.listen(listener, PhoneStateListener.LISTEN_NONE)
        } catch (e: Exception) {
            Log.w(TAG, "Unregistering phone-state listener failed", e)
        }
    }

    /** Contacts permission disallow (rn v3.78): caller name
     *  contacts se nahi padhna; sirf number Mac jayega. */
    private fun callerName(number: String): String = ""

    private fun callControlEnabled(): Boolean =
        AppState.getBool(this, "call_control", true)

    private fun reportCallStateOnce(state: String, number: String) {
        // Settings se call control off (rn): Mac par call
        // dikhe hi nahi, button bhi nahi chalenge.
        if (!callControlEnabled()) {
            callStateNow = state
            if (lastCallReport != "off" && Hub.hasValidPin(this)) {
                lastCallReport = "off"
                executor.execute {
                    try {
                        Hub.reportCallState(this, "idle", "")
                    } catch (_: Exception) {}
                }
            }
            return
        }
        // Call khatam/uth gayi to ring mute wapas kholo —
        // agli call ki ghanti band na reh jaye.
        if (state != "ringing" && ringMuted) {
            ringMuted = false
            try {
                audioManager().adjustStreamVolume(
                    AudioManager.STREAM_RING,
                    AudioManager.ADJUST_UNMUTE, 0)
            } catch (_: Exception) {}
        }
        callStateNow = state
        if (state == "idle" && macCallAudioDesired)
            stopMacCallAudio()
        if (state == "ongoing" && macCallAudioDesired &&
            !callAudioBridge.isRunning())
            startMacCallAudio()
        if (number.isNotBlank() || state == "idle")
            callNumberNow = number
        val speaker = speakerOnNow()
        val muted = if (state == "ringing") ringMuted
            else muteOnNow()
        val name = callerName(callNumberNow)
        val key = "$state|$callNumberNow|$name|$speaker|$muted"
        if (key == lastCallReport) return
        if (!Hub.hasValidPin(this)) return
        lastCallReport = key
        val num = callNumberNow
        executor.execute {
            try {
                val ok = Hub.reportCallState(this, state, num,
                    name, speaker, muted)
                // Fail hua report "bhej diya" mat maano (rn jad):
                // dedupe saaf karo taaki agli koshish/poll Mac
                // tak call pahuncha de.
                if (!ok && lastCallReport == key)
                    lastCallReport = null
            } catch (e: Exception) {
                if (lastCallReport == key) lastCallReport = null
                Log.e(TAG, "Reporting call state failed", e)
            }
        }
        AppState.setLiveStatus(
            when (state) {
                "ringing" -> "Incoming call${if (number.isNotBlank()) " from $number" else ""}"
                "ongoing" -> "Call in progress"
                else -> "Call ended"
            }
        )
        AppState.notifyChanged()
    }

    /** ColorOS callback chup ho to asal call haalat poll karo;
     *  chalti/ghoomti call har baar dobara report karo. */
    private fun pollCallStateFallback() {
        val mapped = if (hasPermission(
                Manifest.permission.READ_PHONE_STATE)) {
            val telephony = getSystemService(
                Context.TELEPHONY_SERVICE) as TelephonyManager
            @Suppress("DEPRECATION")
            when (telephony.callState) {
                TelephonyManager.CALL_STATE_RINGING -> "ringing"
                TelephonyManager.CALL_STATE_OFFHOOK -> "ongoing"
                else -> "idle"
            }
        } else {
            // Permission na ho tab bhi call pehchano (rn jad:
            // READ_PHONE_STATE band = Mac par call dikha hi
            // nahi): audio mode call/ringtone batata hai.
            when (audioManager().mode) {
                AudioManager.MODE_RINGTONE -> "ringing"
                AudioManager.MODE_IN_CALL,
                AudioManager.MODE_IN_COMMUNICATION -> "ongoing"
                else -> if (System.currentTimeMillis() -
                        lastDialAt < 20_000L &&
                    callStateNow == "ongoing") "ongoing"
                    else "idle"
            }
        }
        val now = System.currentTimeMillis()
        if (mapped != "idle" && now - lastCallForceAt > 3_000L) {
            lastCallForceAt = now
            lastCallReport = null
        }
        if (mapped == "idle") {
            desiredSpeaker = null; desiredMute = null
            if (macCallAudioDesired) stopMacCallAudio()
        } else if (mapped == "ongoing" &&
                now < desiredAudioUntil) {
            // Telecom ne palat diya ho to dobara lagao.
            desiredSpeaker?.let {
                if (speakerOnNow() != it) applySpeaker(it)
            }
            desiredMute?.let {
                if (muteOnNow() != it) applyMute(it)
            }
        }
        if (mapped != callStateNow || mapped != "idle")
            reportCallStateOnce(mapped, callNumberNow)
    }

    /** Contacts option + permission band (rn v3.78):
     *  contacts kabhi phone se Mac nahi jayenge. */
    private fun sendPhoneContacts() {
        try {
            Hub.sendCommandDetailed(this, "desktop",
                "phone_contacts",
                JSONObject().put("contacts", org.json.JSONArray())
                    .put("error", "")
                    .put("needsContactsPermission", false))
        } catch (_: Exception) {}
    }


    /** Recent call history Mac ko (rn v3.69: six dots
     *  toggle recent/dial). Latest 50, naam/number/type/time. */
    private fun sendPhoneRecents() {
        fun reply(list: org.json.JSONArray, error: String,
                  needsPerm: Boolean) {
            repeat(3) { i ->
                try {
                    val r = Hub.sendCommandDetailed(this,
                        "desktop", "phone_recents",
                        JSONObject().put("recents", list)
                            .put("error", error)
                            .put("needsCallLogPermission",
                                needsPerm))
                    if (r is Hub.Result.Ok) return
                } catch (e: Exception) {
                    Log.w(TAG, "Sending recents failed", e)
                }
                if (i < 2) try { Thread.sleep(800) }
                    catch (_: Exception) {}
            }
        }
        if (!hasPermission(Manifest.permission.READ_CALL_LOG)) {
            reply(org.json.JSONArray(),
                "Allow Phone permission on the phone so " +
                "recent calls show on the Mac.", true)
            return
        }
        try {
            val arr = org.json.JSONArray()
            contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.NUMBER,
                    CallLog.Calls.CACHED_NAME,
                    CallLog.Calls.TYPE, CallLog.Calls.DATE,
                    CallLog.Calls.DURATION),
                null, null,
                CallLog.Calls.DATE + " DESC")?.use { c ->
                // Dialpad ke 4 recent naam (rn v3.85): naam
                // CallLog ke CACHED_NAME se hi aayega, Contacts
                // permission nahi lagegi. Pehli 50 entries
                // bina naam ki hon to bhi peeche ke naam wale
                // recent mil jayein, isliye 300 tak scan karke
                // kam se kam 4 alag naam wale pakke bhejo.
                var scanned = 0
                val namedKeys = HashSet<String>()
                while (c.moveToNext() && scanned < 300 &&
                    (arr.length() < 50 || namedKeys.size < 4)) {
                    scanned++
                    val number = c.getString(0)?.trim().orEmpty()
                    if (number.isBlank()) continue
                    val name = c.getString(1)?.trim().orEmpty()
                    val key = number.filter { it.isDigit() }
                        .takeLast(10)
                    val named = name.isNotBlank() &&
                        name != number && key !in namedKeys
                    if (arr.length() >= 50 && !named) continue
                    if (named) namedKeys.add(key)
                    arr.put(JSONObject()
                        .put("number", number)
                        .put("name", name)
                        .put("type", c.getInt(2))
                        .put("ts", c.getLong(3))
                        .put("duration", c.getLong(4)))
                }
            }
            reply(arr, "", false)
        } catch (e: Exception) {
            Log.e(TAG, "Reading recents failed", e)
            reply(org.json.JSONArray(),
                "Recent calls could not be read on the phone: " +
                (e.message ?: "unknown error"), false)
        }
    }

    /** Asal speaker haalat: naya communication-device rasta
     *  ya purana speakerphone flag, dono mein se jo sach ho. */
    private fun speakerOnNow(): Boolean {
        val audio = audioManager()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val dev = audio.communicationDevice
                if (dev != null && dev.type ==
                        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
                    return true
            }
        } catch (_: Exception) {}
        return try {
            @Suppress("DEPRECATION") audio.isSpeakerphoneOn
        } catch (_: Exception) { false }
    }

    private fun muteOnNow(): Boolean =
        if (callStateNow == "ringing") ringMuted
        else try { audioManager().isMicrophoneMute }
            catch (_: Exception) { false }

    /** Speaker asal mein badlo: pehle naya Android 12+
     *  communication-device rasta + purana flag, phir bhi
     *  na badle to dialer ka apna Speaker button dabao. */
    private fun applySpeaker(target: Boolean): Boolean {
        val audio = audioManager()
        fun viaAudio() {
            try {
                if (Build.VERSION.SDK_INT >=
                        Build.VERSION_CODES.S) {
                    if (target) {
                        val dev = audio
                            .availableCommunicationDevices
                            .firstOrNull { it.type ==
                                AudioDeviceInfo
                                    .TYPE_BUILTIN_SPEAKER }
                        if (dev != null)
                            audio.setCommunicationDevice(dev)
                    } else {
                        val ear = audio
                            .availableCommunicationDevices
                            .firstOrNull { it.type ==
                                AudioDeviceInfo
                                    .TYPE_BUILTIN_EARPIECE }
                        if (ear != null)
                            audio.setCommunicationDevice(ear)
                        else audio.clearCommunicationDevice()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Communication device failed", e)
            }
            try {
                @Suppress("DEPRECATION")
                audio.isSpeakerphoneOn = target
            } catch (_: Exception) {}
        }
        viaAudio()
        if (speakerOnNow() == target) return true
        // Telecom ne AudioManager ki baat nahi maani —
        // dialer ka asal button hi pakka rasta hai.
        val clicked = LiveControlService.instance
            ?.clickCallControl("speaker", target,
                speakerOnNow()) ?: false
        if (clicked) {
            try { Thread.sleep(450) } catch (_: Exception) {}
            if (speakerOnNow() == target) return true
        }
        viaAudio()
        try { Thread.sleep(250) } catch (_: Exception) {}
        return speakerOnNow() == target
    }

    /** Mute asal mein badlo: microphone mute + dialer ka
     *  apna Mute button fallback (upar wali jad). */
    private fun applyMute(target: Boolean): Boolean {
        val audio = audioManager()
        try { audio.isMicrophoneMute = target }
            catch (_: Exception) {}
        if (muteOnNow() == target) return true
        val clicked = LiveControlService.instance
            ?.clickCallControl("mute", target,
                muteOnNow()) ?: false
        if (clicked) {
            try { Thread.sleep(450) } catch (_: Exception) {}
            if (muteOnNow() == target) return true
        }
        try { audio.isMicrophoneMute = target }
            catch (_: Exception) {}
        try { Thread.sleep(250) } catch (_: Exception) {}
        return muteOnNow() == target
    }

    private fun startMacCallAudio() {
        macCallAudioDesired = true
        desiredSpeaker = true
        desiredMute = false
        desiredAudioUntil = System.currentTimeMillis() + 180_000L
        // Microphone foreground-service type ke saath dobara
        // foreground karo (Android 14+); permission na ho to
        // bridge saaf error Mac ko bhejega.
        try { startInForeground() } catch (_: Exception) {}
        callAudioBridge.start(
            isOngoing = { callStateNow == "ongoing" },
            ensureSpeakerAndMic = {
                desiredSpeaker = true
                desiredMute = false
                if (!speakerOnNow()) applySpeaker(true)
                if (audioManager().isMicrophoneMute) applyMute(false)
                // Far-end voice phone speaker se mic tak jaati
                // hai; call volume kam ho to Mac par awaaz
                // dab jaati thi (rn repeat). Mac route par
                // voice-call volume poora, band hone par wapas.
                try {
                    val audio = audioManager()
                    if (previousVoiceCallVolume == null)
                        previousVoiceCallVolume = audio
                            .getStreamVolume(
                                AudioManager.STREAM_VOICE_CALL)
                    val maxVol = audio.getStreamMaxVolume(
                        AudioManager.STREAM_VOICE_CALL)
                    if (audio.getStreamVolume(
                            AudioManager.STREAM_VOICE_CALL) < maxVol)
                        audio.setStreamVolume(
                            AudioManager.STREAM_VOICE_CALL,
                            maxVol, 0)
                } catch (_: Exception) {}
            })
        AppState.setLiveStatus(
            "Call audio on Mac — Mac microphone and speaker")
        AppState.notifyChanged()
    }

    private fun stopMacCallAudio() {
        macCallAudioDesired = false
        try { callAudioBridge.stop() } catch (_: Exception) {}
        try {
            previousVoiceCallVolume?.let { vol ->
                audioManager().setStreamVolume(
                    AudioManager.STREAM_VOICE_CALL, vol, 0)
            }
        } catch (_: Exception) {}
        previousVoiceCallVolume = null
    }

    private fun handleCallCommand(action: String) {
        if (!callControlEnabled()) {
            reportCallError(action,
                "Call control is turned off in Settings.")
            return
        }
        val audio = audioManager()
        when {
            action.startsWith("dial:") -> {
                // Mac se number dial karke call (rn).
                val number = action.removePrefix("dial:").trim()
                if (number.isBlank()) {
                    reportCallError(action, "No number to dial.")
                    return
                }
                if (!hasPermission(Manifest.permission.CALL_PHONE)) {
                    reportCallError(action,
                        "Dialling from the Mac needs the Call " +
                        "permission. Tap Allow on phone on the Mac.")
                    return
                }
                try {
                    val intent = Intent(Intent.ACTION_CALL,
                        Uri.parse("tel:" + Uri.encode(number)))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                    // Mac se call = hamesha speaker par (rn);
                    // baad mein Speaker control se adjust ho
                    // sakta hai (speaker_off desired badal
                    // deta hai, ye dobara on nahi karega).
                    desiredSpeaker = true
                    desiredAudioUntil =
                        System.currentTimeMillis() + 180_000L
                    startMacCallAudio()
                    lastDialAt = System.currentTimeMillis()
                    callNumberNow = number
                    lastCallReport = null
                    AppState.setLiveStatus("Calling $number…")
                    AppState.notifyChanged()
                    reportCallStateOnce("ongoing", number)
                } catch (e: Exception) {
                    Log.e(TAG, "Dialling failed", e)
                    reportCallError(action,
                        "Call could not be dialled: ${e.message}")
                }
            }
            action == "answer" -> {
                if (!hasPermission(Manifest.permission.ANSWER_PHONE_CALLS)) {
                    reportCallError(
                        action,
                        "Answering from the Mac needs the Answer phone calls " +
                            "permission. Grant it to MyDesk in app settings."
                    )
                    return
                }
                try {
                    val telecom =
                        getSystemService(Context.TELECOM_SERVICE) as TelecomManager
                    startMacCallAudio()
                    telecom.acceptRingingCall()
                } catch (e: Exception) {
                    Log.e(TAG, "Answering call failed", e)
                    reportCallError(action, "Call could not be answered: ${e.message}")
                }
            }
            action == "reject" || action == "end" -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                    reportCallError(
                        action,
                        "Ending calls from the Mac needs Android 9 or above."
                    )
                    return
                }
                if (!hasPermission(Manifest.permission.ANSWER_PHONE_CALLS)) {
                    reportCallError(
                        action,
                        "Ending calls from the Mac needs the Answer phone calls " +
                            "permission. Grant it to MyDesk in app settings."
                    )
                    return
                }
                try {
                    stopMacCallAudio()
                    val telecom =
                        getSystemService(Context.TELECOM_SERVICE) as TelecomManager
                    if (!telecom.endCall()) {
                        reportCallError(action, "There is no call to end.")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Ending call failed", e)
                    reportCallError(action, "Call could not be ended: ${e.message}")
                }
            }
            action == "mute" || action == "unmute" -> {
                val target = action == "mute"
                try {
                    if (callStateNow == "ringing") {
                        // Incoming call Mute (rn): sirf ghanti
                        // band, DND kabhi nahi. Call uthte/khatam
                        // hote hi ring wapas khul jaati hai.
                        audio.adjustStreamVolume(
                            AudioManager.STREAM_RING,
                            if (target) AudioManager.ADJUST_MUTE
                            else AudioManager.ADJUST_UNMUTE, 0)
                        ringMuted = target
                    } else if (macCallAudioDesired) {
                        // Mute Mac mic par hai (server); phone mic
                        // khula rahega taaki Mac awaaz call mein jaye.
                        desiredMute = false
                        desiredAudioUntil =
                            System.currentTimeMillis() + 180_000L
                        if (audio.isMicrophoneMute) applyMute(false)
                    } else {
                        desiredMute = target
                        desiredAudioUntil =
                            System.currentTimeMillis() + 12_000L
                        if (!applyMute(target)) {
                            reportCallError(action,
                                "Mute could not be changed on " +
                                "the phone. Keep the call " +
                                "screen open on the phone and " +
                                "allow Live Control " +
                                "(Accessibility) for MyDesk, " +
                                "then tap Mute again.")
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Mute change failed", e)
                    reportCallError(action, "Mute could not be changed: ${e.message}")
                }
                lastCallReport = null
                reportCallStateOnce(callStateNow, callNumberNow)
            }
            action == "audio_mac_on" -> {
                startMacCallAudio()
                lastCallReport = null
                reportCallStateOnce(callStateNow, callNumberNow)
            }
            action == "audio_mac_off" -> {
                stopMacCallAudio()
                lastCallReport = null
                reportCallStateOnce(callStateNow, callNumberNow)
            }
            action == "speaker_on" || action == "speaker_off" -> {
                val target = action == "speaker_on"
                try {
                    // v4.02 (rn): Speaker = phone loudspeaker hi;
                    // Mac voice alag audio_mac_on toggle se.
                    // Loudspeaker band karne par Mac bridge bhi
                    // band, kyunki use loudspeaker chahiye.
                    if (!target && macCallAudioDesired)
                        stopMacCallAudio()
                    desiredSpeaker = target
                    desiredAudioUntil =
                        System.currentTimeMillis() + 180_000L
                    if (!applySpeaker(target)) {
                        reportCallError(action,
                            "Speaker could not be changed on " +
                            "the phone. Keep the call screen " +
                            "open on the phone and allow Live " +
                            "Control (Accessibility) for " +
                            "MyDesk, then tap Speaker again.")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Speaker change failed", e)
                    reportCallError(action, "Speaker could not be changed: ${e.message}")
                }
                lastCallReport = null
                reportCallStateOnce(callStateNow, callNumberNow)
            }
            else -> Log.w(TAG, "Ignoring unknown call command: $action")
        }
    }

    private fun reportCallError(action: String, message: String) {
        AppState.setLiveStatus(message)
        AppState.notifyChanged()
        val state = callStateNow
        val num = callNumberNow
        executor.execute {
            try {
                Hub.reportCallState(this, state, num,
                    callerName(num), speakerOnNow(),
                    muteOnNow(), message)
            } catch (e: Exception) {
                Log.e(TAG, "Reporting call error failed", e)
            }
        }
    }

    // ------------------------------------------------------------------
    // Reports: device, media, wallpaper
    // ------------------------------------------------------------------

    // Phone CPU/RAM live real values Mac ko (rn v6.05):
    // CPU /proc/stat ke do sample ke antar se, RAM
    // ActivityManager se. GPU utilization ka Android
    // public API nahi hai — gpu -1 bhejte hain taaki
    // Mac "—" dikhaye, jhootha number kabhi nahi.
    private fun phoneCpuPercent(): Int {
        return try {
            val line = java.io.File("/proc/stat")
                .bufferedReader().use { it.readLine() }
                ?: return -1
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size < 8 || parts[0] != "cpu") return -1
            val nums = parts.drop(1).map { it.toLong() }
            val idle = nums[3] + nums[4]
            val total = nums.sum()
            val prevTotal = prevCpuTotal
            val prevIdle = prevCpuIdle
            prevCpuTotal = total; prevCpuIdle = idle
            if (prevTotal < 0 || total <= prevTotal) -1
            else {
                val dTotal = total - prevTotal
                val dIdle = idle - prevIdle
                ((dTotal - dIdle) * 100 / dTotal)
                    .toInt().coerceIn(0, 100)
            }
        } catch (_: Exception) { -1 }
    }

    private fun phoneRamPercent(): Int {
        return try {
            val am = getSystemService(
                ACTIVITY_SERVICE) as ActivityManager
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            if (info.totalMem <= 0) -1
            else ((info.totalMem - info.availMem) * 100 /
                info.totalMem).toInt().coerceIn(0, 100)
        } catch (_: Exception) { -1 }
    }

    private fun buildDeviceReport(): JSONObject {
        val batteryIntent = registerReceiver(
            null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        )
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val batteryPercent =
            if (level >= 0 && scale > 0) (level * 100 / scale).coerceIn(0, 100) else -1
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val plugged = batteryIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL || plugged != 0

        var storageUsedGb = 0.0
        var storageTotalGb = 0.0
        try {
            val stat = StatFs(Environment.getDataDirectory().path)
            val total = stat.totalBytes
            val available = stat.availableBytes
            storageTotalGb = round2(total / 1_000_000_000.0)
            storageUsedGb = round2((total - available) / 1_000_000_000.0)
        } catch (e: Exception) {
            Log.w(TAG, "Reading storage failed", e)
        }

        // Mute bina DND ke hota hai (volume zero), isliye mode
        // stored state se aata hai, sirf ringerMode se nahi.
        val ringerMode = storedRingerMode()
        val hotspot = hotspotDataJson()

        val report = JSONObject()
            .put("screenLong", maxOf(
                resources.displayMetrics.widthPixels,
                resources.displayMetrics.heightPixels))
            .put("screenShort", minOf(
                resources.displayMetrics.widthPixels,
                resources.displayMetrics.heightPixels))
            .put("battery", batteryPercent)
            .put("cpu", phoneCpuPercent())
            .put("gpu", -1)
            .put("ram", phoneRamPercent())
            .put("charging", charging)
            .put("model", Build.MODEL)
            .put("name", deviceName())
            .put("storageUsedGB", storageUsedGb)
            .put("storageTotalGB", storageTotalGb)
            .put("storage_used", (storageUsedGb * 1073741824.0).toLong())
            .put("storage_total", (storageTotalGb * 1073741824.0).toLong())
            .put("ringer", ringerMode)
            .put("volumePercent", musicVolumePercent())
            .put("network", networkType())
            .put("ringerMode", ringerMode)
            .put("notifAccess", NotifListener.hasAccess(this))
            .put("notifListener", NotifListener.isConnected())
            .put("notifLastSentAt",
                Hub.prefs(this).getLong("notif_last_sent_at", 0L) / 1000)
            .put("notifPending", Hub.pendingNotificationCount(this))
            .put("notifLastSeenAt",
                Hub.prefs(this).getLong("notif_last_seen_at", 0L) / 1000)
            .put("notifActiveCount", NotifListener.activeCount())
            .put("notifLastError",
                Hub.prefs(this).getString("notif_last_error", "") ?: "")
            .put("notifListenerConnectedAt",
                Hub.prefs(this).getLong(
                    "notif_listener_connected_at", 0L) / 1000)
            .put("notifLastPostedAt",
                Hub.prefs(this).getLong(
                    "notif_last_posted_at", 0L) / 1000)
            .put("notifLastPostedApp",
                Hub.prefs(this).getString(
                    "notif_last_posted_app", "") ?: "")
            .put("notifLastSeenApp",
                Hub.prefs(this).getString(
                    "notif_last_seen_app", "") ?: "")
            .put("notifLastSentAt2",
                Hub.prefs(this).getLong(
                    "notif_last_sent_at", 0L) / 1000)
            .put("allFilesAccess", hasAllFilesAccess())
            .put("callControlEnabled", callControlEnabled())
            .put("callReadPhoneState",
                hasPermission(Manifest.permission.READ_PHONE_STATE))
            .put("callAnswerPerm",
                hasPermission(Manifest.permission.ANSWER_PHONE_CALLS))
            .put("callDialPerm",
                hasPermission(Manifest.permission.CALL_PHONE))
            .put("callContactsPerm", false)
            .put("callStateNow", callStateNow)
            .put("callNumberNow", callNumberNow)
            .put("callNameNow", callerName(callNumberNow))
            .put("callSpeaker", speakerOnNow())
            .put("callMuted", muteOnNow())
            .put("callMicPerm",
                hasPermission(Manifest.permission.RECORD_AUDIO))
            .put("callAudioRoute", callAudioBridge.route)
            .put("callAudioError", callAudioBridge.error)
            .put("ringing", findRingtone != null)
            .put("bluetooth", bluetoothOn())
            .put("transport", AppState.transport)
            .put("bluetoothConnected", BtLink.connected)
            .put("bluetoothSystemConnected",
                BtLink.systemConnected(this))
            .put("bluetoothDevice", BtLink.deviceName)
            .put("bluetoothError", BtLink.lastError)
            .put("musicVolumePercent", musicVolumePercent())
            .put("latencyMs", AppState.latencyMs)
            // Hotspot/mobile data usage + speed (v1.0.9):
            // asal TrafficStats/NetworkStats values,
            // na mile to -1/null (desktop dash).
            .put("hotspot", hotspot)
            .put("hotspotOn", hotspot.opt("hotspotOn")
                ?: JSONObject.NULL)
            .put("dataUsedTodayBytes",
                hotspot.optLong("dataUsedTodayBytes", -1L))
            .put("mobileRxBytes",
                hotspot.optLong("mobileRxBytes", -1L))
            .put("mobileTxBytes",
                hotspot.optLong("mobileTxBytes", -1L))
            .put("downloadSpeedBps",
                hotspot.optLong("downloadSpeedBps", -1L))
            .put("uploadSpeedBps",
                hotspot.optLong("uploadSpeedBps", -1L))
            // v6.17 (rn): phone ka asal chalta version Mac/PC
            // ke About me dikhe.
            .put("appVersion", try {
                packageManager.getPackageInfo(packageName, 0)
                    .versionName ?: ""
            } catch (e: Exception) { "" })
            .put("appVersionCode", try {
                packageManager.getPackageInfo(packageName, 0)
                    .longVersionCode
            } catch (e: Exception) { 0L })
        // DND asal haalat har report mein (rn): system
        // on/off, fallback, permission — Mac/PC isi se
        // bhi sync reh sakte hain.
        return DndSync.addToReport(this, report)
    }

    private fun round2(value: Double): Double = round(value * 100) / 100.0

    private fun networkType(): String {
        return try {
            val connectivity =
                getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = connectivity.activeNetwork ?: return "none"
            val capabilities = connectivity.getNetworkCapabilities(network)
                ?: return "none"
            when {
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                else -> "other"
            }
        } catch (e: Exception) {
            Log.w(TAG, "Reading network type failed", e)
            "unknown"
        }
    }

    private fun reportMediaIfChanged() {
        val controller = activeMediaController()
        val notifAccess = NotifListener.hasAccess(this)
        if (controller == null) {
            // Session na ho tab bhi heartbeat bhejo: pehle kuch
            // report hi nahi hota tha, Mac media ko stale maan kar
            // volume bhi -1 kar deta tha aur Notification Access
            // band hone ki wajah kahin dikhti nahi thi.
            val nowMs = System.currentTimeMillis()
            val signature = "none|$notifAccess|${musicVolumePercent()}"
            if (!hadMediaSession && signature == lastMediaSignature &&
                nowMs - lastMediaReportAt < 2_000L) return
            hadMediaSession = false
            lastAlbumArtKey = null
            lastAlbumArtB64 = ""
            lastMediaSignature = signature
            lastMediaReportAt = nowMs
            Hub.reportMedia(
                this,
                JSONObject()
                    .put("app", "")
                    .put("title", "")
                    .put("artist", "")
                    .put("playing", false)
                    .put("positionMs", -1L)
                    .put("durationMs", -1L)
                    .put("position", -1L)
                    .put("duration", -1L)
                    .put("notifAccess", notifAccess)
                    .put("hasSession", false)
                    .put("volumePercent", musicVolumePercent())
            )
            return
        }
        hadMediaSession = true
        val metadata = controller.metadata
        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: ""
        val album = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty()
        val durationMs =
            metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        val playback = controller.playbackState
        val playing = playback?.state == PlaybackState.STATE_PLAYING
        var positionMs = playback?.position ?: 0L
        if (playing && playback != null) {
            val elapsed = System.currentTimeMillis() - playback.lastPositionUpdateTime
            if (elapsed in 0..10_000) {
                positionMs += (elapsed * playback.playbackSpeed).toLong()
            }
        }
        if (durationMs > 0) positionMs = positionMs.coerceIn(0L, durationMs)
        val app = appLabel(controller.packageName)
        val volumePercent = musicVolumePercent()

        // Report on any visible change; while playing, position progress
        // counts as a change so the Mac seek bar stays live.
        val signature = listOf(
            app, title, artist, playing.toString(), durationMs.toString(),
            volumePercent.toString(),
            if (playing) (positionMs / 500L).toString() else "paused"
        ).joinToString("|")
        // Heartbeat at least every second even when paused/unchanged,
        // so the Mac knows this media status is live, not stale.
        val nowMs = System.currentTimeMillis()
        if (signature == lastMediaSignature &&
            nowMs - lastMediaReportAt < 1_000L) return
        lastMediaSignature = signature
        lastMediaReportAt = nowMs

        // Song ka naam sirf asal mein play hote waqt (rn):
        // paused/stopped session ka purana title Mac par
        // "Now playing" mein nahi dikhega. Volume live rahega.
        val report = JSONObject()
            .put("app", if (playing) app else "")
            .put("title", if (playing) title else "")
            .put("artist", if (playing) artist else "")
            .put("album", if (playing) album else "")
            .put("playing", playing)
            .put("positionMs", if (playing) positionMs else -1L)
            .put("durationMs", if (playing) durationMs else -1L)
            .put("position", if (playing) positionMs else -1L)
            .put("duration", if (playing) durationMs else -1L)
            .put("notifAccess", notifAccess)
            .put("hasSession", true)
            .put("volumePercent", volumePercent)

        // Thumbnail (rn: Mac media control mein thumbnail nahi
        // dikhta tha). Jad: art sirf gaana badalne wali ek
        // report mein jaata tha, agli 1-second report mein art
        // hota hi nahi tha — Mac thumbnail hata deta tha, isliye
        // dikhta hi nahi tha. Ab art cache hota hai aur har
        // report ke saath jaata hai (chhota 192px JPEG).
        // Dusri jad: YouTube/YT Music jaise app bitmap nahi,
        // sirf art URI dete hain — URI se bhi art laya jaata hai.
        val songKey = if (playing) "$app|$title|$artist" else ""
        if (!playing) {
            lastAlbumArtKey = null
            lastAlbumArtB64 = ""
        } else if (songKey != lastAlbumArtKey) {
            lastAlbumArtKey = songKey
            lastAlbumArtB64 = loadAlbumArt(metadata)
        }
        if (playing && lastAlbumArtB64.isNotBlank()) {
            report.put("art", lastAlbumArtB64)
            report.put("albumArt", lastAlbumArtB64)
            lastAlbumArtSentAt = nowMs
        }
        Hub.reportMedia(this, report)
    }

    /** Album art / video thumbnail: bitmap pehle, phir URI
     *  (content:// ya https://, chhota download, cache ke liye
     *  base64 JPEG). Na mile to khaali — Mac fallback dikhayega. */
    private fun loadAlbumArt(metadata: MediaMetadata?): String {
        if (metadata == null) return ""
        try {
            var art = metadata.getBitmap(
                MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_ART)
                ?: metadata.getBitmap(
                    MediaMetadata.METADATA_KEY_DISPLAY_ICON)
            if (art == null) {
                val uriText = listOf(
                    MediaMetadata.METADATA_KEY_ALBUM_ART_URI,
                    MediaMetadata.METADATA_KEY_ART_URI,
                    MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI)
                    .firstNotNullOfOrNull {
                        metadata.getString(it)?.takeIf { u ->
                            u.isNotBlank() } }
                if (!uriText.isNullOrBlank()) {
                    art = try {
                        val uri = android.net.Uri.parse(uriText)
                        val bytes = when (uri.scheme) {
                            "content", "file", "android.resource" ->
                                contentResolver.openInputStream(uri)
                                    ?.use { it.readBytes() }
                            "http", "https" -> {
                                val conn = java.net.URL(uriText)
                                    .openConnection() as
                                    java.net.HttpURLConnection
                                conn.connectTimeout = 4000
                                conn.readTimeout = 4000
                                conn.instanceFollowRedirects = true
                                conn.inputStream.use { input ->
                                    val buf = ByteArrayOutputStream()
                                    val chunk = ByteArray(8192)
                                    var total = 0
                                    while (true) {
                                        val n = input.read(chunk)
                                        if (n < 0) break
                                        total += n
                                        if (total > 512 * 1024) break
                                        buf.write(chunk, 0, n)
                                    }
                                    buf.toByteArray()
                                }
                            }
                            else -> null
                        }
                        if (bytes != null && bytes.isNotEmpty())
                            android.graphics.BitmapFactory
                                .decodeByteArray(bytes, 0, bytes.size)
                        else null
                    } catch (e: Exception) {
                        Log.w(TAG, "Album art URI load failed: " +
                            e.message)
                        null
                    }
                }
            }
            if (art == null) return ""
            val scaled = if (art.width > 192 || art.height > 192) {
                val scale = 192f / maxOf(art.width, art.height)
                Bitmap.createScaledBitmap(
                    art,
                    (art.width * scale).toInt().coerceAtLeast(1),
                    (art.height * scale).toInt().coerceAtLeast(1),
                    true)
            } else art
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 75, out)
            if (scaled !== art) scaled.recycle()
            return Base64.encodeToString(
                out.toByteArray(), Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.w(TAG, "Encoding album art failed", e)
            return ""
        }
    }

    private fun appLabel(packageName: String?): String {
        if (packageName.isNullOrBlank()) return ""
        return try {
            val info = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(info).toString()
        } catch (e: Exception) {
            packageName
        }
    }

    /**
     * Send the phone wallpaper to the Mac once per connection. Failure
     * (usually a missing storage/wallpaper permission) is surfaced in the
     * live status and log — never silently skipped.
     */
    private fun sendPhoneWallpaper() {
        try {
            val wallpaperManager = android.app.WallpaperManager.getInstance(this)
            // Android 13+ par .drawable aksar SecurityException deta
            // hai — pehle wallpaper file, phir peek, phir drawable.
            // Home wallpaper na mile to lock wallpaper try karo
            // (ColorOS par ek fail, dusra chal sakta hai) — Mac
            // par checkmark ki jagah asal wallpaper dikhe (rn).
            var fileBitmap: android.graphics.Bitmap? = null
            for (flag in intArrayOf(
                    android.app.WallpaperManager.FLAG_SYSTEM,
                    android.app.WallpaperManager.FLAG_LOCK)) {
                if (fileBitmap != null) break
                fileBitmap = try {
                    wallpaperManager.getWallpaperFile(flag)?.use { pfd ->
                        android.graphics.BitmapFactory
                            .decodeFileDescriptor(pfd.fileDescriptor)
                    }
                } catch (e: Exception) { null }
            }
            val drawable = if (fileBitmap != null)
                android.graphics.drawable.BitmapDrawable(resources, fileBitmap)
            else try { wallpaperManager.peekDrawable() }
                catch (e: Exception) { null }
                ?: wallpaperManager.drawable
                ?: throw IllegalStateException("wallpaper drawable was empty")
            val sourceWidth = drawable.intrinsicWidth.takeIf { it > 0 } ?: 720
            val sourceHeight = drawable.intrinsicHeight.takeIf { it > 0 } ?: 1280
            val scale = minOf(720f / sourceWidth, 1280f / sourceHeight, 1f)
            val bitmap = drawableToBitmap(
                drawable,
                (sourceWidth * scale).toInt().coerceAtLeast(1),
                (sourceHeight * scale).toInt().coerceAtLeast(1)
            )
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 70, out)
            bitmap.recycle()
            val payload = JSONObject()
                .put("image", Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))
            val result = Hub.sendCommandDetailed(this, "desktop", "phone_wallpaper", payload)
            if (result is Hub.Result.Ok) wallpaperSentForConnection = true
            if (result is Hub.Result.Err) {
                val message = "Phone wallpaper could not be sent to the MacBook" +
                    (result.message.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ".")
                Log.w(TAG, message)
            }
        } catch (e: SecurityException) {
            val message =
                "Phone wallpaper could not be read: permission missing. " +
                    "Grant Photos/Storage permission to MyDesk to show it on the Mac."
            Log.e(TAG, message, e)
        } catch (e: Exception) {
            val message =
                "Phone wallpaper could not be sent: ${e.message ?: "unknown error"}"
            Log.e(TAG, message, e)
        }
    }

    // ------------------------------------------------------------------
    // Clipboard (manual send only)
    // ------------------------------------------------------------------

    private fun currentClipboardText(): String {
        return try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(this)
                ?.toString()
                ?.trim()
                .orEmpty()
        } catch (e: Exception) {
            Log.w(TAG, "Reading clipboard failed", e)
            ""
        }
    }

    // Notification clipboard (rn repeat): app open NAHI.
    // Pehle invisible activity bhi MyDesk task saamne le
    // aati thi. Ab overlay permission ho to 1x1 transparent
    // focusable overlay ek pal focus lekar clipboard
    // padhta hai — koi activity nahi, peeche wali app/home
    // waisi ki waisi, sirf toast. Permission na ho to
    // sudhri invisible activity fallback (finishAndRemoveTask).
    private fun sendClipboardNoApp() {
        // 1) Seedha padhkar dekho (kabhi-kabhi mil jaata hai).
        val direct = currentClipboardText()
        if (direct.isNotEmpty()) {
            executor.execute { sendClipboardNow(direct) }
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            launchClipboardFallback()
            return
        }
        // 2) Focusable overlay: pehle 1x1 alpha-0 window ko
        // Android focus hi nahi deta tha — app khulna band
        // ho gaya par clipboard Mac gaya hi nahi (rn repeat).
        // Ab chhoti par asal window (alpha 0.01), window-focus
        // suno aur 1.8 second tak baar-baar padho (notification
        // shade band hone mein bhi waqt lagta hai).
        try {
            val wm = getSystemService(WINDOW_SERVICE)
                as android.view.WindowManager
            val v = android.view.View(this)
            v.isFocusable = true
            v.isFocusableInTouchMode = true
            val lp = android.view.WindowManager.LayoutParams(
                dpS(48), dpS(48),
                android.view.WindowManager.LayoutParams
                    .TYPE_APPLICATION_OVERLAY,
                android.view.WindowManager.LayoutParams
                    .FLAG_NOT_TOUCH_MODAL or
                    android.view.WindowManager.LayoutParams
                        .FLAG_LAYOUT_IN_SCREEN,
                android.graphics.PixelFormat.TRANSLUCENT)
            lp.gravity = android.view.Gravity.TOP or
                android.view.Gravity.LEFT
            lp.alpha = 0.01f
            var doneClip = false
            var tries = 0
            fun finishClip(text: String) {
                if (doneClip) return
                doneClip = true
                try { wm.removeView(v) } catch (_: Exception) {}
                if (text.isNotEmpty())
                    executor.execute { sendClipboardNow(text) }
                else launchClipboardFallback()
            }
            fun tryRead() {
                if (doneClip) return
                val text = currentClipboardText()
                if (text.isNotEmpty()) { finishClip(text); return }
                if (++tries >= 12) { finishClip(""); return }
                mainHandler.postDelayed({ tryRead() }, 150)
            }
            v.viewTreeObserver.addOnWindowFocusChangeListener {
                has -> if (has) mainHandler.post { tryRead() } }
            wm.addView(v, lp)
            v.requestFocus()
            mainHandler.postDelayed({ tryRead() }, 200)
        } catch (e: Exception) {
            Log.w(TAG, "Clipboard overlay failed", e)
            launchClipboardFallback()
        }
    }

    // 3) Aakhiri rasta: alag-task invisible activity ek pal
    // focus lekar clipboard padhti hai, task samet gayab —
    // MyDesk ka UI kabhi saamne nahi aata.
    private fun launchClipboardFallback() {
        try {
            startActivity(
                Intent(this, ClipboardSendActivity::class.java)
                    .setAction("com.rn.twindesk.SEND_CLIPBOARD")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION))
        } catch (e: Exception) {
            Log.w(TAG, "Clipboard fallback failed", e)
            toast("Clipboard not sent. Copy something and " +
                "tap Send clipboard to Mac again.")
        }
    }

    private fun sendClipboardNow(textOverride: String? = null) {
        if (!Hub.hasValidPin(this)) {
            val message =
                "Clipboard not sent: phone is not paired with a Mac yet."
            AppState.setLiveStatus(message)
            AppState.notifyChanged()
            toast(message)
            return
        }
        // Override aaya hai to wahi asal clipboard hai
        // (khaali ho to khaali hi — background mein dobara
        // padhna hamesha khaali deta tha).
        val text = textOverride?.trim()
            ?: currentClipboardText()
        if (text.isEmpty()) {
            // App open NAHI (rn): khaali clipboard par sirf
            // toast, MyDesk foreground nahi khulega.
            val message = "Clipboard is empty. Copy something " +
                "and tap Send clipboard to Mac again."
            AppState.setLiveStatus(message)
            AppState.notifyChanged()
            toast(message)
            return
        }
        val result = try {
            Hub.sendClipDetailed(this, text)
        } catch (e: Exception) {
            Log.e(TAG, "Sending clipboard failed", e)
            null
        }
        if (result is Hub.Result.Ok) {
            lastSentClip = text
            sendDesktop(
                "clipboard_history_item",
                JSONObject().put("text", text)
            )
            AppState.addClipboardHistory(this, text)
            AppState.setLiveStatus("Clipboard sent to MacBook ✓")
            toast("Clipboard sent to MacBook ✓")
        } else {
            val message = "Clipboard not sent: " +
                ((result as? Hub.Result.Err)?.message?.takeIf { it.isNotBlank() }
                    ?: "could not reach the Mac. Check both devices are on the same Wi-Fi.")
            AppState.setLiveStatus(message)
            toast(message)
        }
        AppState.notifyChanged()
    }

    // ------------------------------------------------------------------
    // Desktop messaging helpers
    // ------------------------------------------------------------------

    private fun sendDesktop(action: String, data: JSONObject): Boolean {
        return try {
            val result = Hub.sendCommandDetailed(this, "desktop", action, data)
            if (result is Hub.Result.Err) {
                Log.w(TAG, "Desktop command $action not delivered: ${result.message}")
            }
            result is Hub.Result.Ok
        } catch (e: Exception) {
            Log.e(TAG, "Desktop command $action failed", e)
            false
        }
    }

    private fun sendToggleError(action: String, message: String) {
        executor.execute {
            sendDesktop(
                "toggle_error",
                JSONObject().put("action", action).put("message", message)
            )
        }
    }

    private fun sendDesktopError(action: String, message: String) {
        executor.execute {
            sendDesktop(
                "phone_error",
                JSONObject().put("action", action).put("message", message)
            )
        }
    }

    // ------------------------------------------------------------------
    // Parsing helpers (command data may be JSON or a plain value)
    // ------------------------------------------------------------------

    private fun stringField(json: JSONObject?, raw: String, vararg keys: String): String {
        if (json != null) {
            for (key in keys) {
                val value = json.optString(key)
                if (value.isNotBlank()) return value
            }
            return ""
        }
        return raw.trim()
    }

    private fun boolField(json: JSONObject?, raw: String, vararg keys: String): Boolean? {
        if (json != null) {
            for (key in keys) {
                if (json.has(key)) {
                    return when (val value = json.opt(key)) {
                        is Boolean -> value
                        is Number -> value.toInt() != 0
                        is String -> parseBool(value)
                        else -> null
                    }
                }
            }
            return null
        }
        return parseBool(raw.trim())
    }

    private fun parseBool(value: String): Boolean? = when (value.lowercase()) {
        "true", "on", "1", "yes" -> true
        "false", "off", "0", "no" -> false
        else -> null
    }

    private fun intField(json: JSONObject?, raw: String, vararg keys: String): Int {
        if (json != null) {
            for (key in keys) {
                if (json.has(key)) return json.optInt(key, 0)
            }
            return 0
        }
        return raw.trim().toIntOrNull() ?: 0
    }

    private fun longField(json: JSONObject?, raw: String, vararg keys: String): Long {
        if (json != null) {
            for (key in keys) {
                if (json.has(key)) return json.optLong(key, 0L)
            }
            return 0L
        }
        return raw.trim().toLongOrNull() ?: 0L
    }

    private fun doubleField(json: JSONObject?, key: String): Double {
        return json?.optDouble(key, 0.0) ?: 0.0
    }

    // ------------------------------------------------------------------
    // Notifications / intents / misc
    // ------------------------------------------------------------------

    private fun hasPermission(permission: String): Boolean =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun mainActivityIntent(extraAction: String?): Intent {
        return Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (!extraAction.isNullOrBlank()) {
                putExtra("action", extraAction)
                putExtra(extraAction, true)
            }
        }
    }

    private fun openMainActivity(extraAction: String?) {
        try {
            startActivity(mainActivityIntent(extraAction))
        } catch (e: Exception) {
            Log.w(TAG, "Opening MyDesk from the background was blocked", e)
        }
    }

    private fun openSettingsOrNotify(intent: Intent, title: String, text: String) {
        val settingsIntent = Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(settingsIntent)
        } catch (e: Exception) {
            Log.w(TAG, "Opening settings from the background was blocked", e)
        }
        // Always leave a tappable notification too: background activity
        // starts can be silently dropped on modern Android.
        showSimpleNotification(PROMPT_NOTIFICATION_ID, title, text, settingsIntent)
    }

    /** Camera stream chalte waqt notification par
     *  Stop button, taaki app band karke bhi band ho. */
    private fun showCameraNotification() {
        createChannels()
        val stopIntent = PendingIntent.getService(
            this, CAMERA_NOTIFICATION_ID,
            Intent(this, SyncService::class.java)
                .setAction("camera_stop"),
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE)
        val notification = notificationBuilder(PROMPT_CHANNEL_ID)
            .setContentTitle("Phone camera is on")
            .setContentText(
                "Streaming inside MyDesk on your Mac/PC. " +
                    "Tap Stop to turn the camera off.")
            .setPriority(Notification.PRIORITY_HIGH)
            .setOngoing(true)
            .setContentIntent(stopIntent)
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_media_pause,
                    "Stop camera", stopIntent).build())
            .build()
        notify(CAMERA_NOTIFICATION_ID, notification)
    }

    /**
     * Hotspot / mobile data (v1.0.9): asal values hi
     * jaati hain, fake kabhi nahi. TrafficStats se
     * mobile + total bytes (boot se), do sample ke
     * beech ke asal delta se download/upload speed.
     * NetworkStatsManager se aaj ka mobile usage mile
     * to woh bhi (use Usage Access permission chahiye;
     * na mile to -1, desktop dash dikhayega).
     * Hotspot on hai ya nahi: Android ka public API
     * nahi hai — reflection se mile to asal, warna
     * null (dash). Dhyaan: hotspot se gaya data alag
     * se Android nahi deta; mobile data usage hi
     * sabse paas ki asal value hai.
     */
    private fun hotspotDataJson(): JSONObject {
        val mobileRx = try {
            TrafficStats.getMobileRxBytes()
        } catch (_: Exception) { -1L }
        val mobileTx = try {
            TrafficStats.getMobileTxBytes()
        } catch (_: Exception) { -1L }
        val totalRx = try {
            TrafficStats.getTotalRxBytes()
        } catch (_: Exception) { -1L }
        val totalTx = try {
            TrafficStats.getTotalTxBytes()
        } catch (_: Exception) { -1L }
        val now = System.currentTimeMillis()
        var downBps = lastDownBps
        var upBps = lastUpBps
        var speedSource = ""
        if (lastDataSampleAt > 0L &&
            now - lastDataSampleAt >= 500L
        ) {
            val dtSec = (now - lastDataSampleAt) / 1000.0
            if (mobileRx >= 0 && lastMobileRx >= 0 &&
                mobileTx >= 0 && lastMobileTx >= 0 &&
                mobileRx >= lastMobileRx &&
                mobileTx >= lastMobileTx
            ) {
                downBps = ((mobileRx - lastMobileRx) / dtSec)
                    .toLong()
                upBps = ((mobileTx - lastMobileTx) / dtSec)
                    .toLong()
                speedSource = "mobile"
            } else if (totalRx >= 0 && lastTotalRx >= 0 &&
                totalTx >= 0 && lastTotalTx >= 0 &&
                totalRx >= lastTotalRx &&
                totalTx >= lastTotalTx
            ) {
                downBps = ((totalRx - lastTotalRx) / dtSec)
                    .toLong()
                upBps = ((totalTx - lastTotalTx) / dtSec)
                    .toLong()
                speedSource = "total"
            }
            lastDownBps = downBps
            lastUpBps = upBps
        }
        if (lastDataSampleAt == 0L ||
            now - lastDataSampleAt >= 500L
        ) {
            lastDataSampleAt = now
            lastMobileRx = mobileRx
            lastMobileTx = mobileTx
            lastTotalRx = totalRx
            lastTotalTx = totalTx
        }
        // Aaj ka mobile usage NetworkStats se.
        var todayBytes = -1L
        try {
            val stats = getSystemService(
                Context.NETWORK_STATS_SERVICE)
                as? NetworkStatsManager
            if (stats != null) {
                val cal = java.util.Calendar.getInstance()
                cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
                cal.set(java.util.Calendar.MINUTE, 0)
                cal.set(java.util.Calendar.SECOND, 0)
                cal.set(java.util.Calendar.MILLISECOND, 0)
                @Suppress("DEPRECATION")
                val bucket = stats.querySummaryForDevice(
                    ConnectivityManager.TYPE_MOBILE, null,
                    cal.timeInMillis, now)
                if (bucket != null) {
                    val sum = bucket.rxBytes + bucket.txBytes
                    if (sum >= 0) todayBytes = sum
                }
            }
        } catch (_: Exception) {
            // Usage Access na ho to SecurityException:
            // value -1 rahegi, desktop dash dikhayega.
            todayBytes = -1L
        }
        // Hotspot on/off: public API nahi, reflection.
        var hotspotOn: Boolean? = null
        try {
            val wifi = applicationContext.getSystemService(
                Context.WIFI_SERVICE)
            val method = wifi?.javaClass
                ?.getMethod("isWifiApEnabled")
            hotspotOn = method?.invoke(wifi) as? Boolean
        } catch (_: Exception) {
            hotspotOn = null
        }
        return JSONObject()
            .put("hotspotOn",
                hotspotOn ?: JSONObject.NULL)
            .put("mobileRxBytes", mobileRx)
            .put("mobileTxBytes", mobileTx)
            .put("mobileTotalBytes",
                if (mobileRx >= 0 && mobileTx >= 0)
                    mobileRx + mobileTx else -1L)
            .put("totalRxBytes", totalRx)
            .put("totalTxBytes", totalTx)
            .put("dataUsedTodayBytes", todayBytes)
            .put("downloadSpeedBps", downBps)
            .put("uploadSpeedBps", upBps)
            .put("speedSource", speedSource)
            .put("network", networkType())
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, "MyDesk", NotificationManager.IMPORTANCE_LOW
                ).apply { description = "MyDesk connection and sync" }
            )
        }
        if (manager.getNotificationChannel(QUIET_CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    QUIET_CHANNEL_ID, "MyDesk background",
                    NotificationManager.IMPORTANCE_MIN
                ).apply {
                    description = "MyDesk connection (no status bar icon)"
                    setShowBadge(false)
                }
            )
        }
        if (manager.getNotificationChannel(PROMPT_CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    PROMPT_CHANNEL_ID,
                    "MyDesk screen mirror requests",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description =
                        "Ask before mirroring this phone screen to the Mac"
                }
            )
        }
        if (manager.getNotificationChannel(
                SECOND_MONITOR_CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    SECOND_MONITOR_CHANNEL_ID,
                    "Second monitor",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description =
                        "Opens this phone full screen as the " +
                        "Mac's second monitor"
                    lockscreenVisibility =
                        Notification.VISIBILITY_PUBLIC
                }
            )
        }
        if (manager.getNotificationChannel(FIND_CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    FIND_CHANNEL_ID,
                    "Find Phone",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description =
                        "Rings this phone from your Mac/PC"
                    lockscreenVisibility =
                        Notification.VISIBILITY_PUBLIC
                    setBypassDnd(true)
                }
            )
        }
        if (manager.getNotificationChannel(CONNECT_CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CONNECT_CHANNEL_ID,
                    "MyDesk connection requests",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Ask before a Mac connects to this phone"
                }
            )
        }
    }

    private fun notificationBuilder(channelId: String): Notification.Builder {
        // DND fallback (permission nahi): MyDesk ki
        // notification bina awaaz. Find Phone bahar —
        // ring karna hi uska kaam hai.
        val effectiveChannel =
            if (channelId == FIND_CHANNEL_ID) channelId
            else DndSync.channelFor(this, channelId)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, effectiveChannel)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder.setSmallIcon(android.R.drawable.ic_menu_share)
    }

    private fun notify(id: Int, notification: Notification) {
        try {
            notificationManager().notify(id, notification)
        } catch (e: Exception) {
            Log.e(TAG, "Showing notification $id failed", e)
        }
    }

    private fun cancelNotification(id: Int) {
        try {
            notificationManager().cancel(id)
        } catch (_: Exception) {
        }
    }

    private fun showSimpleNotification(
        id: Int,
        title: String,
        text: String,
        tapIntent: Intent? = null
    ) {
        val builder = notificationBuilder(CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
        val intent = tapIntent ?: mainActivityIntent(null)
        builder.setContentIntent(
            PendingIntent.getActivity(
                this,
                id,
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
        notify(id, builder.build())
    }

    private fun toast(message: String) {
        mainHandler.post {
            Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun startInForeground() {
        // Notification click turant send, app open nahi
        // (rn repeat): body aur action dono service ko —
        // koi activity PendingIntent hi nahi, isliye MyDesk
        // khul hi nahi sakta. Purana stale activity
        // PendingIntent (request 2) cancel kar do.
        try {
            PendingIntent.getActivity(
                this, 2,
                Intent(this, ClipboardSendActivity::class.java),
                PendingIntent.FLAG_NO_CREATE or
                    PendingIntent.FLAG_IMMUTABLE)?.cancel()
        } catch (_: Exception) {}
        val sendClipIntent = PendingIntent.getService(
            this,
            5302,
            Intent(this, SyncService::class.java)
                .setAction("send_clipboard_overlay"),
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = sendClipIntent
        val connected = AppState.connected
        val macName = AppState.macName.ifBlank { "MacBook" }
        val notification = notificationBuilder(QUIET_CHANNEL_ID)
            .setPriority(Notification.PRIORITY_MIN)
            .setShowWhen(false)
            .setContentTitle("MyDesk")
            .setContentText(
                if (connected) {
                    "Connected to $macName"
                } else if (Hub.hasValidPin(this)) {
                    "Connecting to $macName…"
                } else {
                    "Waiting for a MacBook to connect"
                }
            )
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_send,
                    "Send clipboard to Mac",
                    sendClipIntent
                ).build()
            )
            .build()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                var fgType =
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                if (Build.VERSION.SDK_INT >=
                        Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                    hasPermission(Manifest.permission.RECORD_AUDIO))
                    fgType = fgType or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                // Phone camera stream (v1.0.9): camera
                // chalte waqt foreground type camera bhi,
                // warna Android 14+ peeche jaane par
                // camera band kar deta hai.
                if (Build.VERSION.SDK_INT >= 30 &&
                    CameraStream.isRunning &&
                    hasPermission(Manifest.permission.CAMERA))
                    fgType = fgType or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                startForeground(
                    NOTIFICATION_ID, notification, fgType)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Starting sync foreground service failed", e)
            startForeground(NOTIFICATION_ID, notification)
        }
    }
}
