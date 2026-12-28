package com.rn.twindesk

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.google.mlkit.vision.common.InputImage
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONObject
import kotlin.concurrent.thread

/**
 * Desktop se aaye command jo dono raaston (Mac poll /
 * PC poll) par ek jaise chalne chahiye: Universal
 * Search, Notes, Find Phone (PC se bhi), camera
 * start/stop. True = command yahin sambhal liya.
 */
object DesktopCommandDispatch {
    fun handle(
        ctx: android.content.Context, source: String,
        action: String, data: JSONObject
    ): Boolean {
        when (action) {
            "file_search_results" ->
                UniversalSearch.onResults(source, data)
            "file_search_request" ->
                UniversalSearch.handleDesktopSearchRequest(
                    ctx, source, data)
            "file_search_copy_result",
            "file_search_send_result" ->
                UniversalSearch.onCopyReply(source, data)
            "file_search_reveal_result" ->
                UniversalSearch.onRevealReply(source, data)
            // Desktop Universal Search Find: phone par
            // folder kholo, file_reveal_result confirm.
            "file_reveal" ->
                UniversalSearch.handleDesktopFileReveal(
                    ctx, source, data)
            "file_ready" -> return UniversalSearch
                .onFileReady(ctx, source, data)
            "note_upsert", "note_delete",
            "notes_list", "notes_request" ->
                NotesSync.onDesktopCommand(
                    ctx, source, action, data)
            "find_phone", "find_phone_stop" -> {
                try {
                    val intent = Intent(ctx, SyncService::class.java)
                        .setAction(action)
                    if (Build.VERSION.SDK_INT >=
                        Build.VERSION_CODES.O
                    ) ctx.startForegroundService(intent)
                    else ctx.startService(intent)
                } catch (_: Exception) {}
            }
            "camera_webcam_start" -> {
                // Camera permission/UI phone par chahiye:
                // camera screen kholo, user Start dabayega.
                try {
                    ctx.startActivity(
                        Intent(ctx, RemoteToolsActivity::class.java)
                            .putExtra("mode", "camera")
                            .addFlags(
                                Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Exception) {}
                AppState.setLiveStatus(
                    "${UniversalSearch.deviceLabel(source)} " +
                        "asked for the phone camera. Tap " +
                        "Start camera to begin.")
                AppState.notifyChanged()
            }
            "dnd_toggle", "dnd_set", "dnd_state",
            "set_dnd", "do_not_disturb", "dnd_sync" -> {
                // DND teeno device ek saath (rn): Mac/PC
                // se aaye to phone par lage, dusre ko
                // aage jaye, origin ko asal jawab.
                DndSync.applyFromRemote(
                    ctx, source, action, data)
            }
            "camera_webcam_stop" -> {
                if (CameraStream.isRunning) {
                    CameraStream.stop()
                    RemoteToolsActivity.notifyCameraState(
                        ctx, false)
                }
            }
            else -> return false
        }
        return true
    }
}

/**
 * Tools ke naye section (v1.0.9), ek hi activity,
 * mode extra se: "presentation" | "camera" |
 * "search" | "notes" | "screenshot".
 * Har jagah sirf connected device ka option dikhta
 * hai; connected na ho to saaf message, jhootha
 * success kabhi nahi.
 */
class RemoteToolsActivity : Activity() {

    companion object {
        private const val REQ_CAMERA = 71
        private const val REQ_SCREENSHOT = 72
        private const val REQ_OCR_PICK = 73

        /** Camera on/off connected Mac/PC ko batao,
         *  on ho to MJPEG URL ke saath. */
        fun notifyCameraState(
            ctx: android.content.Context, on: Boolean
        ) {
            val appCtx = ctx.applicationContext
            thread(name = "mydesk-camera-notify") {
                val data = JSONObject()
                    .put("state", if (on) "started" else "stopped")
                    .put("running", on)
                    .put("path", CameraStream.PATH)
                    .put("port", CameraStream.PORT)
                if (on) {
                    data.put("url", CameraStream.streamUrl())
                    data.put("ip", CameraStream.phoneIp())
                    data.put("width", CameraStream.frameWidth)
                    data.put("height", CameraStream.frameHeight)
                }
                if (AppState.connected)
                    UniversalSearch.sendToDesktop(
                        appCtx, "mac", "camera_webcam", data)
                if (AppState.pcConnected)
                    UniversalSearch.sendToDesktop(
                        appCtx, "pc", "camera_webcam", data)
            }
        }
    }

    private val bg: Int get() = AppTheme.bg(this)
    private val card: Int get() = AppTheme.card(this)
    private val card2: Int get() = AppTheme.card2(this)
    private val ink: Int get() = AppTheme.ink(this)
    private val muted: Int get() = AppTheme.muted(this)

    private fun dp(v: Int) =
        (v * resources.displayMetrics.density).toInt()

    private fun rounded(fill: Int, r: Int, stroke: Int = 0) =
        GradientDrawable().apply {
            setColor(fill); cornerRadius = dp(r).toFloat()
            if (stroke != 0) setStroke(dp(1), stroke)
        }

    private fun label(
        t: String, size: Float, color: Int,
        bold: Boolean = false
    ) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color)
        includeFontPadding = true
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun bigButton(
        text: String, enabled: Boolean = true,
        click: () -> Unit
    ) = Button(this).apply {
        this.text = text; isAllCaps = false; textSize = 16f
        setTextColor(
            if (enabled) AppTheme.onPrimary(this@RemoteToolsActivity)
            else muted)
        background = rounded(
            if (enabled) AppTheme.teal(this@RemoteToolsActivity)
            else card2, 16, AppTheme.stroke(this@RemoteToolsActivity))
        setPadding(dp(14), dp(14), dp(14), dp(14))
        isEnabled = enabled
        layoutParams = LinearLayout.LayoutParams(-1, -2)
            .apply { topMargin = dp(10) }
        setOnClickListener { click() }
    }

    private fun plainButton(
        text: String, click: () -> Unit
    ) = Button(this).apply {
        this.text = text; isAllCaps = false; textSize = 14f
        setTextColor(ink)
        background = rounded(card2, 14, AppTheme.stroke(this@RemoteToolsActivity))
        setPadding(dp(12), dp(10), dp(12), dp(10))
        setOnClickListener { click() }
    }

    private fun column(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(18), dp(18), dp(20))
        setBackgroundColor(bg)
    }

    private fun scrollOf(col: LinearLayout): ScrollView =
        ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            setBackgroundColor(bg)
            addView(col)
        }

    private fun statusLabel() = label("", 13.5f, muted).apply {
        layoutParams = LinearLayout.LayoutParams(-1, -2)
            .apply { topMargin = dp(12) }
    }

    private fun connectedDesktops(): List<String> {
        val out = mutableListOf<String>()
        if (AppState.connected) out.add("mac")
        if (AppState.pcConnected) out.add("pc")
        return out
    }

    private fun notConnectedText(what: String): String =
        "No Mac or Windows PC is connected. Connect a " +
            "device first (Dashboard > Connect, then tap " +
            "Allow on that device), then come back for $what."

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppTheme.applyWindow(this)
        when (intent?.getStringExtra("mode")) {
            "camera" -> showCamera()
            "search" -> {
                showSearch()
                revealFromDesktopIfAsked()
            }
            "notes" -> showNotes()
            "screenshot" -> showScreenshot()
            "ocr" -> showOcr()
            "qr" -> showOcr() // QR Code tool delete (rn)
            else -> showPresentation()
        }
    }

    // ------------------------------------------------ presentation

    private var presDevice: String = ""
    private var presStatus: TextView? = null

    private fun showPresentation() {
        val col = column()
        col.addView(label("Presentation Remote", 26f, ink, true))
        col.addView(label(
            "Control the presentation on your connected " +
                "Mac/PC from this phone. Open the " +
                "presentation there first, then use " +
                "Next / Previous / Start / Stop here.",
            13f, muted).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(4) }
        })
        val devices = connectedDesktops()
        val status = statusLabel()
        presStatus = status
        if (devices.isEmpty()) {
            status.text = notConnectedText("the presentation remote")
            col.addView(status)
            setContentView(scrollOf(col))
            return
        }
        presDevice = devices.first()
        // Sirf connected device ke option.
        val deviceRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(14) }
        }
        val deviceButtons = mutableMapOf<String, Button>()
        fun paintDevices() {
            deviceButtons.forEach { (device, btn) ->
                val selected = device == presDevice
                btn.background = rounded(
                    if (selected) AppTheme.teal(this) else card2,
                    14, AppTheme.stroke(this))
                btn.setTextColor(
                    if (selected) AppTheme.onPrimary(this) else ink)
            }
        }
        devices.forEach { device ->
            val btn = plainButton(
                UniversalSearch.deviceLabel(device)) {
                presDevice = device
                paintDevices()
                status.text = "Controlling " +
                    UniversalSearch.deviceLabel(device)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    .apply {
                        if (deviceRow.childCount > 0)
                            leftMargin = dp(8)
                    }
            }
            deviceButtons[device] = btn
            deviceRow.addView(btn)
        }
        paintDevices()
        col.addView(deviceRow)
        status.text = "Controlling " +
            UniversalSearch.deviceLabel(presDevice)
        col.addView(bigButton("Next slide  ›") {
            sendPresentation("next", "Next slide")
        })
        col.addView(bigButton("‹  Previous slide") {
            sendPresentation("previous", "Previous slide")
        })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        row.addView(bigButton("Start") {
            sendPresentation("start", "Start presentation")
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                .apply { rightMargin = dp(8) }
        })
        row.addView(bigButton("Stop") {
            sendPresentation("stop", "Stop presentation")
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        })
        col.addView(row)
        col.addView(status)
        setContentView(scrollOf(col))
    }

    private fun sendPresentation(command: String, label: String) {
        val device = presDevice
        if (device.isBlank() ||
            !UniversalSearch.isConnected(device)
        ) {
            presStatus?.text = notConnectedText(
                "the presentation remote")
            return
        }
        presStatus?.text = "Sending $label to " +
            UniversalSearch.deviceLabel(device) + "…"
        thread(name = "mydesk-presentation") {
            val r = UniversalSearch.sendToDesktop(
                this, device, "presentation_$command",
                JSONObject()
                    .put("command", command)
                    .put("device", device))
            runOnUiThread {
                presStatus?.text = if (r is Hub.Result.Ok)
                    "$label sent to " +
                        UniversalSearch.deviceLabel(device) + " ✓"
                else "$label failed: " +
                    (r as Hub.Result.Err).message
            }
        }
    }

    // ------------------------------------------------ camera

    private var camStatus: TextView? = null
    private var camStartBtn: Button? = null
    private var camPreview: TextureView? = null
    private var camFront = false
    private var previewAttached = false

    private fun showCamera() {
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val col = column()
        col.addView(label("Phone Camera", 26f, ink, true))
        col.addView(label(
            "Use this phone's camera inside MyDesk Plus " +
                "on your connected Mac/PC. This does not " +
                "create a system virtual camera — Zoom, " +
                "Meet, OBS and other apps will not see " +
                "the phone as a camera. The stream only " +
                "shows inside the MyDesk app on the " +
                "Mac/PC, over your local Wi-Fi.",
            13f, muted).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(4) }
        })
        val preview = TextureView(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(300))
                .apply { topMargin = dp(14) }
            background = rounded(card, 16,
                AppTheme.stroke(this@RemoteToolsActivity))
            surfaceTextureListener =
                object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(
                        st: SurfaceTexture, w: Int, h: Int
                    ) {
                        if (CameraStream.isRunning &&
                            !previewAttached
                        ) {
                            // Stream chal raha hai, preview
                            // wapas jodo (wahi URL/token).
                            CameraStream.restart(
                                this@RemoteToolsActivity,
                                CameraStream.facingFront,
                                Surface(st)) { ok, msg ->
                                runOnUiThread {
                                    previewAttached = ok
                                    paintCamera(msg)
                                }
                            }
                        }
                    }

                    override fun onSurfaceTextureSizeChanged(
                        st: SurfaceTexture, w: Int, h: Int
                    ) {}

                    override fun onSurfaceTextureDestroyed(
                        st: SurfaceTexture
                    ): Boolean {
                        if (CameraStream.isRunning &&
                            previewAttached
                        ) {
                            previewAttached = false
                            CameraStream.restart(
                                this@RemoteToolsActivity,
                                CameraStream.facingFront,
                                null) { _, _ -> }
                        }
                        return true
                    }

                    override fun onSurfaceTextureUpdated(
                        st: SurfaceTexture
                    ) {}
                }
        }
        camPreview = preview
        col.addView(preview)
        val status = statusLabel()
        camStatus = status
        val startBtn = bigButton("Start camera") {
            toggleCamera()
        }
        camStartBtn = startBtn
        col.addView(startBtn)
        col.addView(plainButton("Switch front / back camera") {
            camFront = !camFront
            if (CameraStream.isRunning) {
                startCamera()
            } else {
                status.text = if (camFront)
                    "Front camera selected. Tap Start camera."
                else "Back camera selected. Tap Start camera."
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(10) }
        })
        col.addView(status)
        paintCamera(
            if (CameraStream.isRunning)
                "Phone camera is on."
            else if (connectedDesktops().isEmpty())
                notConnectedText("the phone camera") +
                    " You can still start the camera; " +
                    "connect a device to watch it there."
            else "Tap Start camera. Android will ask " +
                "for Camera permission if it is not " +
                "allowed yet.")
        setContentView(scrollOf(col))
    }

    private fun paintCamera(message: String) {
        val running = CameraStream.isRunning
        camStartBtn?.text = if (running)
            "Stop camera" else "Start camera"
        val url = CameraStream.streamUrl()
        camStatus?.text = buildString {
            append(message)
            if (running) {
                append("\nStreaming inside MyDesk on " +
                    "the connected Mac/PC")
                if (url.isNotBlank())
                    append("\n$url")
                append("\nViewers: " +
                    CameraStream.clientCount())
            }
        }
    }

    private fun toggleCamera() {
        if (CameraStream.isRunning) {
            CameraStream.stop()
            previewAttached = false
            notifyCameraState(this, false)
            try {
                startService(
                    Intent(this, SyncService::class.java)
                        .setAction("camera_stopped"))
            } catch (_: Exception) {}
            paintCamera("Phone camera is off.")
        } else {
            startCamera()
        }
    }

    private fun startCamera() {
        if (!CameraStream.hasPermission(this)) {
            camStatus?.text =
                "Camera permission is needed. Android " +
                    "will ask now — tap Allow."
            requestPermissions(
                arrayOf(Manifest.permission.CAMERA),
                REQ_CAMERA)
            return
        }
        val surface = camPreview?.let {
            if (it.isAvailable) Surface(it.surfaceTexture)
            else null
        }
        camStatus?.text = "Starting camera…"
        CameraStream.start(this, camFront, surface) { ok, msg ->
            runOnUiThread {
                previewAttached = ok && surface != null
                if (ok) {
                    notifyCameraState(this, true)
                    // Foreground notification + camera
                    // type, taaki app peeche jaye to
                    // bhi stream aur Stop option rahe.
                    try {
                        val intent = Intent(
                            this, SyncService::class.java)
                            .setAction("camera_started")
                        if (Build.VERSION.SDK_INT >=
                            Build.VERSION_CODES.O
                        ) startForegroundService(intent)
                        else startService(intent)
                    } catch (_: Exception) {}
                    paintCamera(
                        "Phone camera is on. Open Phone " +
                            "Camera in MyDesk on the Mac/PC " +
                            "to watch it there.")
                } else {
                    paintCamera(msg)
                }
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(
            requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA) {
            if (grantResults.firstOrNull() ==
                PackageManager.PERMISSION_GRANTED
            ) startCamera()
            else paintCamera(
                "Camera permission was not allowed, so " +
                    "the camera cannot start. Allow " +
                    "Camera for MyDesk Plus in Settings " +
                    "> Apps > MyDesk Plus > Permissions.")
        }
    }

    // ------------------------------------------------ search

    private var searchStatus: TextView? = null
    private var searchResultsCol: LinearLayout? = null
    private var settingsResultsCol: LinearLayout? = null
    private var copyStatusView: TextView? = null
    private var copyProgressBar: ProgressBar? = null
    private var searchListener: (() -> Unit)? = null
    // Live typing (rn v1.0.9): debounce + stale guard.
    private val searchHandler =
        android.os.Handler(android.os.Looper.getMainLooper())
    private var searchDebounce: Runnable? = null
    @Volatile private var searchSeq = 0

    private fun showSearch() {
        // Live search (rn): Dashboard ke
        // "Search file & settings" bar me type karte hi ye
        // screen khulti hai aur focus yahin ke box me
        // aa jaata hai, taaki typing jaari rahe aur
        // results bina Enter/button ke live badlein.
        // Scope: phone files + connected Mac/PC files
        // + phone app ki Settings options.
        val query = intent?.getStringExtra("query")
            ?.trim().orEmpty()
        val col = column()
        col.addView(label("Search file & settings", 26f, ink, true))
        col.addView(label(
            "Files on this phone and your connected " +
                "Mac/PC, plus this app's Settings. " +
                "Results update as you type. Every " +
                "file result shows which device and " +
                "folder it is in; tap Send File to " +
                "choose Send to Mac or Send to " +
                "Windows PC. Tap a Settings result " +
                "to open that option.",
            13f, muted).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(4) }
        })
        val searchBox = EditText(this).apply {
            hint = "Search file & settings"
            contentDescription = "Search file & settings"
            setText(query)
            setSelection(text.length)
            setTextColor(ink); setHintTextColor(muted)
            textSize = 16f; maxLines = 1
            background = rounded(card, 16,
                AppTheme.stroke(this@RemoteToolsActivity))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions =
                android.view.inputmethod.EditorInfo
                    .IME_ACTION_SEARCH
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(12) }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId ==
                        android.view.inputmethod.EditorInfo
                            .IME_ACTION_SEARCH) {
                    // Enter = turant search (debounce
                    // ka intezaar nahi), par required
                    // bilkul nahi hai.
                    searchDebounce?.let {
                        searchHandler.removeCallbacks(it) }
                    runSearch(text.toString())
                    true
                } else false
            }
            addTextChangedListener(
                object : android.text.TextWatcher {
                    override fun beforeTextChanged(
                        s: CharSequence?, a: Int,
                        b: Int, c: Int) {}
                    override fun onTextChanged(
                        s: CharSequence?, a: Int,
                        b: Int, c: Int) {}
                    override fun afterTextChanged(
                        s: android.text.Editable?) {
                        onSearchTextChanged(
                            s?.toString().orEmpty())
                    }
                })
        }
        col.addView(searchBox)
        val settingsCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        settingsResultsCol = settingsCol
        col.addView(settingsCol)
        val status = statusLabel()
        searchStatus = status
        col.addView(status)
        val copyStatus = statusLabel()
        copyStatusView = copyStatus
        col.addView(copyStatus)
        val progress = ProgressBar(
            this, null,
            android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(6) }
        }
        copyProgressBar = progress
        col.addView(progress)
        val results = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(10) }
        }
        searchResultsCol = results
        col.addView(results)
        val devices = connectedDesktops()
        status.text = if (devices.isEmpty())
            "Mac/PC is not connected — only this phone " +
                "will be searched. Connect a device to " +
                "search it too."
        else "Will search: Phone, " + devices.joinToString(
            ", ") { UniversalSearch.deviceLabel(it) }
        val listener = { runOnUiThread { paintSearch() } }
        searchListener = listener
        UniversalSearch.addListener(listener)
        setContentView(scrollOf(col))
        // Focus yahin: Dashboard se live type karke aaye
        // ho to typing bina ruke jaari rahe.
        searchBox.requestFocus()
        searchBox.post {
            try {
                (getSystemService(
                    android.content.Context
                        .INPUT_METHOD_SERVICE) as
                    android.view.inputmethod
                        .InputMethodManager)
                    .showSoftInput(searchBox,
                        android.view.inputmethod
                            .InputMethodManager
                            .SHOW_IMPLICIT)
            } catch (_: Exception) {}
        }
        paintSettingsResults(query)
        if (query.isNotBlank()) runSearch(query)
    }

    /**
     * Type karte hi live search (rn): Settings results
     * turant (local index), file search debounce ke
     * baad. Query chhoti/khaali ho jaye to purane
     * results saaf — stale result kabhi na dikhe.
     */
    private fun onSearchTextChanged(raw: String) {
        paintSettingsResults(raw)
        searchDebounce?.let {
            searchHandler.removeCallbacks(it) }
        if (!LiveSearch.shouldSearch(raw)) {
            searchSeq++
            UniversalSearch.begin(
                UniversalSearch.newId(), raw.trim())
            searchStatus?.text = if (raw.isBlank())
                "Type to search files on this phone " +
                    "and your connected Mac/PC, plus " +
                    "this app's Settings."
            else "Keep typing to search…"
            paintSearch()
            return
        }
        val runnable = Runnable { runSearch(raw) }
        searchDebounce = runnable
        searchHandler.postDelayed(
            runnable, LiveSearch.DEBOUNCE_MS)
    }

    /** Asal Settings options ke results; tap = Settings
     *  khulkar usi option tak scroll + highlight. */
    private fun paintSettingsResults(raw: String) {
        val col = settingsResultsCol ?: return
        col.removeAllViews()
        val entries = SettingsIndex.search(raw)
        if (entries.isEmpty()) return
        col.addView(label("Settings", 13f, muted, true)
            .apply {
                layoutParams =
                    LinearLayout.LayoutParams(-1, -2)
                        .apply { topMargin = dp(14) }
            })
        for (entry in entries) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(card, 14,
                    AppTheme.strokeSoft(
                        this@RemoteToolsActivity))
                setPadding(dp(14), dp(10), dp(14), dp(10))
                isClickable = true
                contentDescription =
                    "${entry.title} in Settings"
                layoutParams =
                    LinearLayout.LayoutParams(-1, -2)
                        .apply { topMargin = dp(8) }
                setOnClickListener {
                    openSetting(entry.title) }
            }
            row.addView(label("⚙️ " + entry.title,
                15f, ink, true))
            row.addView(label(
                entry.sub + "  ·  Settings",
                12.5f, muted))
            col.addView(row)
        }
    }

    private fun openSetting(title: String) {
        startActivity(Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra("open_settings", true)
            .putExtra("settings_highlight", title))
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private fun runSearch(raw: String) {
        val q = raw.trim()
        if (q.isBlank()) {
            searchStatus?.text = "Type a file name first."
            return
        }
        // Stale guard: har nayi query ka apna seq +
        // requestId; purani query ke phone/desktop
        // jawab naye results ko overwrite nahi karte.
        val seq = ++searchSeq
        val requestId = UniversalSearch.newId()
        UniversalSearch.begin(requestId, q)
        UniversalSearch.setStatus("phone", "Phone: searching…")
        val devices = connectedDesktops()
        listOf("mac", "pc").forEach { device ->
            if (device !in devices)
                UniversalSearch.setStatus(device,
                    "${UniversalSearch.deviceLabel(device)}: " +
                        "not connected — not searched")
            else UniversalSearch.setStatus(device,
                "${UniversalSearch.deviceLabel(device)}: " +
                    "searching…")
        }
        thread(name = "mydesk-search-phone") {
            val (list, note) = UniversalSearch.searchPhone(
                this, q, 100)
            if (seq != searchSeq ||
                LiveSearch.isStale(requestId,
                    UniversalSearch.requestId))
                return@thread
            UniversalSearch.addHits("phone", list)
            UniversalSearch.setStatus("phone",
                "Phone: " + (if (list.isEmpty())
                    "no matches"
                else "${list.size} " +
                    (if (list.size == 1) "result"
                    else "results")) +
                    (if (note != null) "\n$note" else ""))
        }
        devices.forEach { device ->
            thread(name = "mydesk-search-$device") {
                val r = UniversalSearch.sendToDesktop(
                    this, device, "file_search_request",
                    JSONObject()
                        .put("requestId", requestId)
                        .put("query", q)
                        .put("limit", 100))
                if (r is Hub.Result.Err) {
                    if (seq == searchSeq &&
                        !LiveSearch.isStale(requestId,
                            UniversalSearch.requestId))
                        UniversalSearch.setStatus(device,
                            "${UniversalSearch.deviceLabel(device)}: " +
                                "search could not start — " +
                                r.message)
                    return@thread
                }
                if (device == "pc") pollPcSearchReplies(requestId)
                // Jawab na aaye to saaf bolo, latka mat rakho.
                Thread.sleep(20_000L)
                if (UniversalSearch.requestId == requestId &&
                    UniversalSearch.status(device)
                        .contains("searching")
                ) {
                    UniversalSearch.setStatus(device,
                        "${UniversalSearch.deviceLabel(device)}: " +
                            "no reply. MyDesk Plus there may " +
                            "be an older version — update " +
                            "it and search again.")
                }
            }
        }
    }

    /** PC ke jawab yahin poll karo (Mac ke jawab
     *  SyncService ke command poll se aate hain). */
    private fun pollPcSearchReplies(requestId: String) {
        val deadline = System.currentTimeMillis() + 20_000L
        while (System.currentTimeMillis() < deadline &&
            UniversalSearch.requestId == requestId &&
            UniversalSearch.status("pc").contains("searching")
        ) {
            val commands = Hub.pollCommandsFrom(
                Hub.pcIp(this), Hub.pcPort(this),
                Hub.pcPin(this), waitMs = 4_000L)
            for (cmd in commands) {
                DesktopCommandDispatch.handle(
                    this, "pc", cmd.action, cmd.data)
            }
            if (commands.isEmpty()) Thread.sleep(300L)
        }
    }

    private fun paintSearch() {
        val statusText = listOf("phone", "mac", "pc")
            .map { UniversalSearch.status(it) }
            .filter { it.isNotBlank() }
            .joinToString("\n")
        if (statusText.isNotBlank())
            searchStatus?.text = statusText
        copyStatusView?.text = listOf(
            UniversalSearch.copyStatus,
            UniversalSearch.revealStatus)
            .filter { it.isNotBlank() }
            .joinToString("\n")
        val pct = UniversalSearch.copyProgress
        copyProgressBar?.visibility =
            if (UniversalSearch.copyBusy && pct in 0..100)
                View.VISIBLE else View.GONE
        copyProgressBar?.progress = pct.coerceIn(0, 100)
        val results = searchResultsCol ?: return
        results.removeAllViews()
        for (hit in UniversalSearch.allHits()) {
            // File row ke side me Send File option
            // (rn v1.0.9): ek tap par Send to Mac /
            // Send to Windows PC button — sirf
            // connected device ke, disconnected hide,
            // source duplicate nahi. Row tap bhi wahi.
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(card, 14,
                    AppTheme.strokeSoft(this@RemoteToolsActivity))
                setPadding(dp(14), dp(10), dp(10), dp(10))
                isClickable = true
                contentDescription =
                    "${hit.name} on ${hit.deviceName}"
                layoutParams = LinearLayout.LayoutParams(-1, -2)
                    .apply { topMargin = dp(8) }
                setOnClickListener { showHitActions(hit) }
            }
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams =
                    LinearLayout.LayoutParams(0, -2, 1f)
            }
            texts.addView(label(
                (if (hit.isDir) "📁 " else "📄 ") + hit.name,
                15f, ink, true).apply {
                maxLines = 2
                ellipsize =
                    android.text.TextUtils.TruncateAt.END
            })
            val where = buildString {
                append(hit.deviceName)
                append("  ·  ")
                append(
                    if (hit.folder.isBlank())
                        when (hit.device) {
                            "phone" -> "Phone storage"
                            else -> "Home"
                        }
                    else hit.folder)
                if (hit.size >= 0 && !hit.isDir)
                    append("  ·  " + formatSize(hit.size))
            }
            texts.addView(label(where, 12.5f, muted).apply {
                maxLines = 2
                ellipsize =
                    android.text.TextUtils.TruncateAt.END
            })
            row.addView(texts)
            // Find button Send ke bagal (rn v1.0.9):
            // file jis device par hai wahi uski asal
            // jagah/folder par le jaye. Settings result
            // par Find nahi hota (wo Settings kholta hai).
            row.addView(plainButton("Find") {
                findHit(hit)
            }.apply {
                contentDescription = "Find ${hit.name}"
                maxLines = 1
                layoutParams =
                    LinearLayout.LayoutParams(-2, -2)
                        .apply { leftMargin = dp(8) }
            })
            // Send File button tabhi, jab koi connected
            // destination ho (rn correction): koi
            // connected nahi to koi Send button nahi.
            val hasDestination =
                SendDestinations.forSource(
                    hit.device, AppState.connected,
                    AppState.pcConnected).isNotEmpty()
            if (hasDestination) row.addView(
                plainButton("Send File") {
                    showHitActions(hit)
                }.apply {
                    contentDescription =
                        "Send File ${hit.name}"
                    maxLines = 1
                    layoutParams =
                        LinearLayout.LayoutParams(-2, -2)
                            .apply { leftMargin = dp(8) }
                })
            results.addView(row)
        }
    }

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 ->
            String.format("%.1f KB", bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 ->
            String.format("%.1f MB", bytes / 1048576.0)
        else -> String.format("%.2f GB", bytes / 1073741824.0)
    }

    /**
     * Find (rn v1.0.9): file jis device par hai wahi
     * uski asal jagah/folder par le jaye.
     *  - Phone file: Files app me uska folder khule;
     *    na khule to app ke apne storage view me
     *    folder + file highlight.
     *  - Mac/Windows file: authenticated reveal
     *    command ("file_search_reveal") us computer
     *    ko; success sirf uske confirm
     *    ("file_search_reveal_result" ok:true) par.
     */
    private fun findHit(hit: UniversalSearch.Hit) {
        when (hit.device) {
            "phone" -> findOnPhone(hit)
            "mac", "pc" ->
                UniversalSearch.revealOnDesktop(this, hit)
            else -> UniversalSearch.setRevealStatus(
                "\"${hit.name}\" is on an unknown device.")
        }
        paintSearch()
    }

    /**
     * Desktop ne "file_reveal" bheja ho to wahi
     * existing Find local logic chalao, aur asal
     * result par desktop ko "file_reveal_result"
     * {id, ok, message} confirm bhejo.
     */
    private fun revealFromDesktopIfAsked() {
        val id = intent?.getStringExtra("revealId")
            ?: return
        val source = intent
            ?.getStringExtra("revealSource").orEmpty()
        val name = intent
            ?.getStringExtra("revealName").orEmpty()
        val path = intent
            ?.getStringExtra("revealPath").orEmpty()
        val isDir = intent
            ?.getBooleanExtra("revealDir", false)
            ?: false
        val folder = if (isDir) path
            else path.substringBeforeLast('/', "")
        val hit = UniversalSearch.Hit(
            "phone", "Phone", name, path, folder,
            isDir, -1L)
        val (ok, message) = findOnPhone(hit)
        paintSearch()
        UniversalSearch.sendFileRevealResult(
            this, source, id, ok, message)
    }

    /** Return: (asal khula?, desktop/status message). */
    private fun findOnPhone(
        hit: UniversalSearch.Hit
    ): Pair<Boolean, String> {
        val file = UniversalSearch.phoneFile(hit.path)
        if (file == null || !file.exists()) {
            val message = "\"${hit.name}\" was not " +
                "found on this phone any more. " +
                "Search again."
            UniversalSearch.setRevealStatus(message)
            return false to message
        }
        val folderRel = if (hit.isDir) hit.path
            else hit.folder
        // Pehle Files app: file ke folder par le jao.
        try {
            val docId = "primary:" + folderRel.trim('/')
            val uri = android.provider.DocumentsContract
                .buildDocumentUri(
                    "com.android.externalstorage.documents",
                    docId)
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri,
                    "vnd.android.document/directory")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
            val message = "Shown on phone ✓ — " +
                "opened the folder of \"${hit.name}\" " +
                "in Files: " +
                folderRel.ifBlank { "Phone storage" }
            UniversalSearch.setRevealStatus(message)
            return true to message
        } catch (_: Exception) {
            // Files app na khule to app ka storage view.
        }
        return showPhoneFolder(hit, file)
    }

    /** App ka storage view: asal folder ki list,
     *  dhoondhi gayi file highlight ke saath. */
    private fun showPhoneFolder(
        hit: UniversalSearch.Hit,
        file: java.io.File
    ): Pair<Boolean, String> {
        val folder = if (file.isDirectory) file
            else file.parentFile
        val folderRel = if (hit.isDir) hit.path
            else hit.folder
        val children = try {
            folder?.listFiles()?.toList().orEmpty()
        } catch (_: Exception) { emptyList() }
            .sortedWith(compareBy(
                { !it.isDirectory },
                { it.name.lowercase() }))
        val host = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        if (children.isEmpty()) {
            host.addView(label(
                "Folder could not be listed here.\n" +
                    "Location: " +
                    folderRel.ifBlank { "Phone storage" } +
                    "\nFile: ${hit.name}",
                13.5f, ink))
        } else {
            for (child in children) {
                val isHit = child.name == hit.name &&
                    !hit.isDir
                host.addView(label(
                    (if (child.isDirectory) "📁 "
                    else "📄 ") + child.name +
                        if (isHit) "  ← your file" else "",
                    14f, ink, isHit).apply {
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    if (isHit) background = rounded(
                        AppTheme.greenBg(
                            this@RemoteToolsActivity), 10,
                        AppTheme.green(
                            this@RemoteToolsActivity))
                    layoutParams =
                        LinearLayout.LayoutParams(-1, -2)
                            .apply { topMargin = dp(4) }
                })
            }
        }
        AlertDialog.Builder(this, AppTheme.dialogTheme(this))
            .setTitle(folderRel.ifBlank { "Phone storage" })
            .setView(ScrollView(this).apply {
                addView(host) })
            .setPositiveButton("OK", null)
            .show()
        val message = "Shown on phone ✓ — " +
            "showing \"${hit.name}\" in its folder: " +
            folderRel.ifBlank { "Phone storage" }
        UniversalSearch.setRevealStatus(message)
        return true to message
    }

    private fun showHitActions(hit: UniversalSearch.Hit) {
        // Send destinations (rn v1.0.9, sabse naya):
        // Send button tabhi dikhe jab wo device
        // connected ho; disconnected bilkul hide
        // (disabled bhi nahi). Phone ki file par dono
        // connected hon to do button ("Send to Mac" +
        // "Send to Windows PC"), ek to ek, koi nahi
        // to koi Send button nahi. Source ka button
        // kabhi nahi. Asal send
        // UniversalSearch.saveCopy karta hai — success
        // sirf asal upload/save/reply ke baad, warna
        // saaf failure (jhootha success kabhi nahi).
        val dests = SendDestinations.forSource(
            hit.device, AppState.connected,
            AppState.pcConnected)
        val where = "On ${hit.deviceName}" +
            if (hit.folder.isNotBlank())
                "\nFolder: ${hit.folder}" else ""
        lateinit var dialog: AlertDialog
        val host = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
            addView(label(where, 13f, muted))
            for (dest in dests) {
                addView(bigButton(
                    SendDestinations.label(dest)) {
                    dialog.dismiss()
                    UniversalSearch.saveCopy(
                        this@RemoteToolsActivity,
                        hit, dest.device)
                }.apply {
                    contentDescription =
                        SendDestinations.label(dest)
                })
            }
            if (dests.isEmpty()) addView(label(
                "No device is connected right now. " +
                    "Connect your Mac or Windows PC " +
                    "first, then search again.",
                12.5f, muted).apply {
                layoutParams =
                    LinearLayout.LayoutParams(-1, -2)
                        .apply { topMargin = dp(10) }
            })
        }
        dialog = AlertDialog.Builder(
            this, AppTheme.dialogTheme(this))
            .setTitle(hit.name)
            .setView(host)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.show()
    }

    // ------------------------------------------------ notes
    // rn approved design (28 Dec 2026): two-column note
    // cards with coloured dot, sync logo top-right,
    // round teal + bottom-right; editor with back /
    // sync / save tick, Note title bar, tall body box,
    // Delete / Share / Send at the bottom. Background
    // colour covers the full screen in both, light and
    // dark (rn condition). No explanatory paragraph.

    private var notesStatus: TextView? = null
    private var notesCol: LinearLayout? = null
    private var notesListener: (() -> Unit)? = null
    private var notesEditorOpen = false

    private fun syncIconButton(click: () -> Unit) =
        android.widget.ImageButton(this).apply {
            setImageResource(R.drawable.ic_sync)
            setColorFilter(muted)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = rounded(card2, 22,
                AppTheme.strokeSoft(this@RemoteToolsActivity))
            contentDescription = "Sync notes now"
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            setOnClickListener { click() }
        }

    private fun showNotes() {
        notesEditorOpen = false
        AppTheme.applyWindow(this)
        val col = column()
        col.setPadding(dp(18), dp(18), dp(18), dp(96))
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        header.addView(label("Notes", 26f, ink, true).apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        })
        header.addView(syncIconButton {
            NotesSync.syncNow(this)
        })
        col.addView(header)
        val status = statusLabel()
        notesStatus = status
        col.addView(status)
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(10) }
        }
        notesCol = list
        col.addView(list)
        if (notesListener == null) {
            val listener = { runOnUiThread {
                if (!notesEditorOpen) paintNotes()
            } }
            notesListener = listener
            NotesSync.addListener(listener)
        }
        paintNotes()
        if (connectedDesktops().isEmpty()) {
            if (NotesSync.syncStatus.isBlank())
                status.text = "Mac/PC is not connected — " +
                    "notes are saved on this phone."
        } else {
            NotesSync.syncNow(this)
        }
        // Full-screen background (rn): root fills the
        // whole screen with the theme colour, scroll
        // area and + button sit on top of it.
        val root = android.widget.FrameLayout(this).apply {
            setBackgroundColor(bg)
            layoutParams = android.widget.FrameLayout
                .LayoutParams(-1, -1)
        }
        root.addView(scrollOf(col).apply {
            isFillViewport = true
            layoutParams = android.widget.FrameLayout
                .LayoutParams(-1, -1)
        })
        val fab = Button(this).apply {
            text = "+"; isAllCaps = false; textSize = 30f
            setTextColor(AppTheme.onPrimary(
                this@RemoteToolsActivity))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(AppTheme.teal(
                    this@RemoteToolsActivity))
            }
            contentDescription = "New note"
            layoutParams = android.widget.FrameLayout
                .LayoutParams(dp(60), dp(60)).apply {
                    gravity = Gravity.BOTTOM or Gravity.END
                    rightMargin = dp(20)
                    bottomMargin = dp(24)
                }
            setOnClickListener { editNote(null) }
        }
        root.addView(fab)
        setContentView(root)
    }

    private fun noteDateLabel(updatedAt: Long): String {
        if (updatedAt <= 0L) return ""
        val cal = java.util.Calendar.getInstance()
        val today = cal.get(java.util.Calendar.DAY_OF_YEAR) to
            cal.get(java.util.Calendar.YEAR)
        cal.timeInMillis = updatedAt
        val that = cal.get(java.util.Calendar.DAY_OF_YEAR) to
            cal.get(java.util.Calendar.YEAR)
        val yesterday = java.util.Calendar.getInstance()
            .apply { add(java.util.Calendar.DAY_OF_YEAR, -1) }
        val y = yesterday.get(java.util.Calendar.DAY_OF_YEAR) to
            yesterday.get(java.util.Calendar.YEAR)
        return when (that) {
            today -> "Today"
            y -> "Yesterday"
            else -> java.text.SimpleDateFormat(
                "d MMM", java.util.Locale.ENGLISH)
                .format(java.util.Date(updatedAt))
        }
    }

    private fun paintNotes() {
        if (NotesSync.syncStatus.isNotBlank())
            notesStatus?.text = NotesSync.syncStatus
        val list = notesCol ?: return
        list.removeAllViews()
        val notes = NotesSync.notes(this)
        if (notes.isEmpty()) {
            list.addView(label(
                "No notes yet. Tap + to write one.",
                13.5f, muted))
            return
        }
        val dotColors = intArrayOf(
            Color.parseColor("#2DD4BF"),
            Color.parseColor("#818CF8"),
            Color.parseColor("#FBBF24"),
            Color.parseColor("#F472B6"),
            Color.parseColor("#34D399"),
            Color.parseColor("#38BDF8"))
        var i = 0
        while (i < notes.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
                layoutParams = LinearLayout.LayoutParams(-1, -2)
                    .apply { if (i > 0) topMargin = dp(12) }
            }
            for (j in 0..1) {
                val idx = i + j
                if (idx >= notes.size) {
                    row.addView(View(this).apply {
                        layoutParams = LinearLayout
                            .LayoutParams(0, 1, 1f)
                            .apply { leftMargin = dp(12) }
                    })
                    continue
                }
                val note = notes[idx]
                val cardView = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = rounded(card, 20,
                        AppTheme.strokeSoft(
                            this@RemoteToolsActivity))
                    setPadding(dp(14), dp(14), dp(14), dp(12))
                    isClickable = true
                    layoutParams = LinearLayout
                        .LayoutParams(0, -2, 1f).apply {
                            gravity = Gravity.TOP
                            if (j == 1) leftMargin = dp(12)
                        }
                    setOnClickListener { editNote(note) }
                }
                cardView.addView(View(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(dotColors[
                            Math.floorMod(
                                note.id.hashCode(),
                                dotColors.size)])
                    }
                    layoutParams = LinearLayout
                        .LayoutParams(dp(12), dp(12))
                })
                cardView.addView(label(
                    note.title.ifBlank { "Untitled note" },
                    16f, ink, true).apply {
                    maxLines = 2
                    ellipsize = android.text.TextUtils
                        .TruncateAt.END
                    layoutParams = LinearLayout
                        .LayoutParams(-1, -2)
                        .apply { topMargin = dp(10) }
                })
                if (note.body.isNotBlank())
                    cardView.addView(label(
                        note.body.trim().take(120),
                        12.5f, muted).apply {
                        maxLines = 3
                        ellipsize = android.text.TextUtils
                            .TruncateAt.END
                        layoutParams = LinearLayout
                            .LayoutParams(-1, -2)
                            .apply { topMargin = dp(4) }
                    })
                cardView.addView(label(
                    noteDateLabel(note.updatedAt),
                    11.5f, muted).apply {
                    layoutParams = LinearLayout
                        .LayoutParams(-1, -2)
                        .apply { topMargin = dp(8) }
                })
                row.addView(cardView)
            }
            list.addView(row)
            i += 2
        }
    }

    private fun editNote(existing: NotesSync.Note?) {
        notesEditorOpen = true
        AppTheme.applyWindow(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(18), dp(14), dp(18), dp(18))
            layoutParams = LinearLayout.LayoutParams(-1, -1)
        }
        val titleBox = EditText(this).apply {
            hint = "Note title"
            setText(existing?.title ?: "")
            setTextColor(ink); setHintTextColor(muted)
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            background = rounded(card, 18,
                AppTheme.strokeSoft(this@RemoteToolsActivity))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(16) }
        }
        val bodyBox = EditText(this).apply {
            hint = "Write your note…"
            setText(existing?.body ?: "")
            setTextColor(ink); setHintTextColor(muted)
            textSize = 15.5f
            gravity = Gravity.TOP
            background = rounded(card, 18,
                AppTheme.strokeSoft(this@RemoteToolsActivity))
            setPadding(dp(16), dp(16), dp(16), dp(16))
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
                .apply { topMargin = dp(12) }
        }
        fun saveNote(send: Boolean): Boolean {
            val title = titleBox.text.toString()
            val body = bodyBox.text.toString()
            if (title.isBlank() && body.isBlank()) {
                Toast.makeText(this,
                    "Note is empty — nothing saved",
                    Toast.LENGTH_SHORT).show()
                return false
            }
            NotesSync.upsert(this, existing?.id, title, body)
            if (send) NotesSync.syncNow(this)
            return true
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        header.addView(label("‹", 34f, ink, true).apply {
            contentDescription = "Back"
            setPadding(dp(4), 0, dp(12), 0)
            isClickable = true
            setOnClickListener { showNotes() }
        })
        header.addView(label(
            if (existing == null) "New note" else "Edit note",
            22f, ink, true).apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        })
        header.addView(syncIconButton {
            if (saveNote(send = false) ||
                (titleBox.text.isBlank() &&
                    bodyBox.text.isBlank()))
                NotesSync.syncNow(this)
        }.apply {
            (layoutParams as LinearLayout.LayoutParams)
                .rightMargin = dp(10)
        })
        header.addView(Button(this).apply {
            text = "✓"; isAllCaps = false; textSize = 20f
            setTextColor(AppTheme.onPrimary(
                this@RemoteToolsActivity))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(AppTheme.teal(
                    this@RemoteToolsActivity))
            }
            contentDescription = "Save note"
            layoutParams = LinearLayout
                .LayoutParams(dp(44), dp(44))
            setOnClickListener {
                if (saveNote(send = false)) showNotes()
            }
        })
        root.addView(header)
        root.addView(titleBox)
        root.addView(bodyBox)
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(14) }
        }
        fun bottomBtn(
            text: String, fill: Int, textColor: Int,
            stroke: Int = 0, click: () -> Unit
        ) = Button(this).apply {
            this.text = text; isAllCaps = false
            textSize = 15f; setTextColor(textColor)
            background = rounded(fill, 26, stroke)
            setPadding(dp(10), dp(12), dp(10), dp(12))
            setOnClickListener { click() }
        }
        bottom.addView(bottomBtn(
            "Delete", bg, AppTheme.red(this),
            AppTheme.dangerStroke(this)) {
            if (existing == null) {
                showNotes()
            } else {
                AlertDialog.Builder(
                    this, AppTheme.dialogTheme(this))
                    .setTitle("Delete this note?")
                    .setMessage("It will be deleted on " +
                        "this phone and on your connected " +
                        "Mac/PC.")
                    .setPositiveButton("Delete") { _, _ ->
                        NotesSync.delete(this, existing.id)
                        showNotes()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                .apply { rightMargin = dp(10) }
        })
        bottom.addView(bottomBtn(
            "Share", card2, ink,
            AppTheme.strokeSoft(this)) {
            val title = titleBox.text.toString().trim()
            val body = bodyBox.text.toString().trim()
            val text = listOf(title, body)
                .filter { it.isNotBlank() }
                .joinToString("\n\n")
            if (text.isBlank()) {
                Toast.makeText(this,
                    "Note is empty — nothing to share",
                    Toast.LENGTH_SHORT).show()
            } else {
                startActivity(Intent.createChooser(
                    Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, title)
                        putExtra(Intent.EXTRA_TEXT, text)
                    }, "Share note"))
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                .apply { rightMargin = dp(10) }
        })
        bottom.addView(bottomBtn(
            "Send", Color.parseColor(
                if (AppTheme.isDark(this)) "#4B5CF0"
                else "#4338CA"),
            Color.WHITE) {
            if (saveNote(send = true)) {
                if (connectedDesktops().isEmpty())
                    Toast.makeText(this,
                        "Saved on this phone. Mac/PC is " +
                            "not connected — it will sync " +
                            "when you connect.",
                        Toast.LENGTH_LONG).show()
                showNotes()
            }
        }.apply {
            layoutParams = LinearLayout
                .LayoutParams(0, -2, 1.2f)
        })
        root.addView(bottom)
        setContentView(root)
    }

    // ------------------------------------------------ screenshot

    private var shotStatus: TextView? = null
    private var shotProgress: ProgressBar? = null
    private var shotDest: String = ""
    private var shotListener: (() -> Unit)? = null

    private fun showScreenshot() {
        val col = column()
        col.addView(label("Screenshot", 26f, ink, true))
        col.addView(label(
            "Take a screenshot on this phone and send " +
                "it to your connected Mac/PC. Android " +
                "will ask for screen-capture " +
                "(MediaProjection) permission every " +
                "time — tap Allow / Start now. You then " +
                "get 3 seconds to open the screen you " +
                "want to capture. Some apps (banking, " +
                "DRM video) may appear black.",
            13f, muted).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(4) }
        })
        val status = statusLabel()
        shotStatus = status
        val devices = connectedDesktops()
        if (devices.isEmpty()) {
            status.text = notConnectedText("the screenshot")
            col.addView(status)
            setContentView(scrollOf(col))
            return
        }
        // Sirf connected device ke button.
        devices.forEach { device ->
            col.addView(bigButton(
                "Screenshot to " +
                    UniversalSearch.deviceLabel(device)) {
                startScreenshot(device)
            })
        }
        col.addView(status)
        val progress = ProgressBar(
            this, null,
            android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(6) }
        }
        shotProgress = progress
        col.addView(progress)
        val listener = {
            runOnUiThread {
                shotStatus?.text = ScreenshotSend.status
                val pct = ScreenshotSend.progress
                shotProgress?.visibility =
                    if (ScreenshotSend.busy && pct in 0..100)
                        View.VISIBLE else View.GONE
                shotProgress?.progress = pct.coerceIn(0, 100)
            }
        }
        shotListener = listener
        ScreenshotSend.addListener(listener)
        setContentView(scrollOf(col))
    }

    private fun startScreenshot(device: String) {
        if (!UniversalSearch.isConnected(device)) {
            shotStatus?.text = notConnectedText("the screenshot")
            return
        }
        if (ScreenshotSend.busy) {
            shotStatus?.text =
                "A screenshot is already being sent. " +
                    "Wait for it to finish."
            return
        }
        shotDest = device
        shotStatus?.text =
            "Android will ask for screen-capture " +
                "permission — tap Allow / Start now."
        try {
            val manager = getSystemService(
                MEDIA_PROJECTION_SERVICE)
                as MediaProjectionManager
            startActivityForResult(
                manager.createScreenCaptureIntent(),
                REQ_SCREENSHOT)
        } catch (e: Exception) {
            shotStatus?.text =
                "Screen capture could not start: " +
                    (e.message ?: "unknown error")
        }
    }

    override fun onActivityResult(
        requestCode: Int, resultCode: Int, data: Intent?
    ) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_OCR_PICK) {
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null)
                runOcr(uri)
            else ocrStatus?.text = "No photo was picked."
            return
        }
        if (requestCode != REQ_SCREENSHOT) return
        if (resultCode != RESULT_OK || data == null) {
            ScreenshotSend.failed(
                "Screen capture permission was not " +
                    "allowed, so no screenshot was taken.")
            shotStatus?.text = ScreenshotSend.status
            return
        }
        val intent = Intent(this, ScreenshotService::class.java)
            .putExtra("dest", shotDest)
            .putExtra("resultCode", resultCode)
            .putExtra("data", data)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                startForegroundService(intent)
            else startService(intent)
        } catch (e: Exception) {
            ScreenshotSend.failed(
                "Screenshot could not start: " +
                    (e.message ?: "unknown error"))
            shotStatus?.text = ScreenshotSend.status
        }
    }

    // ------------------------------------------------ OCR

    private var ocrStatus: TextView? = null
    private var ocrTextBox: EditText? = null
    private var ocrLastNoteId: String? = null
    private var ocrLastSavedText: String = ""

    private fun showOcr() {
        val col = column()
        col.addView(label("OCR — Photo & PDF to Text", 26f, ink, true))
        col.addView(label(
            "Pick a photo or PDF and MyDesk reads " +
                "the text in it on this phone itself " +
                "(ML Kit on-device — the file is not " +
                "sent to " +
                "any cloud). Tap Copy and the text is " +
                "copied and automatically saved as a " +
                "note, which syncs to your connected " +
                "Mac/PC with Notes.",
            13f, muted).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(4) }
        })
        col.addView(bigButton("Pick a photo or PDF") {
            try {
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .apply {
                            addCategory(
                                Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                            putExtra(Intent.EXTRA_MIME_TYPES,
                                arrayOf("image/*",
                                    "application/pdf"))
                            addFlags(
                                Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }, REQ_OCR_PICK)
            } catch (e: Exception) {
                ocrStatus?.text =
                    "Photo picker could not open: " +
                        (e.message ?: "unknown error")
            }
        })
        val textBox = EditText(this).apply {
            hint = "Text from the photo or PDF will appear here"
            setTextColor(ink); setHintTextColor(muted)
            textSize = 15f
            minLines = 8
            gravity = Gravity.TOP
            background = rounded(card, 14,
                AppTheme.stroke(this@RemoteToolsActivity))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(14) }
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        ocrTextBox = textBox
        col.addView(textBox)
        col.addView(bigButton("Copy text + save as note") {
            copyOcrText()
        })
        val status = statusLabel()
        ocrStatus = status
        col.addView(status)
        setContentView(scrollOf(col))
    }

    /**
     * OCR (v1.0.10 fix, rn: phone par OCR kaam nahi
     * karta tha). Jad teen thi:
     * 1) Sirf Latin recognizer tha — Hindi/Devanagari
     *    photo par hamesha khaali result. Ab Latin +
     *    Devanagari dono chalte hain, zyada akshar
     *    wala result jeet-ta hai; ek fail ho to
     *    dusra phir bhi jawab deta hai.
     * 2) InputImage.fromFilePath poori badi photo
     *    (50MP) main thread par RAM mein kholta tha
     *    — OOM/fail. Ab sampled decode (max ~2400px)
     *    background thread par, EXIF rotation ke
     *    saath (ulti photo ka text bhi padhe).
     * 3) Picker ke dauraan activity recreate ho jaye
     *    to ocrStatus/ocrTextBox null hote the aur
     *    result chup-chaap gayab. Ab screen dobara
     *    bankar result wahi dikhta hai.
     */
    private fun ocrBitmap(bitmap: Bitmap): String {
        val image = InputImage.fromBitmap(bitmap, 0)
        val latin = TextRecognition.getClient(
            TextRecognizerOptions.DEFAULT_OPTIONS)
        val devanagari = TextRecognition.getClient(
            DevanagariTextRecognizerOptions.Builder()
                .build())
        fun score(t: String?) =
            t?.count { it.isLetterOrDigit() } ?: -1
        var best = ""
        var lastError: String? = null
        for (client in listOf(latin, devanagari)) {
            try {
                val result = com.google.android.gms
                    .tasks.Tasks.await(
                        client.process(image), 30,
                        java.util.concurrent.TimeUnit.SECONDS)
                if (score(result.text) > score(best))
                    best = result.text
            } catch (e: Exception) {
                lastError = e.message
            }
        }
        try { latin.close() } catch (_: Exception) {}
        try { devanagari.close() } catch (_: Exception) {}
        if (best.isBlank() && lastError != null)
            throw Exception(lastError)
        return best.trim()
    }

    private fun runOcr(uri: Uri) {
        if (ocrTextBox == null || ocrStatus == null)
            showOcr()
        val mime = try {
            contentResolver.getType(uri) } catch (_: Exception) { null }
        val isPdf = mime == "application/pdf" ||
            uri.toString().lowercase().endsWith(".pdf")
        ocrStatus?.text = if (isPdf)
            "Reading text from the PDF…"
        else "Reading text from the photo…"
        thread(name = "mydesk-ocr") {
            try {
                val text = if (isPdf) ocrPdf(uri) else {
                    val bitmap = decodeOcrBitmap(uri)
                        ?: throw Exception(
                            "That photo could not be opened. Pick a JPG/PNG photo and try again.")
                    ocrBitmap(bitmap)
                }
                runOnUiThread {
                    if (text.isNotBlank()) {
                        ocrTextBox?.setText(text)
                        ocrLastNoteId = null
                        ocrLastSavedText = ""
                        ocrStatus?.text =
                            "Text found. Check it, then tap Copy text + save as note."
                    } else {
                        ocrTextBox?.setText("")
                        ocrStatus?.text =
                            "No text was found. Try a clearer, straight photo/PDF of printed text."
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    ocrStatus?.text =
                        "Text could not be read: " +
                            (e.message ?: "unknown error")
                }
            }
        }
    }

    private fun ocrPdf(uri: Uri): String {
        val pfd = contentResolver
            .openFileDescriptor(uri, "r")
            ?: throw Exception("That PDF could not be opened.")
        pfd.use {
            val renderer = try {
                android.graphics.pdf.PdfRenderer(it)
            } catch (e: Exception) {
                throw Exception(
                    "That PDF could not be opened — it may be password-protected or damaged.")
            }
            renderer.use { r ->
                val pages = minOf(r.pageCount, 10)
                val out = StringBuilder()
                for (i in 0 until pages) {
                    r.openPage(i).use { page ->
                        val scale = 2000f /
                            maxOf(page.width, 1)
                        val w = (page.width * scale)
                            .toInt().coerceIn(1, 2400)
                        val h = (page.height * scale)
                            .toInt().coerceIn(1, 3400)
                        val bmp = Bitmap.createBitmap(
                            w, h, Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(Color.WHITE)
                        page.render(bmp, null, null,
                            android.graphics.pdf
                                .PdfRenderer.Page
                                .RENDER_MODE_FOR_DISPLAY)
                        val t = ocrBitmap(bmp)
                        bmp.recycle()
                        if (t.isNotBlank()) {
                            if (r.pageCount > 1)
                                out.append("— Page ")
                                    .append(i + 1)
                                    .append(" —\n")
                            out.append(t).append("\n\n")
                        }
                    }
                }
                if (r.pageCount > 10)
                    out.append("(First 10 pages read; PDF has ")
                        .append(r.pageCount)
                        .append(" pages.)")
                return out.toString().trim()
            }
        }
    }

    /** Photo ko OCR ke liye chhota karke seedha karo. */
    private fun decodeOcrBitmap(uri: Uri): Bitmap? {
        val bounds = android.graphics.BitmapFactory
            .Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use {
            android.graphics.BitmapFactory
                .decodeStream(it, null, bounds)
        } ?: return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) /
                (sample * 2) >= 1600) sample *= 2
        val opts = android.graphics.BitmapFactory
            .Options().apply { inSampleSize = sample }
        var bitmap = contentResolver.openInputStream(uri)
            ?.use {
                android.graphics.BitmapFactory
                    .decodeStream(it, null, opts)
            } ?: return null
        // EXIF rotation: camera photo aksar side par
        // save hoti hai; bina ghumaye OCR khaali deta.
        try {
            val orientation = contentResolver
                .openInputStream(uri)?.use {
                    android.media.ExifInterface(it)
                        .getAttributeInt(
                            android.media.ExifInterface
                                .TAG_ORIENTATION,
                            android.media.ExifInterface
                                .ORIENTATION_NORMAL)
                } ?: android.media.ExifInterface
                    .ORIENTATION_NORMAL
            val degrees = when (orientation) {
                android.media.ExifInterface
                    .ORIENTATION_ROTATE_90 -> 90f
                android.media.ExifInterface
                    .ORIENTATION_ROTATE_180 -> 180f
                android.media.ExifInterface
                    .ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
            if (degrees != 0f) {
                val matrix = android.graphics.Matrix()
                    .apply { postRotate(degrees) }
                val rotated = Bitmap.createBitmap(
                    bitmap, 0, 0, bitmap.width,
                    bitmap.height, matrix, true)
                if (rotated !== bitmap) bitmap.recycle()
                bitmap = rotated
            }
        } catch (_: Exception) {}
        return bitmap
    }

    private fun copyOcrText() {
        val text = ocrTextBox?.text?.toString()?.trim().orEmpty()
        if (text.isBlank()) {
            ocrStatus?.text =
                "There is no text to copy yet. Pick a " +
                    "photo first."
            return
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE)
            as ClipboardManager
        clipboard.setPrimaryClip(
            ClipData.newPlainText("MyDesk OCR", text))
        // Copy par automatic note + Notes sync. Wahi
        // text dobara copy ho to naya note nahi, wahi
        // note update hota hai.
        val title = "OCR — " + text.lineSequence()
            .firstOrNull().orEmpty().take(48)
        val note = NotesSync.upsert(
            this,
            if (text == ocrLastSavedText) ocrLastNoteId
            else null,
            title, text)
        ocrLastNoteId = note.id
        ocrLastSavedText = text
        ocrStatus?.text =
            "Copied ✓ Saved as a note automatically. " +
                if (connectedDesktops().isEmpty())
                    "Mac/PC is not connected — the note " +
                        "will sync when you connect."
                else "The note is syncing to your " +
                    "connected Mac/PC."
    }

    // ------------------------------------------------ QR

    private var qrStatus: TextView? = null
    private var qrImage: ImageView? = null
    private var qrBitmap: Bitmap? = null
    private var qrScannedText: String = ""
    private var qrOpenBtn: Button? = null
    private var qrResultBox: TextView? = null

    private fun showQr() {
        val col = column()
        col.addView(label("QR Code", 26f, ink, true))
        col.addView(label(
            "Make a QR code from any link or text, " +
                "or scan a QR code with the camera. " +
                "A scanned link opens inside the " +
                "MyDesk Browser with one tap — not in " +
                "an outside browser app.",
            13f, muted).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(4) }
        })
        val input = EditText(this).apply {
            hint = "Link or text for the QR code"
            setTextColor(ink); setHintTextColor(muted)
            textSize = 15f
            background = rounded(card, 14,
                AppTheme.stroke(this@RemoteToolsActivity))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(14) }
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        col.addView(input)
        col.addView(bigButton("Make QR code") {
            makeQr(input.text.toString())
        })
        val image = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                dp(260), dp(260)).apply {
                topMargin = dp(14)
                gravity = Gravity.CENTER_HORIZONTAL
            }
            setBackgroundColor(Color.WHITE)
            visibility = View.GONE
            contentDescription = "Generated QR code"
        }
        qrImage = image
        col.addView(image)
        col.addView(plainButton("Save QR image") {
            saveQrImage()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(10) }
        })
        col.addView(bigButton("Scan QR code with camera") {
            scanQr()
        })
        val result = label("", 14f, ink).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(12) }
            setTextIsSelectable(true)
        }
        qrResultBox = result
        col.addView(result)
        val openBtn = bigButton(
            "Open link in MyDesk Browser") {
            openScannedLink()
        }.apply { visibility = View.GONE }
        qrOpenBtn = openBtn
        col.addView(openBtn)
        col.addView(plainButton("Copy scanned text") {
            if (qrScannedText.isBlank()) {
                qrStatus?.text =
                    "Nothing scanned yet. Tap Scan first."
            } else {
                val clipboard = getSystemService(
                    Context.CLIPBOARD_SERVICE)
                    as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText(
                    "MyDesk QR", qrScannedText))
                qrStatus?.text = "Copied ✓"
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(10) }
        })
        val status = statusLabel()
        qrStatus = status
        col.addView(status)
        setContentView(scrollOf(col))
    }

    private fun makeQr(raw: String) {
        val text = raw.trim()
        if (text.isBlank()) {
            qrStatus?.text =
                "Type a link or text first, then tap " +
                    "Make QR code."
            return
        }
        try {
            val hints = mapOf(
                EncodeHintType.ERROR_CORRECTION to
                    ErrorCorrectionLevel.M,
                EncodeHintType.MARGIN to 2,
                EncodeHintType.CHARACTER_SET to "UTF-8")
            val matrix = QRCodeWriter().encode(
                text, BarcodeFormat.QR_CODE, 720, 720, hints)
            val bmp = Bitmap.createBitmap(
                matrix.width, matrix.height,
                Bitmap.Config.ARGB_8888)
            for (y in 0 until matrix.height) {
                for (x in 0 until matrix.width) {
                    bmp.setPixel(x, y,
                        if (matrix.get(x, y)) Color.BLACK
                        else Color.WHITE)
                }
            }
            qrBitmap = bmp
            qrImage?.setImageBitmap(bmp)
            qrImage?.visibility = View.VISIBLE
            qrStatus?.text =
                "QR code is ready. Show it to another " +
                    "phone's camera, or save the image."
        } catch (e: Exception) {
            qrStatus?.text =
                "QR code could not be made: " +
                    (e.message ?: "text may be too long")
        }
    }

    private fun saveQrImage() {
        val bmp = qrBitmap
        if (bmp == null) {
            qrStatus?.text =
                "Make a QR code first, then save it."
            return
        }
        thread(name = "mydesk-qr-save") {
            val name = "MyDesk-QR-" +
                System.currentTimeMillis() + ".png"
            var saved = false
            try {
                if (Build.VERSION.SDK_INT >=
                    Build.VERSION_CODES.Q
                ) {
                    val values = android.content
                        .ContentValues().apply {
                        put(android.provider.MediaStore
                            .Images.Media.DISPLAY_NAME, name)
                        put(android.provider.MediaStore
                            .Images.Media.MIME_TYPE,
                            "image/png")
                        put(android.provider.MediaStore
                            .Images.Media.RELATIVE_PATH,
                            android.os.Environment
                                .DIRECTORY_PICTURES +
                                "/MyDesk")
                        put(android.provider.MediaStore
                            .Images.Media.IS_PENDING, 1)
                    }
                    val uri = contentResolver.insert(
                        android.provider.MediaStore.Images
                            .Media.EXTERNAL_CONTENT_URI,
                        values)
                    if (uri != null) {
                        contentResolver
                            .openOutputStream(uri)?.use { out ->
                                bmp.compress(
                                    Bitmap.CompressFormat.PNG,
                                    100, out)
                            }
                        values.clear()
                        values.put(android.provider.MediaStore
                            .Images.Media.IS_PENDING, 0)
                        contentResolver.update(
                            uri, values, null, null)
                        saved = true
                    }
                } else {
                    @Suppress("DEPRECATION")
                    val dir = java.io.File(
                        android.os.Environment
                            .getExternalStoragePublicDirectory(
                                android.os.Environment
                                    .DIRECTORY_PICTURES),
                        "MyDesk").apply { mkdirs() }
                    java.io.FileOutputStream(
                        java.io.File(dir, name)).use { out ->
                        bmp.compress(
                            Bitmap.CompressFormat.PNG,
                            100, out)
                    }
                    saved = true
                }
            } catch (e: Exception) {
                saved = false
            }
            runOnUiThread {
                qrStatus?.text = if (saved)
                    "QR image saved to Pictures/MyDesk: $name ✓"
                else "QR image could not be saved."
            }
        }
    }

    private fun scanQr() {
        qrStatus?.text = "Opening camera scanner…"
        try {
            val options = GmsBarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                .enableAutoZoom()
                .build()
            GmsBarcodeScanning.getClient(this, options)
                .startScan()
                .addOnSuccessListener { barcode ->
                    val raw = barcode.rawValue.orEmpty()
                    if (raw.isBlank()) {
                        qrStatus?.text =
                            "That QR code was empty."
                    } else {
                        qrScannedText = raw
                        qrResultBox?.text = raw
                        val link = scannedLink(raw)
                        qrOpenBtn?.visibility =
                            if (link != null) View.VISIBLE
                            else View.GONE
                        qrStatus?.text = if (link != null)
                            "Link found. Tap Open link " +
                                "in MyDesk Browser."
                        else "QR text scanned. It is " +
                            "not a web link, so there " +
                            "is nothing to open."
                    }
                }
                .addOnCanceledListener {
                    qrStatus?.text = "QR scan cancelled."
                }
                .addOnFailureListener { e ->
                    qrStatus?.text =
                        "QR scan failed: " +
                            (e.message ?: "unknown error") +
                            ". Check the camera and " +
                            "try again."
                }
        } catch (e: Exception) {
            qrStatus?.text =
                "QR scanner is not available on this " +
                    "phone: " +
                    (e.message ?: "unknown error")
        }
    }

    /** Scanned text web link hai to poora URL. */
    private fun scannedLink(raw: String): String? {
        val text = raw.trim()
        return when {
            text.startsWith("http://", true) ||
                text.startsWith("https://", true) -> text
            text.startsWith("www.", true) &&
                !text.contains(' ') -> "https://$text"
            else -> null
        }
    }

    private fun openScannedLink() {
        val link = scannedLink(qrScannedText)
        if (link == null) {
            qrStatus?.text =
                "The scanned text is not a web link."
            return
        }
        // Bahar ke browser mein nahi: MyDesk Browser
        // ke tab queue se andar hi khulega.
        if (!AppState.offerBrowserTab("phone", link)) {
            qrStatus?.text =
                "That link could not be opened."
            return
        }
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("open_browser_tab", true))
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Note editor se back = Notes list, activity
        // band nahi (rn approved editor window).
        if (notesEditorOpen) showNotes()
        else super.onBackPressed()
    }

    override fun onDestroy() {
        searchDebounce?.let {
            searchHandler.removeCallbacks(it) }
        searchSeq++
        searchListener?.let { UniversalSearch.removeListener(it) }
        notesListener?.let { NotesSync.removeListener(it) }
        shotListener?.let { ScreenshotSend.removeListener(it) }
        super.onDestroy()
    }
}
