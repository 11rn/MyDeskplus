package com.rn.twindesk

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Point
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.view.ActionMode
import android.view.DragEvent
import android.view.Gravity
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import kotlin.concurrent.thread

/**
 * Browser (rn): asal in-app WebView browser, teesra tab
 * bankar usi window ke section mein khulta hai.
 *
 * Browser screen par app ka naam / Dashboard-Tools-
 * Browser-Settings tab bar nahi dikhta (MainActivity
 * header + bottom nav chhupa deta hai) — sirf browser.
 * Upar wali line mein notch ke left chhota Home button
 * (tap = Dashboard wapas), beech khaali (notch ki
 * jagah), right Temp / Save. Ye line status bar ke
 * neeche hai (AppTheme.applyWindow decor ko system
 * bars ke andar rakhta hai), isliye notch/status bar
 * se takraav nahi aur khaali patti bhi nahi.
 *
 * Temp on = browser band hote hi history, cookies,
 * cache aur site data delete; Save on = data bacha
 * rahe. Choice prefs mein save rehti hai.
 *
 * Connected device ko bhejna (rn): photo/file link par
 * long-press = drag, neeche "Drop to send" target par
 * chhodo to sirf connected device ko jata hai. Text
 * select karne par menu mein Send option aata hai.
 * Upar Send button se page link / copied text / file /
 * photo bhi bhej sakte ho. Disconnected par ye saare
 * option hide rehte hain. Progress, success aur
 * failure browser ke andar hi dikhta hai.
 */
class BrowserSection(
    private val activity: Activity,
    private val onHome: () -> Unit = {}
) {
    private val bg: Int get() = AppTheme.bg(activity)
    private val card2: Int get() = AppTheme.card2(activity)
    private val ink: Int get() = AppTheme.ink(activity)
    private val muted: Int get() = AppTheme.muted(activity)

    private fun dp(v: Int) =
        (v * activity.resources.displayMetrics.density).toInt()

    private fun rounded(fill: Int, r: Int, stroke: Int = 0) =
        GradientDrawable().apply {
            setColor(fill); cornerRadius = dp(r).toFloat()
            if (stroke != 0) setStroke(dp(1), stroke)
        }

    private val tabs = mutableListOf<WebView>()
    private var active = 0
    private lateinit var host: FrameLayout
    private lateinit var tabRow: LinearLayout
    private lateinit var address: EditText
    private lateinit var progress: ProgressBar
    private lateinit var backBtn: Button
    private lateinit var fwdBtn: Button
    private var tempBtn: Button? = null
    private var saveBtn: Button? = null
    private var sendBtn: Button? = null
    private var sendStatusTv: TextView? = null
    private var sendProgress: ProgressBar? = null
    private var dropZone: TextView? = null
    @Volatile private var sending = false

    private fun web(): WebView = tabs[active]

    // -------------------------------------------------- Temp / Save
    private fun isTempMode(): Boolean =
        Hub.prefs(activity).getBoolean("browser_temp_mode", false)

    private fun setTempMode(temp: Boolean) {
        Hub.prefs(activity).edit()
            .putBoolean("browser_temp_mode", temp).apply()
        paintModeButtons()
        toast(if (temp)
            "Temp on: browser data will be deleted " +
                "when the browser closes"
        else
            "Save on: browser data will be kept")
    }

    private fun paintModeButtons() {
        val temp = isTempMode()
        fun paint(btn: Button?, selected: Boolean) {
            btn ?: return
            btn.setTextColor(
                if (selected) AppTheme.onPrimary(activity)
                else ink)
            btn.typeface = if (selected)
                Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            btn.background = rounded(
                if (selected) AppTheme.teal(activity) else card2,
                12, AppTheme.stroke(activity))
        }
        paint(tempBtn, temp)
        paint(saveBtn, !temp)
    }

    /**
     * Temp mode ka saara data delete: history, cookies,
     * cache, form data, site data (local storage /
     * databases / app cache) aur yaad rakha last page.
     * Khule tabs bhi band ho jate hain taaki agla
     * browser bilkul fresh khule.
     */
    private fun clearAllBrowserData() {
        Hub.prefs(activity).edit()
            .remove("browser_last_url").apply()
        val old = tabs.toList()
        tabs.clear(); active = 0
        old.forEach { v ->
            try { v.stopLoading() } catch (_: Exception) {}
            try { v.clearHistory() } catch (_: Exception) {}
            try { v.clearCache(true) } catch (_: Exception) {}
            try { v.clearFormData() } catch (_: Exception) {}
            try {
                v.clearSslPreferences()
            } catch (_: Exception) {}
            if (::host.isInitialized) host.removeView(v)
            try { v.destroy() } catch (_: Exception) {}
        }
        try {
            val cm = CookieManager.getInstance()
            cm.removeAllCookies(null)
            cm.removeSessionCookies(null)
            cm.flush()
        } catch (_: Exception) {}
        try {
            WebStorage.getInstance().deleteAllData()
        } catch (_: Exception) {}
        try {
            activity.deleteDatabase("webview.db")
            activity.deleteDatabase("webviewCache.db")
        } catch (_: Exception) {}
        try {
            File(activity.cacheDir, "browser-send")
                .deleteRecursively()
        } catch (_: Exception) {}
        if (::tabRow.isInitialized) paintTabs()
        if (::address.isInitialized) address.setText("")
    }

    /** Browser band (Dashboard wapas / back): Temp ho to data delete. */
    fun onBrowserClosed() {
        if (isTempMode()) clearAllBrowserData()
    }

    /** Browser dobara khula: tabs na hon (Temp clear ke baad) to fresh tab. */
    fun onBrowserOpened() {
        refreshConnected()
        if (::host.isInitialized && tabs.isEmpty()) {
            openTab(HOME_URL)
        } else if (tabs.isNotEmpty()) {
            paintChrome(); paintTabs()
        }
    }

    // ------------------------------------------- connected device
    /** Sirf asal connected device(s): "mac" / "pc" + label. */
    private fun connectedDevices(): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        if (AppState.connected) out.add(
            "mac" to AppState.macName.ifBlank { "Mac" })
        if (AppState.pcConnected) out.add(
            "pc" to AppState.pcName.ifBlank { "PC" })
        return out
    }

    /** Disconnected par Send option hide; connected par label ke saath. */
    fun refreshConnected() {
        val devices = connectedDevices()
        sendBtn?.let { btn ->
            val want = if (devices.isEmpty()) View.GONE
                else View.VISIBLE
            if (btn.visibility != want) btn.visibility = want
            val label = if (devices.size == 1)
                "Send to ${devices[0].second}" else "Send"
            if (btn.text.toString() != label) btn.text = label
        }
    }

    /**
     * Sirf connected device chuno. Ek hi connected ho to
     * seedha wahi; dono hon to sirf dono ke naam ki list.
     * Mac/PC slot ka address ek ho gaya ho to galat
     * device ko bhejne ke badle saaf mana.
     */
    private fun chooseDevice(
        action: (key: String, label: String) -> Unit
    ) {
        val devices = connectedDevices()
        if (devices.isEmpty()) {
            refreshConnected()
            setSendStatus("No device is connected — " +
                "nothing was sent.", hideAfter = true)
            return
        }
        fun go(key: String, label: String) {
            val macIp = Hub.ip(activity).trim()
            val pcIp = Hub.pcIp(activity).trim()
            if (macIp.isNotBlank() && pcIp.isNotBlank() &&
                    macIp.equals(pcIp, ignoreCase = true)) {
                setSendStatus("Mac and PC connection looks " +
                    "mixed up. Reconnect, then send again.",
                    hideAfter = true)
                return
            }
            if (key == "mac" && macIp.isBlank()) {
                setSendStatus("$label is not connected — " +
                    "nothing was sent.", hideAfter = true)
                return
            }
            if (key == "pc" && pcIp.isBlank()) {
                setSendStatus("$label is not connected — " +
                    "nothing was sent.", hideAfter = true)
                return
            }
            action(key, label)
        }
        if (devices.size == 1) {
            go(devices[0].first, devices[0].second)
        } else {
            AlertDialog.Builder(activity,
                AppTheme.dialogTheme(activity))
                .setTitle("Send to")
                .setItems(devices.map { it.second }
                    .toTypedArray()) { _, which ->
                    go(devices[which].first,
                        devices[which].second)
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun setSendStatus(
        msg: String,
        percent: Int? = null,
        indeterminate: Boolean = false,
        hideAfter: Boolean = false
    ) {
        activity.runOnUiThread {
            sendStatusTv?.apply {
                text = msg; visibility = View.VISIBLE
            }
            sendProgress?.apply {
                visibility = View.VISIBLE
                isIndeterminate = indeterminate
                if (!indeterminate && percent != null)
                    progress = percent.coerceIn(0, 100)
            }
            if (hideAfter) {
                sendStatusTv?.postDelayed({
                    if (!sending) {
                        sendStatusTv?.visibility = View.GONE
                        sendProgress?.visibility = View.GONE
                    }
                }, 6000)
            }
        }
    }

    /** Ek file connected device ko; progress callback percent deta hai. */
    private fun uploadOne(
        key: String, name: String, size: Long,
        openInput: () -> java.io.InputStream?,
        onPercent: (Int) -> Unit
    ): Hub.Result {
        val progressCb: (Long, Long) -> Unit = { done, total ->
            onPercent(if (total > 0)
                (done * 100 / total).toInt().coerceIn(0, 100)
            else 0)
        }
        return try {
            if (key == "pc") {
                Hub.saveToPcFile(activity, name, size,
                    openInput, progressCb)
            } else {
                val r = Hub.uploadDetailed(activity, name, size,
                    openInput, progressCb)
                if (r is Hub.Result.Ok) {
                    Hub.sendCommandDetailed(activity, "desktop",
                        "file_ready",
                        JSONObject().put("name", name))
                }
                r
            }
        } catch (e: Exception) {
            Hub.Result.Err(e.message ?: "Send failed")
        }
    }

    /** Text (selected / page link / copied) connected device ko. */
    private fun sendText(text: String, what: String = "Text") {
        val clean = text.trim()
        if (clean.isEmpty()) {
            toast("Nothing to send")
            return
        }
        if (sending) { toast("Wait — a send is already running"); return }
        chooseDevice { key, label ->
            sending = true
            setSendStatus("Sending $what to $label…",
                indeterminate = true)
            thread {
                val r = try {
                    if (key == "pc") {
                        val host = Hub.pcIp(activity)
                        val port = Hub.pcPort(activity)
                        val code = Hub.pcPin(activity)
                        val res = Hub.sendClipTo(host, port, code,
                            clean)
                        if (res is Hub.Result.Ok) {
                            Hub.sendCommandTo(host, port, code,
                                "clipboard_history_item",
                                JSONObject().put("text", clean)
                                    .put("at",
                                        System.currentTimeMillis()))
                        }
                        res
                    } else {
                        val res = Hub.sendClipDetailed(activity,
                            clean)
                        if (res is Hub.Result.Ok) {
                            Hub.sendCommandDetailed(activity,
                                "desktop", "clipboard_history_item",
                                JSONObject().put("text", clean)
                                    .put("at",
                                        System.currentTimeMillis()))
                        }
                        res
                    }
                } catch (e: Exception) {
                    Hub.Result.Err(e.message ?: "Send failed")
                }
                sending = false
                when (r) {
                    is Hub.Result.Ok -> setSendStatus(
                        "$what sent to $label ✓",
                        percent = 100, hideAfter = true)
                    is Hub.Result.Err -> setSendStatus(
                        "$what not sent to $label: ${r.message}",
                        percent = 0, hideAfter = true)
                }
            }
        }
    }

    private fun queryName(uri: Uri): String {
        try {
            activity.contentResolver.query(uri, null, null,
                null, null)?.use { c ->
                val i = c.getColumnIndex(
                    OpenableColumns.DISPLAY_NAME)
                if (i >= 0 && c.moveToFirst()) {
                    val n = c.getString(i)
                    if (!n.isNullOrBlank()) return n
                }
            }
        } catch (_: Exception) {}
        return uri.lastPathSegment?.substringAfterLast('/')
            ?.takeIf { it.isNotBlank() } ?: "file"
    }

    private fun querySize(uri: Uri): Long {
        try {
            activity.contentResolver.query(uri, null, null,
                null, null)?.use { c ->
                val i = c.getColumnIndex(OpenableColumns.SIZE)
                if (i >= 0 && c.moveToFirst() && !c.isNull(i))
                    return c.getLong(i)
            }
        } catch (_: Exception) {}
        return -1L
    }

    /** Phone se chuni file/photo connected device ko. */
    private fun sendUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        if (sending) { toast("Wait — a send is already running"); return }
        chooseDevice { key, label ->
            sending = true
            setSendStatus("Sending ${uris.size} file(s) " +
                "to $label 0%", percent = 0)
            thread {
                var sent = 0
                val failed = mutableListOf<String>()
                for ((index, uri) in uris.withIndex()) {
                    val name = queryName(uri)
                    val size = querySize(uri)
                    val r = uploadOne(key, name, size,
                        { activity.contentResolver
                            .openInputStream(uri) }) { pct ->
                        setSendStatus("Sending " +
                            "${index + 1}/${uris.size} to " +
                            "$label $pct% · $name", percent = pct)
                    }
                    if (r is Hub.Result.Ok) sent++
                    else failed.add(name)
                }
                sending = false
                if (failed.isEmpty()) setSendStatus(
                    "Sent $sent of ${uris.size} file(s) " +
                        "100% → $label Downloads ✓",
                    percent = 100, hideAfter = true)
                else setSendStatus(
                    "Sent $sent of ${uris.size} file(s) to " +
                        "$label. Failed: " +
                        failed.joinToString(", "),
                    percent = 0, hideAfter = true)
            }
        }
    }

    private fun fileNameFor(url: String, mime: String?,
                            disposition: String?): String {
        var name = ""
        if (!disposition.isNullOrBlank()) {
            val m = Regex("filename\\*?=(?:UTF-8'')?\"?([^\";]+)\"?")
                .find(disposition)
            if (m != null) name = try {
                URLDecoder.decode(m.groupValues[1].trim(), "UTF-8")
            } catch (_: Exception) { m.groupValues[1].trim() }
        }
        if (name.isBlank()) {
            name = try {
                Uri.parse(url).lastPathSegment.orEmpty()
            } catch (_: Exception) { "" }
            name = try {
                URLDecoder.decode(name, "UTF-8")
            } catch (_: Exception) { name }
        }
        name = name.replace(Regex("[/\\\\:*?\"<>|]"), "_")
            .trim().take(120)
        if (name.isBlank()) name = "download"
        if (!name.contains('.') && !mime.isNullOrBlank()) {
            val ext = MimeTypeMap.getSingleton()
                .getExtensionFromMimeType(
                    mime.substringBefore(';').trim())
            if (!ext.isNullOrBlank()) name = "$name.$ext"
        }
        return name
    }

    /**
     * Browser ki photo/file (URL) pehle phone par
     * download, phir connected device ko upload.
     * Dono phase ka progress dikhta hai.
     */
    private fun sendRemoteUrl(url: String, isImage: Boolean) {
        if (sending) { toast("Wait — a send is already running"); return }
        if (url.startsWith("blob:", true)) {
            // blob: page ke andar ki memory hai, bahar se
            // download nahi hoti — jhootha success nahi.
            setSendStatus("This photo/file cannot be sent " +
                "directly (blob). Use Send → Send page link.",
                hideAfter = true)
            return
        }
        chooseDevice { key, label ->
            sending = true
            val what = if (isImage) "photo" else "file"
            setSendStatus("Downloading $what…",
                indeterminate = true)
            thread {
                var tempFile: File? = null
                try {
                    val dir = File(activity.cacheDir,
                        "browser-send").apply { mkdirs() }
                    if (url.startsWith("data:", true)) {
                        val comma = url.indexOf(',')
                        if (comma < 0) throw Exception(
                            "Photo data could not be read")
                        val meta = url.substring(5, comma)
                        val mime = meta.substringBefore(';')
                            .ifBlank { "image/png" }
                        val bytes = if (meta.contains("base64"))
                            android.util.Base64.decode(
                                url.substring(comma + 1),
                                android.util.Base64.DEFAULT)
                        else URLDecoder.decode(
                            url.substring(comma + 1), "UTF-8")
                            .toByteArray(Charsets.UTF_8)
                        val name = fileNameFor("", mime, null)
                        val tf = File(dir, name)
                        tempFile = tf
                        tf.writeBytes(bytes)
                        setSendStatus("Sending $what to " +
                            "$label 0% · $name", percent = 0)
                        val r = uploadOne(key, name,
                            tf.length(),
                            { tf.inputStream() }) { pct ->
                            setSendStatus("Sending $what to " +
                                "$label $pct% · $name",
                                percent = pct)
                        }
                        finishRemote(r, what, label, name)
                        return@thread
                    }
                    val conn = URL(url).openConnection()
                        as HttpURLConnection
                    conn.connectTimeout = 15000
                    conn.readTimeout = 60000
                    conn.instanceFollowRedirects = true
                    try {
                        val cookie = CookieManager.getInstance()
                            .getCookie(url)
                        if (!cookie.isNullOrBlank())
                            conn.setRequestProperty("Cookie", cookie)
                    } catch (_: Exception) {}
                    if (tabs.isNotEmpty()) {
                        conn.setRequestProperty("User-Agent",
                            web().settings.userAgentString)
                        web().url?.let {
                            conn.setRequestProperty("Referer", it)
                        }
                    }
                    val code = conn.responseCode
                    if (code !in 200..299) throw Exception(
                        "Download failed (HTTP $code)")
                    val mime = conn.contentType
                    if (!isImage && mime != null &&
                            mime.startsWith("text/html")) {
                        // Ye file nahi, web page hai — link
                        // text bankar jayega, HTML file nahi.
                        conn.disconnect()
                        sending = false
                        sendText(url, "Link")
                        return@thread
                    }
                    val name = fileNameFor(url, mime,
                        conn.getHeaderField(
                            "Content-Disposition"))
                    val tf = File(dir, name)
                    tempFile = tf
                    val total = conn.contentLengthLong
                    conn.inputStream.use { inp ->
                        tf.outputStream().use { out ->
                            val buf = ByteArray(65536)
                            var done = 0L
                            while (true) {
                                val n = inp.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                done += n
                                if (total > 0) {
                                    val pct = (done * 100 / total)
                                        .toInt().coerceIn(0, 100)
                                    setSendStatus(
                                        "Downloading $what " +
                                            "$pct% · $name",
                                        percent = pct)
                                }
                            }
                        }
                    }
                    conn.disconnect()
                    if (tf.length() == 0L) throw Exception(
                        "Downloaded $what is empty")
                    setSendStatus("Sending $what to " +
                        "$label 0% · $name", percent = 0)
                    val r = uploadOne(key, name,
                        tf.length(),
                        { tf.inputStream() }) { pct ->
                        setSendStatus("Sending $what to " +
                            "$label $pct% · $name", percent = pct)
                    }
                    finishRemote(r, what, label, name)
                } catch (e: Exception) {
                    sending = false
                    setSendStatus("Could not send $what to " +
                        "$label: ${e.message ?: "failed"}",
                        percent = 0, hideAfter = true)
                } finally {
                    try { tempFile?.delete() } catch (_: Exception) {}
                }
            }
        }
    }

    private fun finishRemote(r: Hub.Result, what: String,
                             label: String, name: String) {
        sending = false
        when (r) {
            is Hub.Result.Ok -> setSendStatus(
                "Sent $what 100% → $label Downloads ✓ · $name",
                percent = 100, hideAfter = true)
            is Hub.Result.Err -> setSendStatus(
                "Could not send $what to $label: ${r.message}",
                percent = 0, hideAfter = true)
        }
    }

    /** Send button: page link / copied text / file / photo. */
    private fun showSendMenu() {
        val devices = connectedDevices()
        if (devices.isEmpty()) { refreshConnected(); return }
        val items = arrayOf(
            "Send page link",
            "Send copied text",
            "Send file",
            "Send photo")
        AlertDialog.Builder(activity,
            AppTheme.dialogTheme(activity))
            .setTitle(if (devices.size == 1)
                "Send to ${devices[0].second}" else "Send")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        if (tabs.isEmpty()) return@setItems
                        val url = web().url.orEmpty()
                        val title = web().title.orEmpty()
                        sendText(
                            if (title.isNotBlank() &&
                                    !url.contains(title))
                                "$title\n$url" else url,
                            "Link")
                    }
                    1 -> {
                        val cm = activity.getSystemService(
                            Context.CLIPBOARD_SERVICE)
                            as ClipboardManager
                        val text = cm.primaryClip
                            ?.takeIf { it.itemCount > 0 }
                            ?.getItemAt(0)
                            ?.coerceToText(activity)?.toString()
                            .orEmpty()
                        if (text.isBlank()) toast(
                            "Copy some text first, " +
                                "then tap Send")
                        else sendText(text)
                    }
                    2 -> pickFromPhone("*/*", REQ_FILE)
                    else -> pickFromPhone("image/*", REQ_PHOTO)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pickFromPhone(type: String, req: Int) {
        try {
            activity.startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    this.type = type
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }, req)
        } catch (e: Exception) {
            toast("File picker could not open: ${e.message}")
        }
    }

    /** MainActivity picker result yahan bhejta hai. */
    fun handleActivityResult(req: Int, res: Int,
                             data: Intent?): Boolean {
        if (req != REQ_FILE && req != REQ_PHOTO) return false
        if (res != Activity.RESULT_OK || data == null)
            return true
        val uris = mutableListOf<Uri>()
        data.clipData?.let { cd ->
            for (i in 0 until cd.itemCount)
                cd.getItemAt(i).uri?.let { uris.add(it) }
        }
        if (uris.isEmpty()) data.data?.let { uris.add(it) }
        if (uris.isNotEmpty()) sendUris(uris)
        return true
    }

    // ------------------------------------------------------ drag
    private data class DragPayload(val url: String,
                                   val isImage: Boolean)

    private inner class SendDragShadow(
        private val text: String
    ) : View.DragShadowBuilder() {
        override fun onProvideShadowMetrics(
            size: Point, touch: Point
        ) {
            size.set(dp(150), dp(52))
            touch.set(dp(75), dp(26))
        }
        override fun onDrawShadow(canvas: Canvas) {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            paint.color = AppTheme.teal(activity)
            canvas.drawRoundRect(0f, 0f, dp(150).toFloat(),
                dp(52).toFloat(), dp(16).toFloat(),
                dp(16).toFloat(), paint)
            paint.color = AppTheme.onPrimary(activity)
            paint.textSize = dp(14).toFloat()
            paint.typeface = Typeface.DEFAULT_BOLD
            paint.textAlign = Paint.Align.CENTER
            canvas.drawText(text, dp(75).toFloat(),
                dp(33).toFloat(), paint)
        }
    }

    private fun showDropZone(show: Boolean) {
        dropZone?.apply {
            if (show) {
                val devices = connectedDevices()
                text = if (devices.size == 1)
                    "Drop to send to ${devices[0].second}"
                else "Drop to send"
                visibility = View.VISIBLE
            } else visibility = View.GONE
        }
    }

    /**
     * Photo/file link par long-press = drag shuru.
     * Disconnected par drag bhi nahi (option hide).
     */
    private fun startDragFrom(view: WebView): Boolean {
        if (connectedDevices().isEmpty()) return false
        val hit = view.hitTestResult
        val url = hit.extra?.takeIf { it.isNotBlank() }
            ?: return false
        val isImage = hit.type == WebView.HitTestResult
            .IMAGE_TYPE ||
            hit.type == WebView.HitTestResult
                .SRC_IMAGE_ANCHOR_TYPE
        val isAnchor = hit.type == WebView.HitTestResult
            .SRC_ANCHOR_TYPE
        if (!isImage && !isAnchor) return false
        if (!url.startsWith("http", true) &&
                !url.startsWith("data:", true) &&
                !url.startsWith("blob:", true)) return false
        showDropZone(true)
        val clip = ClipData.newPlainText("browser-send", url)
        val started = view.startDragAndDrop(clip,
            SendDragShadow(if (isImage) "Send photo"
                else "Send file"),
            DragPayload(url, isImage), 0)
        if (!started) showDropZone(false)
        return started
    }

    private fun installDropTarget(root: View) {
        root.setOnDragListener { _, event ->
            val payload = event.localState as? DragPayload
                ?: return@setOnDragListener false
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED -> true
                DragEvent.ACTION_DRAG_ENTERED -> {
                    dropZone?.alpha = 1f; true
                }
                DragEvent.ACTION_DRAG_EXITED -> {
                    dropZone?.alpha = 0.75f; true
                }
                DragEvent.ACTION_DROP -> {
                    showDropZone(false)
                    // File jaisi link file bankar, aam web
                    // page link text bankar (sendRemoteUrl
                    // HTML par khud link bhejta hai).
                    sendRemoteUrl(payload.url, payload.isImage)
                    true
                }
                DragEvent.ACTION_DRAG_ENDED -> {
                    showDropZone(false); true
                }
                else -> true
            }
        }
    }

    // ------------------------------------------- text selection
    /**
     * Text select karne par menu mein "Send to …" —
     * sirf connected ho tab. Selected text JS se milta
     * hai, wahi connected device ko jata hai.
     */
    private inner class BrowserWebView : WebView(activity) {
        private fun wrap(
            callback: ActionMode.Callback
        ): ActionMode.Callback =
            object : ActionMode.Callback {
                override fun onCreateActionMode(
                    mode: ActionMode?, menu: Menu?
                ): Boolean {
                    val ok = callback.onCreateActionMode(
                        mode, menu)
                    val devices = connectedDevices()
                    if (devices.isNotEmpty() && menu != null) {
                        menu.add(Menu.NONE, MENU_SEND, 0,
                            if (devices.size == 1)
                                "Send to ${devices[0].second}"
                            else "Send to device")
                    }
                    return ok
                }
                override fun onPrepareActionMode(
                    mode: ActionMode?, menu: Menu?
                ): Boolean =
                    callback.onPrepareActionMode(mode, menu)
                override fun onActionItemClicked(
                    mode: ActionMode?, item: MenuItem?
                ): Boolean {
                    if (item?.itemId == MENU_SEND) {
                        evaluateJavascript(
                            "(window.getSelection ? " +
                                "window.getSelection()" +
                                ".toString() : '')") { raw ->
                            val text = try {
                                JSONArray("[$raw]")
                                    .optString(0)
                            } catch (_: Exception) { "" }
                            if (text.isBlank()) toast(
                                "Select some text first")
                            else sendText(text)
                        }
                        mode?.finish()
                        return true
                    }
                    return callback.onActionItemClicked(
                        mode, item)
                }
                override fun onDestroyActionMode(
                    mode: ActionMode?
                ) = callback.onDestroyActionMode(mode)
            }

        override fun startActionMode(
            callback: ActionMode.Callback
        ): ActionMode? =
            super.startActionMode(wrap(callback))

        override fun startActionMode(
            callback: ActionMode.Callback, type: Int
        ): ActionMode? =
            super.startActionMode(wrap(callback), type)
    }

    // ------------------------------------------------------ tabs
    private fun navBtn(text: String, desc: String,
                       click: () -> Unit) = Button(activity).apply {
        this.text = text; isAllCaps = false; textSize = 16f
        setTextColor(ink); contentDescription = desc
        background = rounded(card2, 12,
            AppTheme.stroke(activity))
        minWidth = 0; minimumWidth = 0
        setPadding(0, dp(6), 0, dp(6))
        layoutParams = LinearLayout.LayoutParams(dp(44), -2)
            .apply { rightMargin = dp(6) }
        setOnClickListener { click() }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun newTab(url: String): WebView {
        val view = BrowserWebView()
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            setSupportMultipleWindows(false)
        }
        try {
            CookieManager.getInstance()
                .setAcceptCookie(true)
            CookieManager.getInstance()
                .setAcceptThirdPartyCookies(view, true)
        } catch (_: Exception) {}
        view.setOnLongClickListener { startDragFrom(view) }
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                v: WebView?, req: WebResourceRequest?
            ): Boolean {
                val uri = req?.url ?: return false
                val scheme = uri.scheme?.lowercase()
                if (scheme == "http" || scheme == "https")
                    return false
                return try {
                    activity.startActivity(Intent(
                        Intent.ACTION_VIEW, uri)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    true
                } catch (_: Exception) {
                    toast("No app can open this link")
                    true
                }
            }

            override fun onPageFinished(v: WebView?, u: String?) {
                if (tabs.isNotEmpty() && v === web())
                    paintChrome()
                paintTabs()
            }

            override fun onReceivedError(
                v: WebView?, req: WebResourceRequest?,
                err: WebResourceError?
            ) {
                if (req?.isForMainFrame == true &&
                        tabs.isNotEmpty() && v === web()) {
                    toast("Page could not load. " +
                        "Check your internet connection.")
                    paintChrome()
                }
            }
        }
        view.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(v: WebView?, p: Int) {
                if (tabs.isNotEmpty() && v === web()) {
                    progress.progress = p
                    progress.visibility =
                        if (p in 1..99) View.VISIBLE
                        else View.GONE
                }
            }

            override fun onReceivedTitle(v: WebView?, t: String?) {
                paintTabs()
            }
        }
        view.setDownloadListener { downloadUrl, _, _, _, _ ->
            // Page se download: connected ho to seedha
            // connected device ko, warna saaf message.
            if (connectedDevices().isNotEmpty() &&
                    !downloadUrl.isNullOrBlank()) {
                sendRemoteUrl(downloadUrl, false)
            } else {
                toast("Downloads are not supported " +
                    "in MyDesk Browser yet")
            }
        }
        view.loadUrl(url)
        return view
    }

    private fun openTab(url: String) {
        if (tabs.size >= 5) {
            toast("Maximum 5 tabs. Long-press a tab to close it.")
            return
        }
        val view = newTab(url)
        tabs.add(view)
        host.addView(view, FrameLayout.LayoutParams(-1, -1))
        selectTab(tabs.lastIndex)
    }

    private fun selectTab(index: Int) {
        if (index !in tabs.indices) return
        active = index
        tabs.forEachIndexed { i, v ->
            v.visibility = if (i == active) View.VISIBLE
                else View.GONE
        }
        paintChrome(); paintTabs()
    }

    private fun closeTab(index: Int) {
        if (tabs.size <= 1) {
            toast("Last tab cannot be closed")
            return
        }
        val view = tabs.removeAt(index)
        host.removeView(view)
        view.stopLoading(); view.destroy()
        if (active >= tabs.size) active = tabs.lastIndex
        selectTab(active)
    }

    private fun paintTabs() {
        if (!::tabRow.isInitialized) return
        tabRow.removeAllViews()
        tabs.forEachIndexed { i, v ->
            val title = v.title?.takeIf { it.isNotBlank() }
                ?: hostOf(v.url) ?: "New tab"
            tabRow.addView(Button(activity).apply {
                text = title; isAllCaps = false; textSize = 12f
                maxLines = 1
                ellipsize = android.text.TextUtils
                    .TruncateAt.END
                setTextColor(if (i == active)
                    AppTheme.onPrimary(activity)
                    else ink)
                background = rounded(
                    if (i == active)
                        AppTheme.teal(activity)
                    else card2, 12,
                    AppTheme.stroke(activity))
                minWidth = 0; minimumWidth = 0
                setPadding(dp(10), dp(4), dp(10), dp(4))
                layoutParams = LinearLayout.LayoutParams(
                    0, -2, 1f).apply { rightMargin = dp(6) }
                setOnClickListener { selectTab(i) }
                setOnLongClickListener { closeTab(i); true }
            })
        }
        tabRow.addView(Button(activity).apply {
            text = "+"; isAllCaps = false; textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ink); contentDescription = "New tab"
            background = rounded(card2, 12,
                AppTheme.stroke(activity))
            minWidth = 0; minimumWidth = 0
            setPadding(0, dp(4), 0, dp(4))
            layoutParams = LinearLayout.LayoutParams(dp(44), -2)
            setOnClickListener { openTab(HOME_URL) }
        })
    }

    private fun hostOf(url: String?): String? = try {
        if (url.isNullOrBlank()) null
        else Uri.parse(url).host
    } catch (_: Exception) { null }

    private fun paintChrome() {
        if (!::address.isInitialized || tabs.isEmpty()) return
        val url = web().url.orEmpty()
        if (!address.hasFocus()) address.setText(url)
        backBtn.alpha = if (web().canGoBack()) 1f else 0.4f
        fwdBtn.alpha = if (web().canGoForward()) 1f else 0.4f
        // Temp mode mein last page yaad nahi rakha jata.
        if (!isTempMode() && url.startsWith("http")) {
            Hub.prefs(activity).edit()
                .putString("browser_last_url", url).apply()
        }
    }

    private fun go(raw: String) {
        val text = raw.trim()
        if (text.isEmpty() || tabs.isEmpty()) return
        val url = when {
            text.startsWith("http://", true) ||
                text.startsWith("https://", true) -> text
            !text.contains(' ') && text.contains('.') ->
                "https://$text"
            else -> "https://www.google.com/search?q=" +
                URLEncoder.encode(text, "UTF-8")
        }
        address.clearFocus()
        web().loadUrl(url)
    }

    private fun toast(msg: String) =
        Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()

    /** Section ka poora view; MainActivity page host mein lagata hai. */
    fun build(): View {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = FrameLayout.LayoutParams(-1, -1)
        }
        installDropTarget(root)

        // Upar wali line: notch ke left chhota Home,
        // beech khaali, right Temp / Save. App ka naam
        // yahan nahi hai.
        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        topRow.addView(Button(activity).apply {
            text = "⌂ Home"; isAllCaps = false; textSize = 13f
            setTextColor(ink)
            contentDescription = "Home — back to Dashboard"
            background = rounded(card2, 12,
                AppTheme.stroke(activity))
            minWidth = 0; minimumWidth = 0
            minHeight = 0; minimumHeight = 0
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(-2, -2)
            setOnClickListener { onHome() }
        })
        // Notch ke liye beech ki khaali jagah.
        topRow.addView(View(activity),
            LinearLayout.LayoutParams(0, dp(1), 1f))
        fun modeBtn(label: String, temp: Boolean) =
            Button(activity).apply {
                text = label; isAllCaps = false
                textSize = 13f
                contentDescription = if (temp)
                    "Temp — delete browser data when " +
                        "the browser closes"
                else
                    "Save — keep browser data"
                minWidth = 0; minimumWidth = 0
                minHeight = 0; minimumHeight = 0
                setPadding(dp(12), dp(6), dp(12), dp(6))
                layoutParams =
                    LinearLayout.LayoutParams(-2, -2)
                        .apply { if (!temp) leftMargin = dp(6) }
                setOnClickListener { setTempMode(temp) }
            }
        tempBtn = modeBtn("Temp", true)
        saveBtn = modeBtn("Save", false)
        topRow.addView(tempBtn)
        topRow.addView(saveBtn)
        root.addView(topRow)
        paintModeButtons()

        tabRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(8) }
        }
        root.addView(tabRow)

        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(8) }
        }
        backBtn = navBtn("‹", "Back") {
            if (tabs.isNotEmpty() && web().canGoBack())
                web().goBack()
        }
        fwdBtn = navBtn("›", "Forward") {
            if (tabs.isNotEmpty() && web().canGoForward())
                web().goForward()
        }
        bar.addView(backBtn); bar.addView(fwdBtn)
        bar.addView(navBtn("⟳", "Reload") {
            if (tabs.isNotEmpty()) web().reload()
        })
        address = EditText(activity).apply {
            hint = "Search or type a web address"
            setHintTextColor(muted); setTextColor(ink)
            textSize = 14f; maxLines = 1
            isSingleLine = true
            background = rounded(card2, 12,
                AppTheme.stroke(activity))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            imeOptions = EditorInfo.IME_ACTION_GO
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_URI
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_GO ||
                        (event?.keyCode == KeyEvent.KEYCODE_ENTER &&
                            event.action == KeyEvent.ACTION_DOWN)) {
                    go(text.toString()); true
                } else false
            }
            setOnFocusChangeListener { _, has ->
                if (has) selectAll()
            }
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        bar.addView(address)
        // Send: sirf connected device ho tab dikhe.
        sendBtn = Button(activity).apply {
            text = "Send"; isAllCaps = false; textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(AppTheme.onPrimary(activity))
            contentDescription =
                "Send to connected device"
            background = rounded(AppTheme.teal(activity), 12,
                AppTheme.stroke(activity))
            minWidth = 0; minimumWidth = 0
            minHeight = 0; minimumHeight = 0
            maxLines = 1
            maxWidth = dp(128)
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(-2, -2)
                .apply { leftMargin = dp(6) }
            visibility = View.GONE
            setOnClickListener { showSendMenu() }
        }
        bar.addView(sendBtn)
        root.addView(bar)

        progress = ProgressBar(activity, null,
            android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, dp(3))
                .apply { topMargin = dp(6) }
        }
        root.addView(progress)

        // Send progress / success / failure yahin dikhe.
        sendStatusTv = TextView(activity).apply {
            textSize = 13f; setTextColor(ink)
            visibility = View.GONE
            setPadding(dp(4), dp(6), dp(4), dp(2))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        root.addView(sendStatusTv)
        sendProgress = ProgressBar(activity, null,
            android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, dp(4))
                .apply { topMargin = dp(4) }
        }
        root.addView(sendProgress)

        val hostWrap = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
                .apply { topMargin = dp(6) }
        }
        host = FrameLayout(activity).apply {
            layoutParams = FrameLayout.LayoutParams(-1, -1)
            setBackgroundColor(
                android.graphics.Color.WHITE)
        }
        hostWrap.addView(host)
        // Drag ka drop target: sirf drag ke time dikhta
        // hai, connected device ka naam ke saath.
        dropZone = TextView(activity).apply {
            text = "Drop to send"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(AppTheme.onPrimary(activity))
            background = rounded(AppTheme.teal(activity), 18,
                AppTheme.stroke(activity))
            setPadding(dp(16), dp(18), dp(16), dp(18))
            visibility = View.GONE
            alpha = 0.75f
            layoutParams = FrameLayout.LayoutParams(
                -1, -2, Gravity.BOTTOM).apply {
                leftMargin = dp(12); rightMargin = dp(12)
                bottomMargin = dp(16)
            }
        }
        hostWrap.addView(dropZone)
        root.addView(hostWrap)

        refreshConnected()
        if (isTempMode()) {
            // Pichhli baar app beech mein band ho gaya ho
            // to bhi Temp data bacha na rahe.
            clearAllBrowserData()
            openTab(HOME_URL)
        } else {
            val start = Hub.prefs(activity)
                .getString("browser_last_url", "")
                ?.takeIf { it.startsWith("http") }
                ?: HOME_URL
            openTab(start)
        }
        return root
    }

    /** System back: page history ho to wahi, warna false. */
    fun handleBack(): Boolean {
        if (tabs.isNotEmpty() && web().canGoBack()) {
            web().goBack(); paintChrome()
            return true
        }
        return false
    }

    fun onPause() { tabs.forEach { it.onPause() } }

    fun onResume() {
        tabs.forEach { it.onResume() }
        refreshConnected()
        if (tabs.isNotEmpty()) paintChrome()
    }

    fun destroy() {
        if (isTempMode()) {
            clearAllBrowserData()
            return
        }
        val old = tabs.toList()
        tabs.clear()
        old.forEach {
            if (::host.isInitialized) host.removeView(it)
            it.stopLoading(); it.destroy()
        }
    }

    companion object {
        private const val HOME_URL = "https://www.google.com/"
        private const val MENU_SEND = 0x4d44
        const val REQ_FILE = 71
        const val REQ_PHOTO = 72
        // Build.VERSION ka istemal sirf API note ke liye;
        // minSdk 26 par drag API uplabdh hai.
        @Suppress("unused")
        private val MIN_DRAG_SDK = Build.VERSION_CODES.N
    }
}
