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
            "search" -> showSearch()
            "notes" -> showNotes()
            "screenshot" -> showScreenshot()
            "ocr" -> showOcr()
            "qr" -> showQr()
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
    private var copyStatusView: TextView? = null
    private var copyProgressBar: ProgressBar? = null
    private var searchListener: (() -> Unit)? = null

    private fun showSearch() {
        val col = column()
        col.addView(label("Universal Search", 26f, ink, true))
        col.addView(label(
            "Search files on this phone and on your " +
                "connected Mac/PC together. Every result " +
                "shows which device and folder it is in. " +
                "Tap a result to save a copy to the " +
                "Phone, Mac or PC.",
            13f, muted).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(4) }
        })
        val queryBox = EditText(this).apply {
            hint = "File name, for example report"
            setTextColor(ink)
            setHintTextColor(muted)
            textSize = 16f
            background = rounded(card, 14,
                AppTheme.stroke(this@RemoteToolsActivity))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(14) }
            inputType = InputType.TYPE_CLASS_TEXT
        }
        col.addView(queryBox)
        col.addView(bigButton("Search") {
            runSearch(queryBox.text.toString())
        })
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
    }

    private fun runSearch(raw: String) {
        val q = raw.trim()
        if (q.isBlank()) {
            searchStatus?.text = "Type a file name first."
            return
        }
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
        copyStatusView?.text = UniversalSearch.copyStatus
        val pct = UniversalSearch.copyProgress
        copyProgressBar?.visibility =
            if (UniversalSearch.copyBusy && pct in 0..100)
                View.VISIBLE else View.GONE
        copyProgressBar?.progress = pct.coerceIn(0, 100)
        val results = searchResultsCol ?: return
        results.removeAllViews()
        for (hit in UniversalSearch.allHits()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(card, 14,
                    AppTheme.strokeSoft(this@RemoteToolsActivity))
                setPadding(dp(14), dp(10), dp(14), dp(10))
                isClickable = true
                contentDescription =
                    "${hit.name} on ${hit.deviceName}"
                layoutParams = LinearLayout.LayoutParams(-1, -2)
                    .apply { topMargin = dp(8) }
                setOnClickListener { showHitActions(hit) }
            }
            row.addView(label(
                (if (hit.isDir) "📁 " else "📄 ") + hit.name,
                15f, ink, true))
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
            row.addView(label(where, 12.5f, muted))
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

    private fun showHitActions(hit: UniversalSearch.Hit) {
        // Sirf connected device par save ka option;
        // Phone hamesha.
        val dests = mutableListOf("phone")
        dests.addAll(connectedDesktops())
        val labels = dests.map { dest ->
            "Save to " + when (dest) {
                "phone" -> "Phone Downloads"
                else -> UniversalSearch.deviceLabel(dest) +
                    " Downloads"
            } + if (dest == hit.device && dest != "phone")
                " (copy on same device)" else ""
        }.toTypedArray()
        AlertDialog.Builder(this, AppTheme.dialogTheme(this))
            .setTitle(hit.name)
            .setMessage(
                "On ${hit.deviceName}" +
                    if (hit.folder.isNotBlank())
                        "\nFolder: ${hit.folder}" else "")
            .setItems(labels) { _, which ->
                UniversalSearch.saveCopy(
                    this, hit, dests[which])
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------ notes

    private var notesStatus: TextView? = null
    private var notesCol: LinearLayout? = null
    private var notesListener: (() -> Unit)? = null

    private fun showNotes() {
        val col = column()
        col.addView(label("Notes", 26f, ink, true))
        col.addView(label(
            "Notes sync between this phone and your " +
                "connected Mac/PC over your local " +
                "network only — no cloud. A note written " +
                "here shows on the Mac/PC, and a note " +
                "written there shows here.",
            13f, muted).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(4) }
        })
        col.addView(bigButton("New note") {
            editNote(null)
        })
        col.addView(plainButton("Sync notes now") {
            NotesSync.syncNow(this)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(10) }
        })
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
        val listener = { runOnUiThread { paintNotes() } }
        notesListener = listener
        NotesSync.addListener(listener)
        paintNotes()
        if (connectedDesktops().isEmpty()) {
            status.text = "Mac/PC is not connected. Notes " +
                "are saved on this phone and will sync " +
                "when you connect."
        } else {
            NotesSync.syncNow(this)
        }
        setContentView(scrollOf(col))
    }

    private fun paintNotes() {
        if (NotesSync.syncStatus.isNotBlank())
            notesStatus?.text = NotesSync.syncStatus
        val list = notesCol ?: return
        list.removeAllViews()
        val notes = NotesSync.notes(this)
        if (notes.isEmpty()) {
            list.addView(label(
                "No notes yet. Tap New note to write one.",
                13.5f, muted))
            return
        }
        for (note in notes) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(card, 14,
                    AppTheme.strokeSoft(this@RemoteToolsActivity))
                setPadding(dp(14), dp(10), dp(14), dp(10))
                isClickable = true
                layoutParams = LinearLayout.LayoutParams(-1, -2)
                    .apply { topMargin = dp(8) }
                setOnClickListener { editNote(note) }
            }
            row.addView(label(
                note.title.ifBlank { "Untitled note" },
                15.5f, ink, true))
            if (note.body.isNotBlank())
                row.addView(label(
                    note.body.lineSequence().firstOrNull()
                        .orEmpty().take(90),
                    12.5f, muted))
            list.addView(row)
        }
    }

    private fun editNote(existing: NotesSync.Note?) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(4))
        }
        val titleBox = EditText(this).apply {
            hint = "Title"
            setText(existing?.title ?: "")
            setTextColor(ink); setHintTextColor(muted)
            textSize = 16f
        }
        val bodyBox = EditText(this).apply {
            hint = "Write your note…"
            setText(existing?.body ?: "")
            setTextColor(ink); setHintTextColor(muted)
            textSize = 15f
            minLines = 5
            gravity = Gravity.TOP
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        box.addView(titleBox)
        box.addView(bodyBox)
        val builder = AlertDialog.Builder(
            this, AppTheme.dialogTheme(this))
            .setTitle(if (existing == null) "New note"
            else "Edit note")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val title = titleBox.text.toString()
                val body = bodyBox.text.toString()
                if (title.isBlank() && body.isBlank()) {
                    Toast.makeText(this,
                        "Note is empty — nothing saved",
                        Toast.LENGTH_SHORT).show()
                } else {
                    NotesSync.upsert(
                        this, existing?.id, title, body)
                    paintNotes()
                }
            }
            .setNegativeButton("Cancel", null)
        if (existing != null) {
            builder.setNeutralButton("Delete") { _, _ ->
                NotesSync.delete(this, existing.id)
                paintNotes()
            }
        }
        builder.show()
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
        col.addView(label("OCR — Photo to Text", 26f, ink, true))
        col.addView(label(
            "Pick a photo and MyDesk reads the text in " +
                "it on this phone itself (ML Kit " +
                "on-device — the photo is not sent to " +
                "any cloud). Tap Copy and the text is " +
                "copied and automatically saved as a " +
                "note, which syncs to your connected " +
                "Mac/PC with Notes.",
            13f, muted).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(4) }
        })
        col.addView(bigButton("Pick a photo") {
            try {
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .apply {
                            addCategory(
                                Intent.CATEGORY_OPENABLE)
                            type = "image/*"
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
            hint = "Text from the photo will appear here"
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

    private fun runOcr(uri: Uri) {
        ocrStatus?.text = "Reading text from the photo…"
        val image = try {
            InputImage.fromFilePath(this, uri)
        } catch (e: Exception) {
            ocrStatus?.text =
                "That photo could not be opened: " +
                    (e.message ?: "unknown error")
            return
        }
        val recognizer = TextRecognition.getClient(
            TextRecognizerOptions.DEFAULT_OPTIONS)
        recognizer.process(image)
            .addOnSuccessListener { result ->
                val text = result.text.trim()
                try { recognizer.close() } catch (_: Exception) {}
                if (text.isBlank()) {
                    ocrTextBox?.setText("")
                    ocrStatus?.text =
                        "No text was found in that photo. " +
                            "Try a clearer, straight photo " +
                            "of printed text."
                } else {
                    ocrTextBox?.setText(text)
                    ocrLastNoteId = null
                    ocrLastSavedText = ""
                    ocrStatus?.text =
                        "Text found. Check it, then tap " +
                            "Copy text + save as note."
                }
            }
            .addOnFailureListener { e ->
                try { recognizer.close() } catch (_: Exception) {}
                ocrStatus?.text =
                    "Text could not be read from that " +
                        "photo: " +
                        (e.message ?: "unknown error")
            }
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

    override fun onDestroy() {
        searchListener?.let { UniversalSearch.removeListener(it) }
        notesListener?.let { NotesSync.removeListener(it) }
        shotListener?.let { ScreenshotSend.removeListener(it) }
        super.onDestroy()
    }
}
