package com.rn.twindesk

import android.annotation.SuppressLint
import android.app.Activity
import android.app.DownloadManager
import android.content.ContentValues
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Point
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.MediaStore
import android.provider.Settings
import android.provider.OpenableColumns
import android.view.ActionMode
import android.view.DragEvent
import android.view.Gravity
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.ViewGroup
import android.view.autofill.AutofillManager
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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
 * Browser appearance (rn): by default app ke
 * dark/light jaisa ("Follow app"), Browser settings
 * se Dark/Light alag bhi chun sakte hain — choice
 * prefs mein saved. Plugins (Browser settings >
 * Plugins) har ek on/off saved: ad-block (built-in),
 * password manager (phone ka autofill; MyDesk khud
 * password store nahi karta), dark mode (page
 * dark), video download (sirf direct video file),
 * screenshot (visible page, Pictures me), translate
 * (page text, Google Translate), PDF (control bar
 * ke PDF button se ek tap me Downloads me save,
 * success/failure yahin dikhta hai; Print alag).
 * Jo nahi ho sakta (streaming/DRM video, poori
 * layout translate) wahan naam lekar saaf message.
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
    private val onHome: () -> Unit = {},
    // Voice mic (v1.0.9): sunna MainActivity karta hai,
    // command wapas yahin ke tab/search par lagta hai.
    private val onVoice: () -> Unit = {}
) {
    // Browser ke rang browser appearance se: Follow
    // app (default) par app theme jaisa, Dark/Light
    // chuna ho to browser apna mode rakhta hai.
    private fun c(dark: String, light: String) =
        Color.parseColor(if (browserDark()) dark else light)
    private val bg: Int get() = c("#050B18", "#F1F5F9")
    private val card: Int get() = c("#101E36", "#FFFFFF")
    private val card2: Int get() = c("#16263F", "#E8EEF7")
    private val ink: Int get() = c("#F2F6FF", "#0F172A")
    private val muted: Int get() = c("#93A4C3", "#475569")
    private val teal: Int get() = c("#2DD4BF", "#0F766E")
    private val onPrimary: Int
        get() = c("#04211C", "#FFFFFF")
    private val stroke: Int get() = c("#2A3F5F", "#C3D0E4")
    private val amber: Int get() = c("#F59E0B", "#D97706")

    // --------------------------------- appearance + plugins
    /** "app" (default, app jaisa) / "dark" / "light". */
    private fun browserAppearance(): String =
        Hub.prefs(activity).getString(
            "browser_appearance", "app")
            ?.takeIf { it in listOf("app", "dark",
                "light") } ?: "app"

    private fun browserDark(): Boolean =
        when (browserAppearance()) {
            "dark" -> true
            "light" -> false
            else -> AppTheme.isDark(activity)
        }

    private fun appearanceLabel(): String =
        when (browserAppearance()) {
            "dark" -> "Dark"
            "light" -> "Light"
            else -> "Follow app — " +
                (if (AppTheme.isDark(activity))
                    "Dark" else "Light") +
                " (same as app)"
        }

    private fun setBrowserAppearance(value: String) {
        if (value == browserAppearance()) return
        Hub.prefs(activity).edit()
            .putString("browser_appearance", value)
            .apply()
        // Chrome naye rang me dobara bane (tabs/page
        // wahi rehte hain), page dark/light turant
        // lage, home page naye mode me reload ho.
        rebuildChrome()
        tabs.forEach { applyPageAppearance(it) }
        deepSeekWeb?.let { applyPageAppearance(it) }
        tabs.filter { isHomeUrl(it.url) }
            .forEach { loadInTab(it, HOME_URL) }
        toast("Browser appearance: " +
            appearanceLabel())
    }

    private fun browserDialogTheme(): Int =
        if (browserDark())
            android.R.style.Theme_Material_Dialog_Alert
        else
            android.R.style
                .Theme_Material_Light_Dialog_Alert

    /** Plugin on/off, prefs mein saved. Default on. */
    private fun pluginOn(id: String): Boolean =
        Hub.prefs(activity).getBoolean(
            "browser_plugin_$id", true)

    private fun setPluginOn(id: String, on: Boolean) {
        Hub.prefs(activity).edit()
            .putBoolean("browser_plugin_$id", on)
            .apply()
    }

    private fun passwordPluginOn() =
        pluginOn("password_manager")
    private fun darkModePluginOn() =
        pluginOn("dark_mode")
    private fun videoPluginOn() =
        pluginOn("video_download")
    private fun screenshotPluginOn() =
        pluginOn("screenshot")
    private fun translatePluginOn() =
        pluginOn("translate")
    private fun pdfPluginOn() = pluginOn("pdf")

    /** Page dark tabhi jab appearance dark + plugin on. */
    private fun pageDarkOn(): Boolean =
        darkModePluginOn() && browserDark()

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
    private var modeSwitchBtn: Button? = null
    // Temp/Save switch sirf Browser khula ho tab
    // dikhe (rn) — Browser band hote hi GONE,
    // bahar (Dashboard/Settings/category) kahin nahi.
    private var browserOpen = false
    private var sendBtn: Button? = null
    private var sendTabBtn: Button? = null
    private var bookmarkBtn: Button? = null
    private var controlBar: LinearLayout? = null
    private var bookmarkStrip: HorizontalScrollView? = null
    private var bookmarkRow: LinearLayout? = null
    // Page ka favicon (logo) host ke hisaab se yaad;
    // bookmark add hote hi wahi logo saath save hota hai.
    private val favicons =
        mutableMapOf<String, Bitmap>()
    // Adaptive Tab Color: har tab ke page ka
    // theme-color (meta tag) yaad rakho.
    private val tabThemeColors =
        mutableMapOf<WebView, Int>()
    private var sendStatusTv: TextView? = null
    private var sendProgress: ProgressBar? = null
    private var dropZone: TextView? = null
    // DeepSeek built-in extension (rn): bottom panel
    // me chat.deepseek.com, alag WebView me. Login
    // rn khud karega; panel pehli baar khulne par hi
    // load hota hai, pehle se download/load nahi.
    private var deepSeekBtn: Button? = null
    private var deepSeekPanel: LinearLayout? = null
    private var deepSeekWebHost: FrameLayout? = null
    private var deepSeekWeb: WebView? = null
    private var deepSeekStatus: TextView? = null
    private var rootView: LinearLayout? = null
    private var builtDark: Boolean? = null
    private var pdfBtn: Button? = null
    @Volatile private var sending = false
    @Volatile private var pdfSaving = false

    private fun web(): WebView = tabs[active]

    // -------------------------------------------------- Temp / Save
    private fun isTempMode(): Boolean =
        Hub.prefs(activity).getBoolean("browser_temp_mode", false)

    private fun setTempMode(temp: Boolean) {
        Hub.prefs(activity).edit()
            .putBoolean("browser_temp_mode", temp).apply()
        paintModeSwitch()
        toast(if (temp)
            "Temp on: browser data will be deleted " +
                "when the browser closes"
        else
            "Save on: browser data will be kept")
    }

    /**
     * Temp/Save ek hi chhota switch notch ke right
     * (rn): ek tap Temp, dusra tap Save. Jo mode
     * chalu hai wahi naam green par dikhta hai.
     */
    private fun paintModeSwitch() {
        val btn = modeSwitchBtn ?: return
        btn.visibility = if (browserOpen) View.VISIBLE
            else View.GONE
        val temp = isTempMode()
        btn.text = if (temp) "Temp" else "Save"
        btn.setTextColor(Color.WHITE)
        btn.typeface = Typeface.DEFAULT_BOLD
        btn.background = rounded(
            Color.parseColor("#16A34A"), 12,
            Color.parseColor("#15803D"))
        btn.contentDescription = if (temp)
            "Temp on — tap for Save. Browser data " +
                "will be deleted when the browser closes"
        else
            "Save on — tap for Temp. Browser data " +
                "will be kept"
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
        // Temp clear me DeepSeek panel bhi band aur
        // uska WebView destroy — login/session cookie
        // neeche removeAllCookies se saaf hota hai.
        // Save mode me ye nahi chalta, login bacha
        // rehta hai.
        deepSeekPanel?.visibility = View.GONE
        deepSeekWeb?.let { v ->
            try { v.stopLoading() } catch (_: Exception) {}
            try { v.clearHistory() } catch (_: Exception) {}
            deepSeekWebHost?.removeView(v)
            try { v.destroy() } catch (_: Exception) {}
        }
        deepSeekWeb = null
        paintDeepSeekVisibility()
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

    /**
     * Browser band (Dashboard wapas / back): AI
     * (DeepSeek) sirf full-screen Browser par kaam
     * karta hai (rn) — Browser se bahar panel band
     * aur pause, button bhi Browser screen ke bahar
     * kahin nahi hai. Temp ho to data delete.
     */
    fun onBrowserClosed() {
        browserOpen = false
        modeSwitchBtn?.visibility = View.GONE
        deepSeekPanel?.visibility = View.GONE
        try { deepSeekWeb?.onPause() }
        catch (_: Exception) {}
        paintDeepSeekVisibility()
        if (isTempMode()) clearAllBrowserData()
    }

    /** Browser dobara khula: tabs na hon (Temp clear ke baad) to fresh tab. */
    fun onBrowserOpened() {
        browserOpen = true
        // Follow app me app theme badla ho (ya browser
        // mode alag ho) to chrome naye rang me bane.
        if (rootView != null &&
                builtDark != browserDark())
            rebuildChrome()
        tabs.forEach { applyPageAppearance(it) }
        paintPdfButton()
        refreshConnected()
        paintDeepSeekVisibility()
        paintModeSwitch()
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
        // Send tab bhi sirf connected ho tab dikhe.
        sendTabBtn?.let { btn ->
            val want = if (devices.isEmpty()) View.GONE
                else View.VISIBLE
            if (btn.visibility != want) btn.visibility = want
            val label = if (devices.size == 1)
                "Send tab to ${devices[0].second}"
            else "Send tab"
            if (btn.text.toString() != label) btn.text = label
        }
    }

    /**
     * One tap: current tab connected Mac/PC ke Browser
     * me khule (POST /api/browser/open-tab). Sirf
     * connected device ka option; dono hon to sirf
     * dono ki list. Success/failure yahin dikhta hai.
     */
    private fun sendCurrentTab() {
        if (tabs.isEmpty()) { toast("No tab to send"); return }
        val url = web().url.orEmpty()
        if (isHomeUrl(url) ||
                (!url.startsWith("http://", true) &&
                !url.startsWith("https://", true))) {
            toast("Open a website first, then send " +
                "the tab")
            return
        }
        if (sending) {
            toast("Wait — a send is already running")
            return
        }
        chooseDevice { key, label ->
            sending = true
            setSendStatus("Sending tab to $label…",
                indeterminate = true)
            thread {
                val r = try {
                    if (key == "pc") Hub.sendBrowserTabTo(
                        Hub.pcIp(activity),
                        Hub.pcPort(activity),
                        Hub.pcPin(activity), url)
                    else Hub.sendBrowserTab(activity, url)
                } catch (e: Exception) {
                    Hub.Result.Err(e.message
                        ?: "Tab could not be sent")
                }
                sending = false
                when (r) {
                    is Hub.Result.Ok -> setSendStatus(
                        "Tab sent to $label ✓",
                        percent = 100, hideAfter = true)
                    is Hub.Result.Err -> setSendStatus(
                        "Tab not sent to $label: " +
                            r.message,
                        percent = 0, hideAfter = true)
                }
            }
        }
    }

    /**
     * Desktop se aaya tab (browserTabUrl) isi Browser
     * me kholo. Naya tab; 5 tab bhar gaye hon to
     * current tab me hi khule. Build na hua ho to
     * false — caller pehle build karwata hai.
     */
    fun openReceivedTab(url: String): Boolean {
        if (!::host.isInitialized) return false
        val clean = url.trim()
        if (!clean.startsWith("http://", true) &&
                !clean.startsWith("https://", true))
            return false
        if (tabs.isEmpty() || tabs.size >= 5) {
            if (tabs.isEmpty()) openTab(clean)
            else {
                web().loadUrl(clean)
                paintChrome(); paintTabs()
            }
        } else {
            openTab(clean)
        }
        return tabs.isNotEmpty()
    }

    /**
     * Sirf connected device chuno. Ek hi connected ho to
     * seedha wahi; dono hon to sirf dono ke naam ki list.
     * Mac/PC slot ka address ek ho gaya ho to galat
     * device ko bhejne ke badle saaf mana.
     */
    // ---- Voice commands (v1.0.9): MainActivity mic se
    // sunkar yahan bhejta hai. Jo na ho sake, saaf toast.
    fun voiceSearch(query: String) {
        if (tabs.isEmpty()) openTab(searchUrl(query))
        else go(query)
        toast("Searching: $query")
    }

    fun voiceNewTab() {
        val before = tabs.size
        openTab(HOME_URL)
        if (tabs.size > before) toast("New tab khul gaya")
    }

    fun voiceCloseTab() {
        if (tabs.size <= 1)
            toast("Ek hi tab hai — band nahi hoga")
        else { closeTab(active); toast("Tab band ho gaya") }
    }

    fun voiceSelectTab(oneBased: Int) {
        if (oneBased in 1..tabs.size) {
            selectTab(oneBased - 1)
            toast("Tab $oneBased")
        } else toast("Tab $oneBased nahi hai — " +
            "kul ${tabs.size} tab hain")
    }

    fun voiceNextTab() {
        if (tabs.size <= 1) toast("Ek hi tab hai")
        else selectTab((active + 1) % tabs.size)
    }

    fun voicePrevTab() {
        if (tabs.size <= 1) toast("Ek hi tab hai")
        else selectTab(
            (active - 1 + tabs.size) % tabs.size)
    }

    fun voiceBack() {
        if (tabs.isNotEmpty() && web().canGoBack()) {
            web().goBack(); paintChrome()
        } else toast("Peeche jaane ko page nahi hai")
    }

    fun voiceForward() {
        if (tabs.isNotEmpty() && web().canGoForward()) {
            web().goForward(); paintChrome()
        } else toast("Aage jaane ko page nahi hai")
    }

    fun voiceReload() {
        if (tabs.isNotEmpty()) {
            web().reload(); toast("Page reload ho raha hai")
        } else toast("Reload ke liye page kholo pehle")
    }

    /** Voice "AI Chat": Browser mein DeepSeek panel. */
    fun openAiChatPanel() = toggleDeepSeekPanel(true)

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
                browserDialogTheme())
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
            "Send this tab",
            "Send copied text",
            "Send file",
            "Send photo")
        AlertDialog.Builder(activity,
            browserDialogTheme())
            .setTitle(if (devices.size == 1)
                "Send to ${devices[0].second}" else "Send")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> sendCurrentTab()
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
        if (req == REQ_EXT) {
            if (res == Activity.RESULT_OK &&
                    data?.data != null)
                saveExtensionFile(data.data!!)
            return true
        }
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
            paint.color = teal
            canvas.drawRoundRect(0f, 0f, dp(150).toFloat(),
                dp(52).toFloat(), dp(16).toFloat(),
                dp(16).toFloat(), paint)
            paint.color = onPrimary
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
                    if (translatePluginOn() &&
                            menu != null) {
                        menu.add(Menu.NONE,
                            MENU_TRANSLATE, 1,
                            "Translate")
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
                    if (item?.itemId == MENU_SEND ||
                            item?.itemId ==
                                MENU_TRANSLATE) {
                        val translate =
                            item.itemId == MENU_TRANSLATE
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
                            else if (translate)
                                translateText(text)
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

    // -------------------------------------------------- bookmarks
    // Bookmark apne logo (favicon) ke saath (rn): chip
    // par site ka logo + naam, tap = page khule,
    // long-press = bookmark hate. Prefs me JSON:
    // [{url,title,favicon(base64 png)}]. Temp/Save se
    // alag hai — bookmark user ne khud save kiya hai,
    // Temp band hone par browser data delete hota hai,
    // bookmark nahi.
    private data class Bookmark(
        val url: String, val title: String,
        val faviconB64: String
    )

    private fun loadBookmarks(): MutableList<Bookmark> {
        val out = mutableListOf<Bookmark>()
        try {
            val arr = JSONArray(Hub.prefs(activity)
                .getString("browser_bookmarks", "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("url")
                if (url.isBlank()) continue
                out.add(Bookmark(url,
                    o.optString("title").ifBlank { url },
                    o.optString("favicon")))
            }
        } catch (_: Exception) {}
        return out
    }

    private fun saveBookmarks(list: List<Bookmark>) {
        val arr = JSONArray()
        list.forEach { b ->
            arr.put(JSONObject().put("url", b.url)
                .put("title", b.title)
                .put("favicon", b.faviconB64))
        }
        Hub.prefs(activity).edit()
            .putString("browser_bookmarks", arr.toString())
            .apply()
    }

    private fun faviconToB64(icon: Bitmap): String {
        return try {
            val scaled = if (icon.width > 64 ||
                    icon.height > 64)
                Bitmap.createScaledBitmap(icon, 64, 64,
                    true)
            else icon
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.PNG,
                100, out)
            android.util.Base64.encodeToString(
                out.toByteArray(),
                android.util.Base64.NO_WRAP)
        } catch (_: Exception) { "" }
    }

    private fun faviconFromB64(b64: String): Bitmap? {
        if (b64.isBlank()) return null
        return try {
            val bytes = android.util.Base64.decode(
                b64, android.util.Base64.DEFAULT)
            BitmapFactory.decodeByteArray(
                bytes, 0, bytes.size)
        } catch (_: Exception) { null }
    }

    /** Logo baad me aaya ho to bookmark me jod do. */
    private fun attachFaviconToBookmark(
        host: String, icon: Bitmap
    ) {
        val list = loadBookmarks()
        var changed = false
        val updated = list.map { b ->
            if (b.faviconB64.isBlank() &&
                    hostOf(b.url) == host) {
                changed = true
                b.copy(faviconB64 = faviconToB64(icon))
            } else b
        }
        if (changed) {
            saveBookmarks(updated)
            paintBookmarks()
        }
    }

    /** Logo na mila ho to site se /favicon.ico lao. */
    private fun fetchFavicon(bookmarkUrl: String) {
        val host = hostOf(bookmarkUrl) ?: return
        thread {
            try {
                val conn = URL(
                    "https://$host/favicon.ico")
                    .openConnection() as HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.instanceFollowRedirects = true
                if (conn.responseCode in 200..299) {
                    val icon = conn.inputStream.use {
                        BitmapFactory.decodeStream(it)
                    }
                    if (icon != null) {
                        favicons[host] = icon
                        activity.runOnUiThread {
                            attachFaviconToBookmark(
                                host, icon)
                        }
                    }
                }
                conn.disconnect()
            } catch (_: Exception) {}
        }
    }

    private fun isBookmarked(url: String): Boolean =
        loadBookmarks().any { it.url == url }

    private fun paintBookmarkButton() {
        val btn = bookmarkBtn ?: return
        val url = if (tabs.isEmpty()) ""
            else web().url.orEmpty()
        val marked = url.isNotBlank() &&
            isBookmarked(url)
        btn.text = if (marked) "\u2605" else "\u2606"
        btn.setTextColor(
            if (marked) amber
            else ink)
        btn.contentDescription = if (marked)
            "Remove bookmark" else "Bookmark this page"
    }

    /** Star tap: bookmark add (logo ke saath) / hatao. */
    private fun toggleBookmark() {
        if (tabs.isEmpty()) return
        val url = web().url.orEmpty()
        if (isHomeUrl(url) ||
                (!url.startsWith("http://", true) &&
                !url.startsWith("https://", true))) {
            toast("Open a website first, then " +
                "bookmark it")
            return
        }
        val list = loadBookmarks()
        val existing = list.firstOrNull { it.url == url }
        if (existing != null) {
            list.remove(existing)
            saveBookmarks(list)
            paintBookmarks(); paintBookmarkButton()
            toast("Bookmark removed")
            return
        }
        val title = web().title?.takeIf {
            it.isNotBlank() } ?: hostOf(url) ?: url
        val icon = hostOf(url)?.let { favicons[it] }
        list.add(0, Bookmark(url, title,
            icon?.let { faviconToB64(it) } ?: ""))
        saveBookmarks(list)
        paintBookmarks(); paintBookmarkButton()
        toast("Bookmark added")
        // Logo abhi na aaya ho to site se le aao,
        // aate hi chip par lag jayega.
        if (icon == null) fetchFavicon(url)
    }

    /**
     * Bookmark strip: upar wale bar ke bilkul neeche
     * attach — upar/neeche koi line nahi, gap nahi
     * (rn). Bookmark na hon to strip hi hide.
     */
    private fun paintBookmarks() {
        val strip = bookmarkStrip ?: return
        val row = bookmarkRow ?: return
        val list = loadBookmarks()
        row.removeAllViews()
        strip.visibility = if (list.isEmpty() ||
                !bookmarkBarShown())
            View.GONE else View.VISIBLE
        list.forEach { b ->
            val chip = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(card2, 12,
                    stroke)
                setPadding(dp(8), dp(5), dp(10), dp(5))
                layoutParams =
                    LinearLayout.LayoutParams(-2, -2)
                        .apply { rightMargin = dp(6) }
                contentDescription = "Bookmark: " + b.title
                setOnClickListener {
                    if (tabs.isEmpty()) openTab(b.url)
                    else {
                        web().loadUrl(b.url)
                        paintChrome()
                    }
                }
                setOnLongClickListener {
                    val updated = loadBookmarks()
                    updated.removeAll { it.url == b.url }
                    saveBookmarks(updated)
                    paintBookmarks()
                    paintBookmarkButton()
                    toast("Bookmark removed")
                    true
                }
            }
            val icon = faviconFromB64(b.faviconB64)
                ?: hostOf(b.url)?.let { favicons[it] }
            if (icon != null) {
                chip.addView(ImageView(activity).apply {
                    setImageBitmap(icon)
                    layoutParams =
                        LinearLayout.LayoutParams(
                            dp(18), dp(18))
                })
            } else {
                // Logo aane tak site ke naam ka pehla
                // akshar; logo aate hi chip refresh.
                chip.addView(TextView(activity).apply {
                    text = (hostOf(b.url)
                        ?.removePrefix("www.")
                        ?.firstOrNull()
                        ?.uppercaseChar()?.toString()
                        ?: "\u2605")
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(
                        teal)
                    gravity = Gravity.CENTER
                    layoutParams =
                        LinearLayout.LayoutParams(
                            dp(18), dp(18))
                })
            }
            chip.addView(TextView(activity).apply {
                text = b.title
                textSize = 12.5f
                maxLines = 1
                ellipsize = android.text.TextUtils
                    .TruncateAt.END
                maxWidth = dp(120)
                setTextColor(ink)
                layoutParams =
                    LinearLayout.LayoutParams(-2, -2)
                        .apply { leftMargin = dp(6) }
            })
            row.addView(chip)
        }
    }

    // ------------------------------------------------------ tabs
    private fun navBtn(text: String, desc: String,
                       click: () -> Unit) = Button(activity).apply {
        this.text = text; isAllCaps = false; textSize = 16f
        setTextColor(ink); contentDescription = desc
        background = rounded(card2, 12,
            stroke)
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
                .setAcceptThirdPartyCookies(view, false)
        } catch (_: Exception) {}
        applyAutofill(view)
        applyPageAppearance(view)
        view.setOnLongClickListener { startDragFrom(view) }
        view.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                v: WebView?, req: WebResourceRequest?
            ): WebResourceResponse? {
                // Built-in ad-block: jaane-maane ad
                // host ke request yahin block. Main
                // page kabhi block nahi hota.
                if (adBlockOn() &&
                        req?.isForMainFrame != true) {
                    val host = req?.url?.host.orEmpty()
                    if (isAdHost(host)) {
                        return WebResourceResponse(
                            "text/plain", "UTF-8",
                            ByteArrayInputStream(
                                ByteArray(0)))
                    }
                }
                return super.shouldInterceptRequest(
                    v, req)
            }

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

            override fun onPageStarted(
                v: WebView?, u: String?,
                favicon: Bitmap?
            ) {
                // Website khulna shuru hote hi control
                // bar aa jaye; home par wapas jaye to
                // phir hide.
                if (tabs.isNotEmpty() && v === web()) {
                    paintControlBar()
                    paintChrome()
                }
            }

            override fun onPageFinished(v: WebView?, u: String?) {
                if (tabs.isNotEmpty() && v === web())
                    paintChrome()
                paintTabs()
                if (v != null) {
                    applyPageAppearance(v)
                    applyAdBlockCosmetics(v)
                    fetchTabThemeColor(v)
                }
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

            override fun onReceivedIcon(
                v: WebView?, icon: Bitmap?
            ) {
                // Site ka logo (favicon) yaad rakho;
                // bookmark add ho to yahi logo chip par
                // dikhega. Pehle se bookmark ho aur logo
                // na ho to ab jod do.
                if (icon == null) return
                val host = hostOf(v?.url) ?: return
                favicons[host] = icon
                attachFaviconToBookmark(host, icon)
            }
        }
        view.setDownloadListener { downloadUrl, userAgent,
                contentDisposition, mimeType, _ ->
            // Browser download seedha phone ke Downloads
            // folder me (rn) — app ke andar kahin aur
            // nahi, connected device ko bhi nahi.
            if (!downloadUrl.isNullOrBlank()) {
                downloadToDownloads(downloadUrl, userAgent,
                    contentDisposition, mimeType)
            } else {
                toast("Download could not start")
            }
        }
        loadInTab(view, url)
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
        paintChrome(); paintTabs(); paintControlBar()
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
        // Plus (+) hamesha last tab ke bilkul bagal me
        // (rn): tab poori row me phailte nahi; ek tab
        // ho to plus uske turant baad, tab badhne par
        // plus aage badhta hai. Zyada tab hon to tab
        // sikudte hain taaki plus screen par dikhe.
        val screenW = activity.resources
            .displayMetrics.widthPixels
        val avail = screenW - dp(20) - dp(44) -
            dp(6) * tabs.size
        val tabW = if (tabs.isEmpty()) dp(150)
            else minOf(dp(150),
                maxOf(dp(64), avail / tabs.size))
        tabs.forEachIndexed { i, v ->
            val title = if (isHomeUrl(v.url))
                "Welcome to MyDesk Browser"
            else v.title?.takeIf { it.isNotBlank() }
                ?: hostOf(v.url)
                ?: "Welcome to MyDesk Browser"
            tabRow.addView(Button(activity).apply {
                text = title; isAllCaps = false; textSize = 12f
                maxLines = 1
                ellipsize = android.text.TextUtils
                    .TruncateAt.END
                // Adaptive Tab Color On ho aur page
                // theme-color de to active tab usi rang
                // ka; text rang roshni ke hisaab se
                // kaala/safed taaki padha jaye.
                val adaptive = if (i == active &&
                    adaptiveTabColorOn())
                    tabThemeColors[v] else null
                setTextColor(
                    if (adaptive != null) {
                        val lum = (0.299 *
                            Color.red(adaptive) + 0.587 *
                            Color.green(adaptive) + 0.114 *
                            Color.blue(adaptive)) / 255.0
                        if (lum > 0.6) Color.BLACK
                        else Color.WHITE
                    } else if (i == active) onPrimary
                    else ink)
                background = rounded(
                    adaptive ?: if (i == active)
                        teal
                    else card2, 12,
                    stroke)
                minWidth = 0; minimumWidth = 0
                setPadding(dp(10), dp(4), dp(10), dp(4))
                layoutParams = LinearLayout.LayoutParams(
                    tabW, -2).apply { rightMargin = dp(6) }
                setOnClickListener { selectTab(i) }
                setOnLongClickListener { closeTab(i); true }
            })
        }
        tabRow.addView(Button(activity).apply {
            text = "+"; isAllCaps = false; textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ink); contentDescription = "New tab"
            background = rounded(card2, 12,
                stroke)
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

    /**
     * Home / new tab page hai ya asal website? Home
     * (Google ka pehla page, khaali/about:blank) par
     * back/forward/refresh/address wala control bar
     * dikhe hi nahi (rn); website khulte hi bar aaye
     * aur kaam kare. Notch wala Home button
     * (Dashboard) isse alag hai, wo hamesha rehta hai.
     */
    private fun isHomeUrl(url: String?): Boolean {
        val clean = url.orEmpty().trim()
        if (clean.isBlank() ||
                clean.equals("about:blank", true))
            return true
        return try {
            Uri.parse(clean).host.equals(
                "mydesk.local", true)
        } catch (_: Exception) { false }
    }

    private fun paintControlBar() {
        val bar = controlBar ?: return
        val url = if (tabs.isEmpty()) null
            else web().url
        val want = if (isHomeUrl(url)) View.GONE
            else View.VISIBLE
        if (bar.visibility != want) bar.visibility = want
    }

    private fun paintChrome() {
        paintPdfButton()
        if (!::address.isInitialized || tabs.isEmpty()) return
        val url = web().url.orEmpty()
        if (!address.hasFocus()) {
            // Website khulne ke baad address bar me
            // pura full URL dikhe, short/domain-only
            // nahi (rn). Shuru se dikhe isliye cursor
            // aur scroll dono 0 par.
            if (address.text.toString() != url)
                address.setText(url)
            try { address.setSelection(0) }
            catch (_: Exception) {}
            address.scrollX = 0
        }
        paintBookmarkButton()
        paintControlBar()
        backBtn.alpha = if (web().canGoBack()) 1f else 0.4f
        fwdBtn.alpha = if (web().canGoForward()) 1f else 0.4f
        // Temp mode mein last page yaad nahi rakha jata.
        if (!isTempMode() && url.startsWith("http") &&
                !isHomeUrl(url)) {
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
            else -> searchUrl(text)
        }
        address.clearFocus()
        web().loadUrl(url)
    }

    // -------------------------------------- search engine
    // Default Google; options Google, Brave,
    // DuckDuckGo, Firefox (Safari sirf Mac par).
    // Firefox ka apna search engine nahi hota —
    // Firefox option Firefox ke default tareeke se
    // Google search kholta hai (client=firefox-b-d).
    private fun searchEngine(): String =
        Hub.prefs(activity).getString(
            "browser_search_engine", "google")
            ?.takeIf { it in listOf("google", "brave",
                "duckduckgo", "firefox") } ?: "google"

    private fun searchEngineName(id: String): String =
        when (id) {
            "brave" -> "Brave"
            "duckduckgo" -> "DuckDuckGo"
            "firefox" -> "Firefox"
            else -> "Google"
        }

    private fun searchUrl(query: String): String {
        val q = URLEncoder.encode(query, "UTF-8")
        return when (searchEngine()) {
            "brave" ->
                "https://search.brave.com/search?q=$q"
            "duckduckgo" -> "https://duckduckgo.com/?q=$q"
            "firefox" -> "https://www.google.com/" +
                "search?client=firefox-b-d&q=$q"
            else -> "https://www.google.com/search?q=$q"
        }
    }

    // Built-in ad-block (rn): phone par Chrome
    // extension (uBlock aadi) chalte hi nahi, isliye
    // ad-block app ke andar hi hai — jaane-maane ad
    // host ke request block (shouldInterceptRequest)
    // aur page par bache ad dabbe hide (neeche).
    // Ye uBlock jaisi poori filter list nahi hai:
    // kuch ads (khaas kar video / first-party) phir
    // bhi dikh sakte hain.
    // Ad block plugin switch (Plugins section) aur
    // uBlock Origin extension switch (Extensions
    // section) alag-alag hain (v1.0.9): asal ad-block
    // tabhi chalega jab dono On hon. Asal Chrome
    // uBlock Origin WebView mein chal nahi sakta —
    // ye MyDesk ka built-in ad-block engine hai jo
    // uBlock switch se chalta hai, poori uBlock
    // filter list nahi.
    private fun adBlockPluginOn(): Boolean =
        Hub.prefs(activity).getBoolean(
            "browser_adblock", true)

    private fun setAdBlockOn(on: Boolean) {
        Hub.prefs(activity).edit()
            .putBoolean("browser_adblock", on).apply()
    }

    private fun ublockOn(): Boolean =
        Hub.prefs(activity).getBoolean(
            "browser_ext_on_ublock_origin", true)

    private fun adBlockOn(): Boolean =
        adBlockPluginOn() && ublockOn()

    // Adaptive Tab Color (v1.0.9): asal Chrome
    // extension WebView mein nahi chalta, isliye
    // MyDesk khud page ke theme-color se active tab
    // ka rang badalta hai. Switch alag saved hai.
    private fun adaptiveTabColorOn(): Boolean =
        Hub.prefs(activity).getBoolean(
            "browser_ext_on_adaptive_tab_color", false)

    /** Page ka theme-color padh kar tab rang badlo. */
    private fun fetchTabThemeColor(view: WebView) {
        if (!adaptiveTabColorOn() || isHomeUrl(view.url)) {
            tabThemeColors.remove(view)
            return
        }
        val js = "(function(){var m=document" +
            ".querySelector('meta[name=\"theme-color\"]');" +
            "return m?m.getAttribute('content'):'';})()"
        try {
            view.evaluateJavascript(js) { raw ->
                val value = raw?.trim()
                    ?.removeSurrounding("\"")
                    .orEmpty()
                val parsed = try {
                    if (value.isBlank()) null
                    else Color.parseColor(value)
                } catch (_: Exception) { null }
                if (parsed != null)
                    tabThemeColors[view] = parsed
                else tabThemeColors.remove(view)
                paintTabs()
            }
        } catch (_: Exception) {}
    }

    // ------------------------- page appearance / dark mode
    /**
     * Password manager plugin: MyDesk khud password
     * store nahi karta (safe vault nahi hai, jhootha
     * daava nahi). On = phone ka autofill service
     * (user ne jo chuna ho, jaise Google Password
     * Manager) login form par fill/save offer kar
     * sakta hai. Off = browser me autofill band.
     */
    private fun applyAutofill(view: WebView) {
        try {
            view.importantForAutofill =
                if (passwordPluginOn())
                    View.IMPORTANT_FOR_AUTOFILL_AUTO
                else
                    View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        } catch (_: Exception) {}
    }

    private fun systemNight(): Boolean =
        (activity.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    /**
     * Page dark/light asal me lagao. Native raasta
     * pehle: API 29-32 forceDark, API 33+ algorithmic
     * darkening (wo sirf phone ke system dark mode me
     * lagta hai). Jahan native nahi lagega (purana
     * Android, ya browser Dark par phone Light) wahan
     * CSS invert fallback — pehle se dark site ko
     * chhodo, warna wo ulta light ho jayegi. Kuch
     * site par rang phir bhi ajeeb lag sakte hain;
     * wahan plugin Off karne ka message card par hai.
     */
    private fun applyPageAppearance(view: WebView) {
        val dark = pageDarkOn()
        view.setBackgroundColor(
            if (browserDark())
                Color.parseColor("#050B18")
            else Color.WHITE)
        try {
            when {
                Build.VERSION.SDK_INT >= 33 ->
                    view.settings
                        .setAlgorithmicDarkeningAllowed(
                            dark)
                Build.VERSION.SDK_INT >= 29 ->
                    view.settings.forceDark =
                        if (dark)
                            WebSettings.FORCE_DARK_ON
                        else
                            WebSettings.FORCE_DARK_OFF
            }
        } catch (_: Exception) {}
        // Home page khud appearance ke rang me banta
        // hai (loadInTab), us par invert nahi.
        if (isHomeUrl(view.url)) return
        val nativeWillDarken = dark &&
            ((Build.VERSION.SDK_INT in 29..32) ||
                (Build.VERSION.SDK_INT >= 33 &&
                    systemNight()))
        if (dark && !nativeWillDarken)
            injectDarkCss(view)
        else removeDarkCss(view)
    }

    private fun injectDarkCss(view: WebView) {
        val js = "(function(){var id=" +
            "'mydesk-dark-mode';var old=document" +
            ".getElementById(id);if(old)old.remove();" +
            "function lum(c){var m=/rgba?\\((\\d+)," +
            "\\s*(\\d+),\\s*(\\d+)(?:,\\s*([\\d.]+))?" +
            "\\)/.exec(c||'');if(!m)return 1;" +
            "var a=m[4]===undefined?1:parseFloat(m[4]);" +
            "if(a===0)return 1;return (0.2126*m[1]+" +
            "0.7152*m[2]+0.0722*m[3])/255;}" +
            "var bg='';try{bg=getComputedStyle(" +
            "document.body).backgroundColor;}" +
            "catch(e){}if(!bg||bg==='rgba(0, 0, 0, 0)'){" +
            "try{bg=getComputedStyle(document" +
            ".documentElement).backgroundColor;}" +
            "catch(e){}}" +
            "if(lum(bg)<0.35)return 'already-dark';" +
            "var s=document.createElement('style');" +
            "s.id=id;s.textContent='html{background:" +
            "#fff!important;filter:invert(1) " +
            "hue-rotate(180deg)!important}" +
            "img,video,canvas,picture,iframe{" +
            "filter:invert(1) hue-rotate(180deg)" +
            "!important}';" +
            "(document.head||document.documentElement)" +
            ".appendChild(s);return 'on';})()"
        try {
            view.evaluateJavascript(js, null)
        } catch (_: Exception) {}
    }

    private fun removeDarkCss(view: WebView) {
        try {
            view.evaluateJavascript(
                "(function(){var s=document" +
                    ".getElementById(" +
                    "'mydesk-dark-mode');" +
                    "if(s)s.remove();})()", null)
        } catch (_: Exception) {}
    }

    private fun isAdHost(host: String): Boolean {
        val h = host.lowercase()
        return AD_HOSTS.any { h == it ||
            h.endsWith(".$it") }
    }

    /** Page load ke baad bache hue ad dabbe hide. */
    private fun applyAdBlockCosmetics(view: WebView) {
        if (!adBlockOn() || isHomeUrl(view.url)) return
        val css = "ins.adsbygoogle," +
            "[id^='google_ads'],[id^='div-gpt-ad']," +
            "iframe[src*='doubleclick']," +
            "iframe[src*='googlesyndication']," +
            "[class*='advertisement']," +
            "[id*='advertisement']," +
            "[data-ad-slot],[data-ad-client]" +
            "{display:none!important}"
        val js = "(function(){var s=document" +
            ".createElement('style');s.textContent=" +
            JSONObject.quote(css) + ";(document.head" +
            "||document.documentElement)" +
            ".appendChild(s);})()"
        try {
            view.evaluateJavascript(js, null)
        } catch (_: Exception) {}
    }

    private fun bookmarkBarShown(): Boolean =
        Hub.prefs(activity).getBoolean(
            "browser_bookmark_bar", true)

    /** Home/new tab: Welcome to MyDesk Browser. */
    private fun loadInTab(view: WebView, url: String) {
        if (isHomeUrl(url)) {
            val dark = browserDark()
            val bgHex = if (dark) "#050B18" else "#F1F5F9"
            val inkHex = if (dark) "#F2F6FF" else "#0F172A"
            val cardHex = if (dark) "#101E36" else "#FFFFFF"
            val action = when (searchEngine()) {
                "brave" ->
                    "https://search.brave.com/search"
                "duckduckgo" -> "https://duckduckgo.com/"
                else -> "https://www.google.com/search"
            }
            val hidden = if (searchEngine() == "firefox")
                "<input type=\"hidden\" " +
                    "name=\"client\" " +
                    "value=\"firefox-b-d\">"
            else ""
            val html = "<!DOCTYPE html><html><head>" +
                "<meta charset=\"utf-8\">" +
                "<meta name=\"viewport\" content=" +
                "\"width=device-width,initial-scale=1\">" +
                "<title>Welcome to MyDesk Browser</title>" +
                "<style>body{margin:0;background:$bgHex;" +
                "color:$inkHex;font-family:sans-serif;" +
                "display:flex;flex-direction:column;" +
                "align-items:center;padding:64px 24px}" +
                "h1{font-size:26px;text-align:center}" +
                "form{display:flex;width:100%;" +
                "max-width:520px;margin-top:28px}" +
                "input[type=search]{flex:1;padding:14px;" +
                "font-size:16px;border-radius:14px 0 0 " +
                "14px;border:1px solid #2A3F5F;" +
                "background:$cardHex;color:$inkHex;" +
                "outline:none}" +
                "button{padding:14px 18px;font-size:16px;" +
                "border:0;border-radius:0 14px 14px 0;" +
                "background:#0F766E;color:#fff}</style>" +
                "</head><body>" +
                "<h1>Welcome to MyDesk Browser</h1>" +
                "<form action=\"$action\" method=\"get\">" +
                hidden +
                "<input type=\"search\" name=\"q\" " +
                "placeholder=\"Search with " +
                searchEngineName(searchEngine()) +
                "\" autocomplete=\"off\">" +
                "<button type=\"submit\">Search</button>" +
                "</form></body></html>"
            view.loadDataWithBaseURL(HOME_URL, html,
                "text/html", "UTF-8", HOME_URL)
        } else {
            view.loadUrl(url)
        }
    }

    // ----------------------- DeepSeek built-in extension
    // Ye Chrome extension nahi hai (wo WebView me chal
    // hi nahi sakta) — MyDesk ka apna built-in panel
    // hai: neeche chat.deepseek.com apne WebView me
    // khulta hai, login rn khud karta hai. Page read/
    // write sirf rn ke tap par hota hai: "Send page"
    // current tab ka title/URL/text DeepSeek ke
    // message box me dalta hai (Send rn khud dabata
    // hai, auto-submit nahi), "Insert text" rn ka
    // likha/copied text current page ke editable
    // field me dalta hai jahan mumkin ho.
    // Jo nahi ho sakta, saaf: DeepSeek khud page nahi
    // padh sakta, click/submit/browse nahi kar sakta;
    // iframe/canvas/PDF ke andar ka text, password
    // field aur kuch rich editors me insert nahi
    // hoga; Google sign-in embedded WebView me Google
    // rok sakta hai (email login try karo); file
    // upload/mic panel me kaam nahi karega.
    private fun deepSeekOn(): Boolean =
        Hub.prefs(activity).getBoolean(
            "browser_ext_on_deepseek", true)

    private fun setDeepSeekOn(on: Boolean) {
        Hub.prefs(activity).edit()
            .putBoolean("browser_ext_on_deepseek", on)
            .apply()
        if (!on) {
            // Privacy (rn): extension Off = page/data
            // bilkul nahi padhega. Panel hide ke saath
            // DeepSeek WebView bhi band + destroy, taaki
            // peeche load/network na chalta rahe.
            deepSeekPanel?.visibility = View.GONE
            deepSeekWeb?.let { web ->
                try { web.stopLoading() } catch (_: Exception) {}
                (web.parent as? ViewGroup)?.removeView(web)
                try { web.destroy() } catch (_: Exception) {}
            }
            deepSeekWeb = null
        }
        paintDeepSeekVisibility()
    }

    private fun paintDeepSeekVisibility() {
        val on = deepSeekOn()
        val panelOpen =
            deepSeekPanel?.visibility == View.VISIBLE
        deepSeekBtn?.visibility =
            if (on && !panelOpen) View.VISIBLE
            else View.GONE
        if (!on) deepSeekPanel?.visibility = View.GONE
    }

    private fun deepSeekStatus(msg: String) {
        deepSeekStatus?.text = msg
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureDeepSeekWeb(): WebView? {
        if (!deepSeekOn()) return null
        deepSeekWeb?.let { return it }
        val hostView = deepSeekWebHost ?: return null
        val view = WebView(activity)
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
                .setAcceptThirdPartyCookies(view, false)
        } catch (_: Exception) {}
        applyAutofill(view)
        applyPageAppearance(view)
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
                        .addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK))
                    true
                } catch (_: Exception) {
                    toast("No app can open this link")
                    true
                }
            }

            override fun onPageFinished(
                v: WebView?, u: String?
            ) {
                if (v != null) applyPageAppearance(v)
                deepSeekStatus(
                    "DeepSeek ready. Log in yourself " +
                        "if asked. \"Send page\" puts " +
                        "this page's title, link and " +
                        "text in the message box — " +
                        "press Send in DeepSeek " +
                        "yourself.")
            }

            override fun onReceivedError(
                v: WebView?, req: WebResourceRequest?,
                err: WebResourceError?
            ) {
                if (req?.isForMainFrame == true)
                    deepSeekStatus(
                        "DeepSeek could not load. " +
                            "Check your internet " +
                            "connection.")
            }
        }
        view.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(
                v: WebView?, p: Int
            ) {
                if (p in 1..99) deepSeekStatus(
                    "Loading DeepSeek… $p%")
            }
        }
        view.setDownloadListener { downloadUrl, userAgent,
                contentDisposition, mimeType, _ ->
            if (!downloadUrl.isNullOrBlank())
                downloadToDownloads(downloadUrl, userAgent,
                    contentDisposition, mimeType)
        }
        hostView.addView(view,
            FrameLayout.LayoutParams(-1, -1))
        deepSeekWeb = view
        deepSeekStatus("Loading DeepSeek…")
        view.loadUrl(DEEPSEEK_URL)
        return view
    }

    private fun toggleDeepSeekPanel(show: Boolean) {
        if (show && !deepSeekOn()) {
            toast("DeepSeek is Off — turn it On in " +
                "Browser settings > Extensions")
            return
        }
        deepSeekPanel?.visibility =
            if (show) View.VISIBLE else View.GONE
        if (show) ensureDeepSeekWeb()
        paintDeepSeekVisibility()
    }

    /** evaluateJavascript ka JSON-string result kholo. */
    private fun jsStringResult(raw: String?): String =
        try {
            if (raw.isNullOrBlank() || raw == "null") ""
            else JSONArray("[$raw]").optString(0)
        } catch (_: Exception) { "" }

    private fun copyToClipboard(label: String,
                                text: String) {
        try {
            val cm = activity.getSystemService(
                Context.CLIPBOARD_SERVICE)
                as ClipboardManager
            cm.setPrimaryClip(
                ClipData.newPlainText(label, text))
        } catch (_: Exception) {}
    }

    private fun clipboardText(): String = try {
        val cm = activity.getSystemService(
            Context.CLIPBOARD_SERVICE)
            as ClipboardManager
        cm.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(activity)
            ?.toString().orEmpty()
    } catch (_: Exception) { "" }

    /**
     * Page read: current tab ka title, URL aur dikhai
     * dene wala text (max 12000 akshar) DeepSeek ke
     * message box me. Auto-send nahi — rn pehle dekhe,
     * phir DeepSeek me Send dabaye. Message box na
     * mile (login page / load ho raha hai) to text
     * clipboard me copy, saaf message ke saath.
     */
    private fun sendPageToDeepSeek() {
        if (!deepSeekOn()) {
            toast("DeepSeek is Off — it will not read " +
                "this page. Turn it On in Browser " +
                "settings > Extensions")
            return
        }
        if (tabs.isEmpty() || isHomeUrl(web().url)) {
            toast("Open a website first, then tap " +
                "Send page")
            return
        }
        val ds = ensureDeepSeekWeb() ?: return
        val readJs = "(function(){var t=document.title" +
            "||'';var u=location.href||'';var b=" +
            "document.body?document.body.innerText:'';" +
            "b=(b||'').replace(/\\n{3,}/g,'\\n\\n')" +
            ".trim();if(b.length>12000)b=b.substring" +
            "(0,12000);return JSON.stringify({title:t," +
            "url:u,text:b});})()"
        web().evaluateJavascript(readJs) { raw ->
            val page = try {
                JSONObject(jsStringResult(raw))
            } catch (_: Exception) { null }
            val title = page?.optString("title")
                .orEmpty()
            val url = page?.optString("url")
                .orEmpty().ifBlank { web().url.orEmpty() }
            val text = page?.optString("text").orEmpty()
            if (text.isBlank() && title.isBlank()) {
                toast("No readable text found on " +
                    "this page")
                deepSeekStatus(
                    "No readable text found on this " +
                        "page. Text inside frames, " +
                        "canvas or PDFs cannot be read.")
                return@evaluateJavascript
            }
            val prompt = "Please read this page and " +
                "help me with it.\n\nTitle: $title\n" +
                "URL: $url\n\nPage text:\n$text"
            val writeJs = "(function(){var text=" +
                JSONObject.quote(prompt) + ";" +
                "function vis(e){if(!e)return false;" +
                "var r=e.getBoundingClientRect();" +
                "var s=getComputedStyle(e);return " +
                "r.width>0&&r.height>0&&" +
                "s.visibility!=='hidden'&&" +
                "s.display!=='none';}" +
                "var els=[].slice.call(document" +
                ".querySelectorAll('textarea," +
                "[contenteditable=\"true\"]," +
                "[role=\"textbox\"]')).filter(vis);" +
                "if(!els.length)return 'none';" +
                "var el=els[els.length-1];el.focus();" +
                "if(el.tagName==='TEXTAREA'||" +
                "el.tagName==='INPUT'){var cur=" +
                "el.value||'';var next=cur?cur+" +
                "'\\n\\n'+text:text;var proto=" +
                "el.tagName==='TEXTAREA'?window" +
                ".HTMLTextAreaElement.prototype:" +
                "window.HTMLInputElement.prototype;" +
                "var d=Object.getOwnPropertyDescriptor" +
                "(proto,'value');if(d&&d.set)" +
                "d.set.call(el,next);else " +
                "el.value=next;el.dispatchEvent(new " +
                "Event('input',{bubbles:true}));" +
                "el.dispatchEvent(new Event('change'," +
                "{bubbles:true}));return 'ok';}" +
                "var done=false;try{done=document" +
                ".execCommand('insertText',false," +
                "text);}catch(e){}if(!done){" +
                "el.textContent=(el.textContent||'')" +
                "+text;el.dispatchEvent(new Event" +
                "('input',{bubbles:true}));}" +
                "return 'ok';})()"
            ds.evaluateJavascript(writeJs) { res ->
                if (jsStringResult(res) == "ok") {
                    deepSeekStatus(
                        "Page title, link and text " +
                            "are in the DeepSeek " +
                            "message box. Check it, " +
                            "then press Send in " +
                            "DeepSeek yourself.")
                    toast("Page added to DeepSeek — " +
                        "press Send there")
                } else {
                    copyToClipboard("page-for-deepseek",
                        prompt)
                    deepSeekStatus(
                        "DeepSeek message box not " +
                            "found (log in first, or " +
                            "wait for it to load). The " +
                            "page text is copied — " +
                            "paste it into DeepSeek.")
                    toast("DeepSeek input not found — " +
                        "page text copied, paste it " +
                        "after login")
                }
            }
        }
    }

    /**
     * Page write: rn ka text current page ke focused
     * ya pehle dikhai dene wale editable field me.
     * Password field kabhi nahi; field na mile to
     * text clipboard me copy taaki rn khud paste kar
     * sake. Kuch rich editors/site isse rok sakti
     * hain — tab bhi copy wala rasta rehta hai.
     */
    private fun insertTextIntoPage(text: String) {
        if (!deepSeekOn()) {
            toast("DeepSeek is Off — nothing was " +
                "inserted into this page")
            return
        }
        if (tabs.isEmpty() || isHomeUrl(web().url)) {
            toast("Open a website first, then " +
                "insert text")
            return
        }
        val js = "(function(){var text=" +
            JSONObject.quote(text) + ";" +
            "function vis(e){if(!e)return false;" +
            "var r=e.getBoundingClientRect();" +
            "var s=getComputedStyle(e);return " +
            "r.width>0&&r.height>0&&" +
            "s.visibility!=='hidden'&&" +
            "s.display!=='none';}" +
            "function ok(e){return vis(e)&&" +
            "!e.disabled&&!e.readOnly&&" +
            "e.type!=='password';}" +
            "var sel='textarea,input:not([type])," +
            "input[type=\"text\"]," +
            "input[type=\"search\"]," +
            "input[type=\"email\"]," +
            "input[type=\"url\"]," +
            "input[type=\"tel\"]," +
            "[contenteditable=\"true\"]';" +
            "var el=null;var a=document.activeElement;" +
            "if(a&&a.matches&&a.matches(sel)&&ok(a))" +
            "el=a;if(!el){var els=[].slice.call(" +
            "document.querySelectorAll(sel))" +
            ".filter(ok);if(els.length)el=els[0];}" +
            "if(!el)return 'none';el.focus();" +
            "if(el.tagName==='TEXTAREA'||" +
            "el.tagName==='INPUT'){var cur=" +
            "el.value||'';var st=(typeof el" +
            ".selectionStart==='number')?" +
            "el.selectionStart:cur.length;" +
            "var en=(typeof el.selectionEnd===" +
            "'number')?el.selectionEnd:st;" +
            "var next=cur.substring(0,st)+text+" +
            "cur.substring(en);var proto=" +
            "el.tagName==='TEXTAREA'?window" +
            ".HTMLTextAreaElement.prototype:window" +
            ".HTMLInputElement.prototype;var d=" +
            "Object.getOwnPropertyDescriptor(proto," +
            "'value');if(d&&d.set)d.set.call(el," +
            "next);else el.value=next;try{el" +
            ".setSelectionRange(st+text.length," +
            "st+text.length);}catch(e){}" +
            "el.dispatchEvent(new Event('input'," +
            "{bubbles:true}));el.dispatchEvent(" +
            "new Event('change',{bubbles:true}));" +
            "return 'ok';}" +
            "var done=false;try{done=document" +
            ".execCommand('insertText',false,text);" +
            "}catch(e){}if(!done){el.textContent=" +
            "(el.textContent||'')+text;" +
            "el.dispatchEvent(new Event('input'," +
            "{bubbles:true}));}return 'ok';})()"
        web().evaluateJavascript(js) { res ->
            if (jsStringResult(res) == "ok") {
                toast("Text inserted into the page")
                deepSeekStatus(
                    "Text inserted into the page's " +
                        "editable field. Nothing was " +
                        "submitted — check the page " +
                        "and submit yourself if " +
                        "needed.")
            } else {
                copyToClipboard("insert-text", text)
                toast("No editable field found on " +
                    "this page — text copied, tap a " +
                    "field and paste")
                deepSeekStatus(
                    "No editable field found on " +
                        "this page (password fields " +
                        "are never filled). The text " +
                        "is copied — tap a field on " +
                        "the page and paste.")
            }
        }
    }

    private fun showInsertTextDialog() {
        val input = EditText(activity).apply {
            hint = "Type or paste text to insert " +
                "into the page"
            setHintTextColor(muted); setTextColor(ink)
            textSize = 14f
            minLines = 4; maxLines = 8
            gravity = Gravity.TOP or Gravity.START
            background = rounded(card2, 12,
                stroke)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            // DeepSeek ka jawab copy kiya ho to wahi
            // pehle se bhara mile; rn badal sakta hai.
            val clip = clipboardText()
            if (clip.isNotBlank()) setText(clip)
        }
        val wrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            addView(input)
        }
        AlertDialog.Builder(activity,
            browserDialogTheme())
            .setTitle("Insert text into page")
            .setMessage(
                "This goes into the focused or " +
                    "first editable field on the " +
                    "current page. Password fields " +
                    "are never filled, and nothing " +
                    "is submitted.")
            .setView(wrap)
            .setPositiveButton("Insert") { _, _ ->
                val text = input.text.toString()
                if (text.isBlank())
                    toast("Type some text first")
                else insertTextIntoPage(text)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------------------------------------- plugins
    // Har plugin ka asal kaam yahan hai. On/off
    // Browser settings > Plugins se, prefs mein
    // saved. Jo nahi ho sakta, naam lekar saaf
    // message — jhootha success kabhi nahi.
    private fun pluginOffToast(name: String) {
        toast("$name plugin is Off — turn it On in " +
            "Browser settings > Plugins")
    }

    /** PDF button sirf plugin On ho tab dikhe. */
    private fun paintPdfButton() {
        pdfBtn?.visibility =
            if (pdfPluginOn()) View.VISIBLE
            else View.GONE
    }

    // ---------------- password manager (autofill)
    /**
     * MyDesk khud password store nahi karta — safe
     * vault bana hi nahi hai, isliye asal password
     * kahin save nahi hota. Plugin On par phone ka
     * autofill service (jo user ne phone Settings
     * mein chuna ho) login par fill/save offer kar
     * sakta hai; Off par browser mein autofill band.
     */
    private fun showPasswordManager() {
        if (!passwordPluginOn()) {
            pluginOffToast("Password manager")
            return
        }
        val enabled = try {
            val am = activity.getSystemService(
                AutofillManager::class.java)
            am?.hasEnabledAutofillServices() == true
        } catch (_: Exception) { false }
        AlertDialog.Builder(activity,
            browserDialogTheme())
            .setTitle("Password manager")
            .setMessage(
                "MyDesk does not store your " +
                    "passwords — there is no MyDesk " +
                    "password vault, so no password " +
                    "is saved by this app.\n\n" +
                    "With this plugin On, your " +
                    "phone's autofill service (the " +
                    "one you chose in phone " +
                    "Settings, for example Google " +
                    "Password Manager) can offer to " +
                    "fill and save logins in this " +
                    "browser.\n\n" +
                    (if (enabled)
                        "An autofill service is " +
                            "currently enabled on " +
                            "this phone."
                    else
                        "No autofill service is " +
                            "enabled on this phone " +
                            "yet — choose one in " +
                            "autofill settings first.") +
                    "\n\nTemp mode deletes browser " +
                    "data, but passwords saved in " +
                    "your autofill service stay " +
                    "there.")
            .setPositiveButton(
                "Open autofill settings") { _, _ ->
                openAutofillSettings()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun openAutofillSettings() {
        try {
            activity.startActivity(Intent(
                Settings
                    .ACTION_REQUEST_SET_AUTOFILL_SERVICE)
                .setData(Uri.parse(
                    "package:" +
                        activity.packageName)))
        } catch (_: Exception) {
            AlertDialog.Builder(activity,
                browserDialogTheme())
                .setTitle("Autofill settings")
                .setMessage(
                    "Autofill settings could not " +
                        "open from here. Open phone " +
                        "Settings and search " +
                        "\"Autofill service\", then " +
                        "choose your password " +
                        "manager there.")
                .setPositiveButton("OK", null)
                .show()
        }
    }

    // ---------------- screenshot
    /**
     * Dikhai dene wale page ka PNG screenshot
     * Pictures/MyDesk Browser mein. Poora lamba
     * page nahi — sirf visible hissa; video /
     * protected content kaala aa sakta hai.
     */
    private fun saveScreenshot() {
        if (!screenshotPluginOn()) {
            pluginOffToast("Screenshot")
            return
        }
        if (tabs.isEmpty()) {
            toast("Open a page first, then take " +
                "a screenshot")
            return
        }
        val view = web()
        if (view.width <= 0 || view.height <= 0) {
            toast("Screenshot failed: page is " +
                "not on screen yet")
            return
        }
        val bitmap = try {
            Bitmap.createBitmap(view.width,
                view.height, Bitmap.Config.ARGB_8888)
                .also { view.draw(Canvas(it)) }
        } catch (e: Exception) {
            toast("Screenshot failed: " +
                (e.message ?: "could not capture"))
            return
        }
        val stamp = SimpleDateFormat(
            "yyyyMMdd-HHmmss", Locale.US)
            .format(Date())
        val host = (hostOf(view.url) ?: "page")
            .replace(Regex("[^A-Za-z0-9.-]"), "_")
        val name = "screenshot-$host-$stamp.png"
        setSendStatus("Saving screenshot…",
            indeterminate = true)
        thread {
            var uri: Uri? = null
            val ok = try {
                if (Build.VERSION.SDK_INT >= 29) {
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media
                            .DISPLAY_NAME, name)
                        put(MediaStore.Images.Media
                            .MIME_TYPE, "image/png")
                        put(MediaStore.Images.Media
                            .RELATIVE_PATH,
                            Environment
                                .DIRECTORY_PICTURES +
                                "/MyDesk Browser")
                        put(MediaStore.Images.Media
                            .IS_PENDING, 1)
                    }
                    val resolver =
                        activity.contentResolver
                    uri = resolver.insert(
                        MediaStore.Images.Media
                            .EXTERNAL_CONTENT_URI, values)
                        ?: throw Exception(
                            "Pictures folder not " +
                                "available")
                    resolver.openOutputStream(uri!!)
                        ?.use { out ->
                            if (!bitmap.compress(
                                    Bitmap.CompressFormat
                                        .PNG, 100, out))
                                throw Exception(
                                    "PNG could not " +
                                        "be written")
                        } ?: throw Exception(
                            "Screenshot file could " +
                                "not be opened")
                    values.clear()
                    values.put(MediaStore.Images.Media
                        .IS_PENDING, 0)
                    resolver.update(uri!!, values,
                        null, null)
                } else {
                    @Suppress("DEPRECATION")
                    val dir = File(
                        Environment
                            .getExternalStoragePublicDirectory(
                                Environment
                                    .DIRECTORY_PICTURES),
                        "MyDesk Browser")
                    dir.mkdirs()
                    File(dir, name).outputStream()
                        .use { out ->
                            if (!bitmap.compress(
                                    Bitmap.CompressFormat
                                        .PNG, 100, out))
                                throw Exception(
                                    "PNG could not " +
                                        "be written")
                        }
                }
                true
            } catch (e: Exception) {
                uri?.let {
                    try {
                        activity.contentResolver
                            .delete(it, null, null)
                    } catch (_: Exception) {}
                }
                activity.runOnUiThread {
                    setSendStatus(
                        "Screenshot failed: " +
                            (e.message ?: name),
                        percent = 0, hideAfter = true)
                    toast("Screenshot failed: " +
                        (e.message ?: name))
                }
                false
            } finally {
                try { bitmap.recycle() }
                catch (_: Exception) {}
            }
            if (ok) activity.runOnUiThread {
                setSendStatus(
                    "Screenshot saved to Pictures/" +
                        "MyDesk Browser: $name ✓",
                    percent = 100, hideAfter = true)
                toast("Screenshot saved: $name")
            }
        }
    }

    // ---------------- translate
    private val translateLanguages = listOf(
        "hi" to "Hindi", "en" to "English",
        "ur" to "Urdu", "bn" to "Bengali",
        "mr" to "Marathi", "gu" to "Gujarati",
        "pa" to "Punjabi", "ta" to "Tamil",
        "te" to "Telugu", "kn" to "Kannada",
        "ml" to "Malayalam")

    private fun translateLang(): String =
        Hub.prefs(activity).getString(
            "browser_translate_lang", "hi")
            ?.takeIf { code ->
                translateLanguages.any {
                    it.first == code } } ?: "hi"

    private fun translateLangName(): String =
        translateLanguages.firstOrNull {
            it.first == translateLang() }?.second
            ?: "Hindi"

    private fun chooseTranslateLanguage(
        after: () -> Unit
    ) {
        AlertDialog.Builder(activity,
            browserDialogTheme())
            .setTitle("Translate to")
            .setSingleChoiceItems(
                translateLanguages.map { it.second }
                    .toTypedArray(),
                translateLanguages.indexOfFirst {
                    it.first == translateLang() }
            ) { d, which ->
                Hub.prefs(activity).edit().putString(
                    "browser_translate_lang",
                    translateLanguages[which].first)
                    .apply()
                d.dismiss()
                after()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * Page text ka translate Google Translate mein
     * naye tab par. Pehle 2,500 akshar hi jaate
     * hain (URL ki seema), layout/link/photo
     * translate nahi hote, aur text Google ko
     * jaata hai — card par saaf likha hai.
     */
    private fun translateText(text: String) {
        if (!translatePluginOn()) {
            pluginOffToast("Translate")
            return
        }
        val clean = text.trim()
        if (clean.isBlank()) {
            toast("No text found to translate")
            return
        }
        val part = clean.take(2500)
        val url = "https://translate.google.com/" +
            "?sl=auto&tl=" + translateLang() +
            "&text=" +
            URLEncoder.encode(part, "UTF-8") +
            "&op=translate"
        if (tabs.size >= 5) web().loadUrl(url)
        else openTab(url)
        if (clean.length > part.length) {
            setSendStatus(
                "Translating the first 2,500 " +
                    "characters to " +
                    translateLangName() +
                    " — the rest of the page " +
                    "text was not sent.",
                hideAfter = true)
            toast("Long page: first 2,500 " +
                "characters sent to translate")
        } else {
            toast("Translating to " +
                translateLangName() + "…")
        }
    }

    private fun translatePage() {
        if (!translatePluginOn()) {
            pluginOffToast("Translate")
            return
        }
        if (tabs.isEmpty() || isHomeUrl(web().url)) {
            toast("Open a website first, then " +
                "translate its text")
            return
        }
        web().evaluateJavascript(
            "(function(){return document.body?" +
                "document.body.innerText:'';})()") { raw ->
            val text = jsStringResult(raw)
            if (text.isBlank()) toast(
                "No readable text found on this " +
                    "page to translate")
            else translateText(text)
        }
    }

    // ---------------- video download
    private fun videoMime(url: String): String =
        when (url.substringBefore('?')
            .substringBefore('#')
            .substringAfterLast('.', "")
            .lowercase()) {
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "3gp" -> "video/3gpp"
            else -> "video/mp4"
        }

    /**
     * Page par direct video file (.mp4/.webm/.mov
     * aadi) dhoondho; mile to chuna hua Downloads
     * mein. Streaming player (blob/HLS/DASH,
     * YouTube/Netflix jaisa) aur DRM video file
     * bankar download nahi ho sakta — saaf message,
     * playlist file ko video kehkar nahi bhejte.
     */
    private fun findVideos() {
        if (!videoPluginOn()) {
            pluginOffToast("Video download")
            return
        }
        if (tabs.isEmpty() || isHomeUrl(web().url)) {
            toast("Open a website first, then " +
                "look for a video")
            return
        }
        val js = "(function(){var urls=[],blob=0," +
            "stream=0;function add(u){if(!u)return;" +
            "u=(''+u).trim();if(!u)return;" +
            "if(u.indexOf('blob:')===0){blob++;" +
            "return;}" +
            "if(/\\.(m3u8|mpd)(\\?|#|\$)/i.test(u)){" +
            "stream++;return;}" +
            "if(!/\\.(mp4|webm|mov|m4v|mkv|3gp)" +
            "(\\?|#|\$)/i.test(u))return;" +
            "try{u=new URL(u,location.href).href;}" +
            "catch(e){}" +
            "if(urls.indexOf(u)<0)urls.push(u);}" +
            "var vs=document.querySelectorAll('video');" +
            "for(var i=0;i<vs.length;i++){" +
            "add(vs[i].currentSrc);add(vs[i].src);" +
            "var ss=vs[i].querySelectorAll('source');" +
            "for(var j=0;j<ss.length;j++)" +
            "add(ss[j].src);}" +
            "var as=document.querySelectorAll(" +
            "'a[href]');" +
            "for(var k=0;k<as.length;k++)add(as[k].href);" +
            "add(location.href);" +
            "return JSON.stringify({urls:" +
            "urls.slice(0,20),blob:blob," +
            "stream:stream});})()"
        web().evaluateJavascript(js) { raw ->
            val found = try {
                JSONObject(jsStringResult(raw))
            } catch (_: Exception) { null }
            val arr = found?.optJSONArray("urls")
            val urls = mutableListOf<String>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val u = arr.optString(i)
                    if (u.startsWith("http://", true) ||
                            u.startsWith("https://",
                                true))
                        urls.add(u)
                }
            }
            if (urls.isEmpty()) {
                val blob = found?.optInt("blob") ?: 0
                val stream =
                    found?.optInt("stream") ?: 0
                val why = if (blob > 0 || stream > 0)
                    "\n\nThis page plays video as a " +
                        "stream (blob/HLS/DASH, like " +
                        "YouTube or Netflix-style " +
                        "players). Streaming and DRM " +
                        "video cannot be downloaded " +
                        "as a file here."
                else ""
                AlertDialog.Builder(activity,
                    browserDialogTheme())
                    .setTitle("Video download")
                    .setMessage(
                        "No direct video file " +
                            "(.mp4, .webm, .mov…) " +
                            "was found on this " +
                            "page." + why)
                    .setPositiveButton("OK", null)
                    .show()
                return@evaluateJavascript
            }
            val labels = urls.map { u ->
                fileNameFor(u, videoMime(u), null) +
                    " — " + (hostOf(u) ?: "")
            }.toTypedArray()
            AlertDialog.Builder(activity,
                browserDialogTheme())
                .setTitle("Download video to " +
                    "Downloads")
                .setItems(labels) { _, which ->
                    val u = urls[which]
                    downloadToDownloads(u,
                        web().settings.userAgentString,
                        null, videoMime(u))
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    // ---------------- PDF: ek tap me Downloads
    private fun pdfFileName(view: WebView): String {
        val base = (view.title?.takeIf {
                it.isNotBlank() }
            ?: hostOf(view.url) ?: "page")
            .replace(Regex("[\\\\/:*?\"<>|]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim().take(60).ifBlank { "page" }
        val stamp = SimpleDateFormat(
            "yyyyMMdd-HHmmss", Locale.US)
            .format(Date())
        return "$base - $stamp.pdf"
    }

    private fun pdfAttributes(): PrintAttributes =
        PrintAttributes.Builder()
            .setMediaSize(
                PrintAttributes.MediaSize.ISO_A4)
            .setResolution(PrintAttributes.Resolution(
                "mydesk-pdf", "MyDesk PDF", 300, 300))
            .setMinMargins(
                PrintAttributes.Margins.NO_MARGINS)
            .build()

    /**
     * Ek tap PDF (rn): control bar ka PDF button
     * current page ko seedha phone ke Downloads
     * mein PDF bankar save karta hai — Chrome ya
     * print screen beech mein nahi. Success /
     * failure browser ke andar hi dikhta hai.
     *
     * WebView ka print adapter seedha nahi chal
     * sakta: uske Layout/Write result callbacks ke
     * constructor android.print package ke andar
     * band (package-private) hain, app unhe bana
     * hi nahi sakti — compile hi fail hota hai.
     * Isliye page PdfDocument par khud render hota
     * hai: WebView ko kuch der poori page-height
     * par layout karke har A4 page par draw, phir
     * purani size/scroll wapas. Print screen wala
     * rasta printPage() mein alag hai.
     */
    private fun savePageAsPdf() {
        if (!pdfPluginOn()) {
            pluginOffToast("PDF")
            return
        }
        if (tabs.isEmpty()) {
            toast("Open a page first, then save " +
                "it as PDF")
            return
        }
        if (pdfSaving) {
            toast("Wait — PDF is already saving")
            return
        }
        val view = web()
        val name = pdfFileName(view)
        pdfSaving = true
        setSendStatus(
            "Saving page as PDF to Downloads… " +
                name, indeterminate = true)
        // Status pehle dikhe, phir render. WebView
        // draw UI thread par hi hota hai.
        view.post { renderPagePdf(view, name) }
    }

    private fun renderPagePdf(
        view: WebView, name: String
    ) {
        var uri: Uri? = null
        var file: File? = null
        val doc = PdfDocument()
        fun cleanup() {
            uri?.let {
                try {
                    activity.contentResolver
                        .delete(it, null, null)
                } catch (_: Exception) {}
            }
            try { file?.delete() } catch (_: Exception) {}
        }
        val origW = view.width
        val origH = view.height
        val origScrollX = view.scrollX
        val origScrollY = view.scrollY
        val origLayer = view.layerType
        try {
            if (origW <= 0 || origH <= 0)
                throw Exception(
                    "Page is not ready yet")
            // A4 page, points mein (72 dpi).
            val pageW = 595
            val pageH = 842
            val scale = pageW.toFloat() / origW
            val contentH = Math.ceil(
                view.contentHeight * view.scale
                    .toDouble()).toInt()
                .coerceAtLeast(origH)
            val pageContentH =
                (pageH / scale).toInt()
                    .coerceAtLeast(1)
            // Bahut lambi page par bhi phone atke
            // nahi: 100 page tak render.
            val pages = ((contentH +
                pageContentH - 1) / pageContentH)
                .coerceIn(1, 100)
            val renderH = minOf(
                contentH, pageContentH * pages)
            view.setLayerType(
                View.LAYER_TYPE_SOFTWARE, null)
            view.measure(
                View.MeasureSpec.makeMeasureSpec(
                    origW,
                    View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(
                    renderH,
                    View.MeasureSpec.EXACTLY))
            view.layout(view.left, view.top,
                view.left + origW,
                view.top + renderH)
            view.scrollTo(0, 0)
            for (pg in 0 until pages) {
                val info = PdfDocument.PageInfo
                    .Builder(pageW, pageH, pg)
                    .create()
                val page = doc.startPage(info)
                val canvas = page.canvas
                canvas.drawColor(Color.WHITE)
                canvas.scale(scale, scale)
                canvas.translate(0f,
                    -(pg * pageContentH).toFloat())
                view.draw(canvas)
                doc.finishPage(page)
            }
            val out = if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads
                        .DISPLAY_NAME, name)
                    put(MediaStore.Downloads
                        .MIME_TYPE, "application/pdf")
                    put(MediaStore.Downloads
                        .IS_PENDING, 1)
                }
                val resolver = activity.contentResolver
                uri = resolver.insert(
                    MediaStore.Downloads
                        .EXTERNAL_CONTENT_URI, values)
                    ?: throw Exception(
                        "Downloads folder not " +
                            "available")
                resolver.openOutputStream(uri!!)
                    ?: throw Exception(
                        "PDF file could not be " +
                            "opened in Downloads")
            } else {
                @Suppress("DEPRECATION")
                val dir = Environment
                    .getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS)
                dir.mkdirs()
                file = File(dir, name)
                FileOutputStream(file)
            }
            out.use { doc.writeTo(it) }
            uri?.let {
                try {
                    val values = ContentValues()
                    values.put(
                        MediaStore.Downloads
                            .IS_PENDING, 0)
                    activity.contentResolver
                        .update(it, values,
                            null, null)
                } catch (_: Exception) {}
            }
            finishPdf(true, name, null)
        } catch (e: Exception) {
            cleanup()
            finishPdf(false, name, e.message)
        } finally {
            try { doc.close() } catch (_: Exception) {}
            // Purani size, scroll aur layer wapas —
            // page jaisi thi waisi dikhe.
            try {
                view.setLayerType(origLayer, null)
                if (origW > 0 && origH > 0) {
                    view.measure(
                        View.MeasureSpec
                            .makeMeasureSpec(
                                origW,
                                View.MeasureSpec
                                    .EXACTLY),
                        View.MeasureSpec
                            .makeMeasureSpec(
                                origH,
                                View.MeasureSpec
                                    .EXACTLY))
                    view.layout(view.left, view.top,
                        view.left + origW,
                        view.top + origH)
                    view.scrollTo(
                        origScrollX, origScrollY)
                }
                view.requestLayout()
            } catch (_: Exception) {}
        }
    }

    private fun finishPdf(
        ok: Boolean, name: String, error: String?
    ) {
        pdfSaving = false
        activity.runOnUiThread {
            if (ok) {
                setSendStatus(
                    "PDF saved to Downloads: " +
                        "$name ✓",
                    percent = 100, hideAfter = true)
                toast("PDF saved to Downloads: $name")
            } else {
                val why = error?.takeIf {
                    it.isNotBlank() } ?: "failed"
                setSendStatus(
                    "PDF could not be saved to " +
                        "Downloads: $why",
                    percent = 0, hideAfter = true)
                toast("PDF save failed: $why")
            }
        }
    }

    /** Print alag hai: Android print screen khule. */
    private fun printPage() {
        if (!pdfPluginOn()) {
            pluginOffToast("PDF")
            return
        }
        if (tabs.isEmpty()) {
            toast("Open a page first, then print")
            return
        }
        try {
            val view = web()
            val name = pdfFileName(view)
                .removeSuffix(".pdf")
            val pm = activity.getSystemService(
                Context.PRINT_SERVICE) as PrintManager
            pm.print(name,
                view.createPrintDocumentAdapter(name),
                pdfAttributes())
        } catch (e: Exception) {
            toast("Print could not start: " +
                (e.message ?: "failed"))
        }
    }

    // ----------------------------------- browser settings
    private var settingsDialog: AlertDialog? = null

    private fun showBrowserSettings() {
        settingsDialog?.dismiss()
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        fun row(label: String, value: String,
                click: () -> Unit) {
            col.addView(Button(activity).apply {
                text = "$label\n$value"
                isAllCaps = false; textSize = 14f
                gravity = Gravity.START or
                    Gravity.CENTER_VERTICAL
                setTextColor(ink)
                background = rounded(card2, 12,
                    stroke)
                setPadding(dp(14), dp(10), dp(14),
                    dp(10))
                layoutParams =
                    LinearLayout.LayoutParams(-1, -2)
                        .apply { topMargin = dp(8) }
                setOnClickListener { click() }
            })
        }
        fun heading(text: String) {
            col.addView(TextView(activity).apply {
                this.text = text; textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ink)
                layoutParams =
                    LinearLayout.LayoutParams(-1, -2)
                        .apply { topMargin = dp(16) }
            })
        }
        row("Browser appearance",
            appearanceLabel() +
                " — tap to change") {
            val ids = listOf("app", "dark", "light")
            val labels = listOf(
                "Follow app (now " +
                    (if (AppTheme.isDark(activity))
                        "Dark" else "Light") + ")",
                "Dark", "Light")
            AlertDialog.Builder(activity,
                browserDialogTheme())
                .setTitle("Browser appearance")
                .setSingleChoiceItems(
                    labels.toTypedArray(),
                    ids.indexOf(browserAppearance())
                ) { d, which ->
                    d.dismiss()
                    setBrowserAppearance(ids[which])
                    showBrowserSettings()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        row("Search engine",
            searchEngineName(searchEngine()) +
                " — tap to change") {
            val ids = listOf("google", "brave",
                "duckduckgo", "firefox")
            AlertDialog.Builder(activity,
                browserDialogTheme())
                .setTitle("Search engine")
                .setSingleChoiceItems(
                    ids.map { searchEngineName(it) }
                        .toTypedArray(),
                    ids.indexOf(searchEngine())
                ) { d, which ->
                    Hub.prefs(activity).edit().putString(
                        "browser_search_engine",
                        ids[which]).apply()
                    d.dismiss()
                    // Home khula ho to search box naya
                    // engine use kare.
                    if (tabs.isNotEmpty() &&
                            isHomeUrl(web().url))
                        loadInTab(web(), HOME_URL)
                    showBrowserSettings()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        // Temp/Save yahan duplicate nahi (rn): ek hi
        // chhota switch notch ke right hai, active
        // mode green (paintModeSwitch).
        row("Bookmark bar",
            (if (bookmarkBarShown()) "Shown"
            else "Hidden") + " — tap to switch") {
            Hub.prefs(activity).edit().putBoolean(
                "browser_bookmark_bar",
                !bookmarkBarShown()).apply()
            paintBookmarks()
            showBrowserSettings()
        }
        row("History", "Clear browsing history") {
            tabs.forEach {
                try { it.clearHistory() }
                catch (_: Exception) {}
            }
            Hub.prefs(activity).edit()
                .remove("browser_last_url").apply()
            toast("History cleared")
            showBrowserSettings()
        }
        row("Downloads folder",
            "Phone Downloads folder — tap to open") {
            openDownloadsFolder()
        }
        heading("Plugins")
        col.addView(TextView(activity).apply {
            text = "Built into MyDesk Browser — " +
                "these really work here. Each " +
                "plugin can be turned On or Off; " +
                "your choice is saved."
            textSize = 12.5f
            setTextColor(muted)
            layoutParams =
                LinearLayout.LayoutParams(-1, -2)
                    .apply { topMargin = dp(4) }
        })
        fun pluginCard(
            name: String, desc: String,
            isOn: () -> Boolean,
            setOn: (Boolean) -> Unit,
            onStatus: String, offStatus: String,
            actionLabel: String? = null,
            action: (() -> Unit)? = null,
            secondLabel: String? = null,
            secondAction: (() -> Unit)? = null,
            secondNeedsOn: Boolean = true
        ) {
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(card2, 12, stroke)
                setPadding(dp(14), dp(10), dp(14),
                    dp(10))
                layoutParams =
                    LinearLayout.LayoutParams(-1, -2)
                        .apply { topMargin = dp(8) }
            }
            val status = TextView(activity).apply {
                textSize = 12.5f
                setTextColor(muted)
                layoutParams =
                    LinearLayout.LayoutParams(-1, -2)
                        .apply { topMargin = dp(4) }
            }
            fun paintStatus(on: Boolean) {
                status.text =
                    if (on) onStatus else offStatus
            }
            val top = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams =
                    LinearLayout.LayoutParams(-1, -2)
            }
            top.addView(TextView(activity).apply {
                text = name; textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ink)
                layoutParams = LinearLayout.LayoutParams(
                    0, -2, 1f)
            })
            top.addView(Switch(activity).apply {
                contentDescription = "$name plugin " +
                    "on or off"
                isChecked = isOn()
                paintStatus(isChecked)
                setOnCheckedChangeListener { _, on ->
                    setOn(on)
                    paintStatus(on)
                }
            })
            card.addView(top)
            card.addView(TextView(activity).apply {
                text = desc; textSize = 12.5f
                setTextColor(muted)
                layoutParams =
                    LinearLayout.LayoutParams(-1, -2)
                        .apply { topMargin = dp(2) }
            })
            card.addView(status)
            fun actionButton(
                label: String, needsOn: Boolean,
                run: () -> Unit
            ) {
                card.addView(Button(activity).apply {
                    text = label
                    isAllCaps = false; textSize = 13f
                    setTextColor(ink)
                    background = rounded(bg, 10, stroke)
                    layoutParams =
                        LinearLayout.LayoutParams(-1, -2)
                            .apply { topMargin = dp(8) }
                    setOnClickListener {
                        if (needsOn && !isOn()) {
                            toast("$name plugin is " +
                                "Off — turn it On " +
                                "above first")
                        } else {
                            settingsDialog?.dismiss()
                            run()
                        }
                    }
                })
            }
            if (actionLabel != null && action != null)
                actionButton(actionLabel, true, action)
            if (secondLabel != null &&
                    secondAction != null)
                actionButton(secondLabel,
                    secondNeedsOn, secondAction)
            col.addView(card)
        }
        pluginCard("Ad block",
            "Built into MyDesk Browser (Chrome " +
                "ad-block extensions cannot run " +
                "on the phone). Blocks known ad " +
                "hosts and hides leftover ad " +
                "boxes; some ads, especially " +
                "video and first-party ads, may " +
                "still show.",
            isOn = { adBlockPluginOn() },
            setOn = { setAdBlockOn(it) },
            onStatus = "On — reload the page to " +
                "apply it to a page that is " +
                "already open. The uBlock Origin " +
                "switch under Extensions must also " +
                "be On.",
            offStatus = "Off — ads are not " +
                "blocked. Reload the page to " +
                "apply.")
        pluginCard("Password manager",
            "MyDesk does not store your " +
                "passwords — there is no MyDesk " +
                "password vault. On lets your " +
                "phone's autofill service (for " +
                "example Google Password " +
                "Manager, if you set it) offer " +
                "to fill and save logins in " +
                "this browser. Off blocks " +
                "autofill in this browser.",
            isOn = { passwordPluginOn() },
            setOn = { on ->
                setPluginOn("password_manager", on)
                tabs.forEach { applyAutofill(it) }
                deepSeekWeb?.let { applyAutofill(it) }
            },
            onStatus = "On — autofill can offer " +
                "to fill/save logins here.",
            offStatus = "Off — autofill is " +
                "blocked in this browser.",
            actionLabel = "Password manager / " +
                "autofill settings",
            action = { showPasswordManager() })
        pluginCard("Dark mode",
            "Darkens web pages when Browser " +
                "appearance is Dark, or Follow " +
                "app with the app in Dark. If " +
                "appearance is Light, pages " +
                "stay light. Sites that are " +
                "already dark are left as they " +
                "are where possible; some sites " +
                "may still look wrong — turn " +
                "this Off for those pages.",
            isOn = { darkModePluginOn() },
            setOn = { on ->
                setPluginOn("dark_mode", on)
                tabs.forEach {
                    applyPageAppearance(it) }
                deepSeekWeb?.let {
                    applyPageAppearance(it) }
            },
            onStatus = "On — pages follow the " +
                "browser appearance above.",
            offStatus = "Off — pages render as " +
                "the site made them, even in " +
                "Dark appearance.")
        pluginCard("Video download",
            "Finds direct video files (.mp4, " +
                ".webm, .mov…) linked or " +
                "playing on the page and " +
                "downloads the one you choose " +
                "to Downloads. Streaming " +
                "players (YouTube, Netflix-style, " +
                "blob/HLS/DASH) and DRM video " +
                "cannot be downloaded here.",
            isOn = { videoPluginOn() },
            setOn = { setPluginOn("video_download", it) },
            onStatus = "On — tap below on a page " +
                "with a video.",
            offStatus = "Off — video download " +
                "is disabled.",
            actionLabel = "Find video on this page",
            action = { findVideos() })
        pluginCard("Screenshot",
            "Saves a PNG of the visible part " +
                "of the page to Pictures/MyDesk " +
                "Browser. The full long page is " +
                "not captured, and video or " +
                "protected content may appear " +
                "black.",
            isOn = { screenshotPluginOn() },
            setOn = { setPluginOn("screenshot", it) },
            onStatus = "On — tap below to capture " +
                "the visible page.",
            offStatus = "Off — screenshot is " +
                "disabled.",
            actionLabel = "Screenshot this page",
            action = { saveScreenshot() })
        pluginCard("Translate",
            "Translates page text with Google " +
                "Translate in a new tab — first " +
                "2,500 characters; layout, " +
                "links and images are not " +
                "translated, and the text is " +
                "sent to Google Translate. You " +
                "can also select text on a page " +
                "and tap Translate.",
            isOn = { translatePluginOn() },
            setOn = { setPluginOn("translate", it) },
            onStatus = "On — translating to " +
                translateLangName() + ".",
            offStatus = "Off — translate is " +
                "disabled.",
            actionLabel = "Translate page text",
            action = { translatePage() },
            secondLabel = "Language: " +
                translateLangName() + " — change",
            secondAction = {
                chooseTranslateLanguage {
                    showBrowserSettings()
                }
            },
            secondNeedsOn = false)
        pluginCard("PDF",
            "The PDF button in the browser " +
                "bar saves the current page as " +
                "a PDF in Downloads in one tap " +
                "— no Chrome, no print screen. " +
                "Success or failure shows in " +
                "the browser. Print below opens " +
                "Android's print screen " +
                "instead. Video/canvas parts " +
                "may be blank in the PDF.",
            isOn = { pdfPluginOn() },
            setOn = { on ->
                setPluginOn("pdf", on)
                paintPdfButton()
            },
            onStatus = "On — PDF button shows " +
                "in the browser bar.",
            offStatus = "Off — PDF button is " +
                "hidden and PDF save is " +
                "disabled.",
            actionLabel = "Save page as PDF to " +
                "Downloads",
            action = { savePageAsPdf() },
            secondLabel = "Print…",
            secondAction = { printPage() })
        heading("Extensions")
        col.addView(TextView(activity).apply {
            text = "DeepSeek, uBlock Origin and " +
                "Adaptive Tab Color below are " +
                "MyDesk's own built-in versions and " +
                "really work here, each with its own " +
                "On/Off switch. The other Chrome " +
                "extensions cannot run in Android " +
                "WebView, so they are not active in " +
                "MyDesk Browser — even when a switch " +
                "is On; On/Off only saves your " +
                "choice. Where a Download button is " +
                "shown, it opens the extension's " +
                "Chrome Web Store page (for use in " +
                "desktop Chrome)."
            textSize = 12.5f
            setTextColor(muted)
            layoutParams =
                LinearLayout.LayoutParams(-1, -2)
                    .apply { topMargin = dp(4) }
        })
        // DeepSeek: MyDesk ka apna built-in
        // extension (asal me chalta hai). On/Off
        // saved rehta hai; Off par browser me
        // DeepSeek button/panel hide.
        fun deepSeekCard() {
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(card2, 12,
                    stroke)
                setPadding(dp(14), dp(10), dp(14),
                    dp(10))
                layoutParams =
                    LinearLayout.LayoutParams(-1, -2)
                        .apply { topMargin = dp(8) }
            }
            val status = TextView(activity).apply {
                textSize = 12.5f
                setTextColor(muted)
                layoutParams =
                    LinearLayout.LayoutParams(-1, -2)
                        .apply { topMargin = dp(4) }
            }
            fun paintStatus(on: Boolean) {
                status.text = if (on)
                    "On — the DeepSeek button shows " +
                        "in the browser; tap it to " +
                        "open the bottom panel."
                else
                    "Off — DeepSeek button and " +
                        "panel are hidden in the " +
                        "browser."
            }
            val top = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams =
                    LinearLayout.LayoutParams(-1, -2)
            }
            top.addView(TextView(activity).apply {
                text = "DeepSeek (built-in)"
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ink)
                layoutParams = LinearLayout.LayoutParams(
                    0, -2, 1f)
            })
            top.addView(Switch(activity).apply {
                contentDescription =
                    "DeepSeek built-in extension " +
                        "on or off"
                isChecked = deepSeekOn()
                paintStatus(isChecked)
                setOnCheckedChangeListener { _, on ->
                    setDeepSeekOn(on)
                    paintStatus(on)
                }
            })
            card.addView(top)
            card.addView(TextView(activity).apply {
                text = "Opens chat.deepseek.com in " +
                    "a bottom panel inside the " +
                    "browser. It works only on the " +
                    "full-screen Browser — nowhere " +
                    "else in the app. Log in " +
                    "yourself. " +
                    "\"Send page\" puts the current " +
                    "page's title, link and text " +
                    "into DeepSeek's message box " +
                    "(you press Send). \"Insert " +
                    "text\" puts your text into " +
                    "the page's editable field " +
                    "where possible. DeepSeek " +
                    "cannot read pages, click or " +
                    "submit on its own; text " +
                    "inside frames, canvas or " +
                    "PDFs cannot be read, password " +
                    "fields are never filled, and " +
                    "Google sign-in may be blocked " +
                    "in this panel — use email " +
                    "login if that happens."
                textSize = 12.5f
                setTextColor(muted)
                layoutParams =
                    LinearLayout.LayoutParams(-1, -2)
                        .apply { topMargin = dp(2) }
            })
            card.addView(status)
            col.addView(card)
        }
        deepSeekCard()
        // By default extensions (rn): AI me sirf
        // ChatGPT (OpenAI) aur Claude in Chrome
        // (Anthropic). Claude paid plan ki wajah
        // se by default download nahi hota (rn
        // mana) — uska download button hi nahi,
        // sirf note aur Off. Baaki har ek par
        // on/off switch hai, par sach saaf dikhta
        // hai: WebView me Chrome extension chal
        // nahi sakta, on par bhi data read/write
        // asal me nahi hoga — jhootha "active"
        // kabhi nahi dikhaya jata.
        fun extensionCard(id: String, name: String,
                note: String, storeUrl: String?,
                canTurnOn: Boolean = true,
                offStatus: String? = null,
                defaultOn: Boolean = false,
                builtIn: Boolean = false,
                onStatus: String? = null,
                onToggle: ((Boolean) -> Unit)? = null) {
            val prefKey = "browser_ext_on_$id"
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(card2, 12,
                    stroke)
                setPadding(dp(14), dp(10), dp(14),
                    dp(10))
                layoutParams =
                    LinearLayout.LayoutParams(-1, -2)
                        .apply { topMargin = dp(8) }
            }
            val status = TextView(activity).apply {
                textSize = 12.5f
                setTextColor(muted)
                layoutParams =
                    LinearLayout.LayoutParams(-1, -2)
                        .apply { topMargin = dp(4) }
            }
            fun paintStatus(on: Boolean) {
                status.text = if (on)
                    onStatus ?: (
                        "Saved as On — but NOT active: " +
                            "Chrome extensions cannot " +
                            "run in Android WebView, so " +
                            "this extension will not " +
                            "read or write page data in " +
                            "MyDesk Browser.")
                else offStatus ?: (
                    "Off — not active in MyDesk " +
                        "Browser (Chrome extensions " +
                        "cannot run in Android " +
                        "WebView).")
            }
            val top = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams =
                    LinearLayout.LayoutParams(-1, -2)
            }
            top.addView(TextView(activity).apply {
                text = name; textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ink)
                layoutParams = LinearLayout.LayoutParams(
                    0, -2, 1f)
            })
            top.addView(Switch(activity).apply {
                contentDescription = "$name on or off"
                // canTurnOn=false (Claude): switch
                // hamesha Off aur band — purani saved
                // On choice bhi saaf kar do.
                if (!canTurnOn) Hub.prefs(activity)
                    .edit().putBoolean(prefKey, false)
                    .apply()
                isChecked = canTurnOn &&
                    Hub.prefs(activity)
                        .getBoolean(prefKey, defaultOn)
                isEnabled = canTurnOn
                paintStatus(isChecked)
                setOnCheckedChangeListener { _, on ->
                    Hub.prefs(activity).edit()
                        .putBoolean(prefKey, on).apply()
                    paintStatus(on)
                    onToggle?.invoke(on)
                    if (on && !builtIn)
                        AlertDialog.Builder(
                            activity,
                            browserDialogTheme())
                        .setTitle("$name — not active here")
                        .setMessage(
                            "Your On choice is saved, " +
                            "but Chrome extensions " +
                            "cannot run in Android " +
                            "WebView. So $name will " +
                            "not actually read or " +
                            "write page data in " +
                            "MyDesk Browser. Use " +
                            "Download to open its " +
                            "Chrome Web Store page " +
                            "for desktop Chrome.")
                        .setPositiveButton("OK", null)
                        .show()
                }
            })
            card.addView(top)
            card.addView(TextView(activity).apply {
                text = note; textSize = 12.5f
                setTextColor(muted)
                layoutParams =
                    LinearLayout.LayoutParams(-1, -2)
                        .apply { topMargin = dp(2) }
            })
            card.addView(status)
            // storeUrl null = download button hi
            // nahi (Claude: paid plan, rn mana).
            if (storeUrl != null) {
                card.addView(Button(activity).apply {
                    text = "Download — Chrome Web Store"
                    isAllCaps = false; textSize = 13f
                    setTextColor(ink)
                    background = rounded(bg, 10,
                        stroke)
                    layoutParams =
                        LinearLayout.LayoutParams(-1, -2)
                            .apply { topMargin = dp(8) }
                    setOnClickListener {
                        settingsDialog?.dismiss()
                        openTab(storeUrl)
                    }
                })
            }
            col.addView(card)
        }
        extensionCard("chatgpt", "ChatGPT",
            "Official extension by OpenAI.",
            "https://chromewebstore.google.com/" +
                "detail/chatgpt/" +
                "hehggadaopoacecdllhhajmbjkdcmajg")
        // Claude (v1.0.9): apna alag On/Off switch
        // pakka. Paid plan chahiye, isliye download
        // button ab bhi nahi; On sirf choice save
        // karta hai, WebView mein asal extension
        // chal nahi sakta — status mein saaf.
        extensionCard("claude_in_chrome",
            "Claude in Chrome",
            "Official extension by Anthropic. " +
                "Note: a paid Claude plan is " +
                "required to use it, so it is " +
                "not downloaded by default.",
            storeUrl = null,
            offStatus = "Off — not downloaded " +
                "(paid Claude plan required). " +
                "Turn On to save your choice.")
        // uBlock Origin (v1.0.9): apna alag switch,
        // default On. Asal Chrome extension WebView
        // mein nahi chalta — ye switch MyDesk ke
        // built-in ad-block engine ko chalata hai
        // (Plugins wala Ad block switch bhi On hona
        // chahiye). Poori uBlock filter list nahi
        // hai; kuch ads phir bhi dikh sakte hain.
        extensionCard("ublock_origin",
            "uBlock Origin (built-in)",
            "MyDesk's built-in ad-block engine. " +
                "The real Chrome uBlock Origin " +
                "cannot run in Android WebView, " +
                "and this is not its full filter " +
                "list — some ads, especially video " +
                "and first-party ads, may still show.",
            storeUrl = null,
            defaultOn = true,
            builtIn = true,
            onStatus = "On — known ad hosts are " +
                "blocked and leftover ad boxes are " +
                "hidden (the Ad block plugin switch " +
                "above must also be On). Reload " +
                "the page to apply.",
            offStatus = "Off — ads are not blocked " +
                "by uBlock Origin. Reload the page " +
                "to apply.",
            onToggle = { on ->
                if (on) tabs.forEach {
                    applyAdBlockCosmetics(it) }
            })
        // Adaptive Tab Color (v1.0.9): apna alag
        // switch, default Off. On ho to active tab
        // page ke theme-color ka rang le leta hai;
        // site theme-color na de to aam rang.
        extensionCard("adaptive_tab_color",
            "Adaptive Tab Color (built-in)",
            "The active tab takes the colour the " +
                "website declares (its theme-color). " +
                "Sites without a theme-color keep " +
                "the normal tab colour.",
            storeUrl = null,
            builtIn = true,
            onStatus = "On — the active tab " +
                "follows each site's theme-color.",
            offStatus = "Off — tabs keep the " +
                "normal MyDesk colour.",
            onToggle = { on ->
                if (on) tabs.forEach {
                    fetchTabThemeColor(it) }
                else {
                    tabThemeColors.clear()
                    paintTabs()
                }
            })
        row("Chrome Web Store", "Open in a new tab") {
            settingsDialog?.dismiss()
            openTab("https://chromewebstore.google.com/")
        }
        row("Add extension file",
            "Choose a .crx or .zip file") {
            pickExtensionFile()
        }
        val savedExt = savedExtensions()
        if (savedExt.isNotEmpty()) {
            col.addView(TextView(activity).apply {
                text = "Saved extension files " +
                    "(not running):\n" +
                    savedExt.joinToString("\n")
                textSize = 12.5f
                setTextColor(muted)
                layoutParams =
                    LinearLayout.LayoutParams(-1, -2)
                        .apply { topMargin = dp(8) }
            })
        }
        val scroll = android.widget.ScrollView(activity)
            .apply { addView(col) }
        settingsDialog = AlertDialog.Builder(activity,
            browserDialogTheme())
            .setTitle("Browser settings")
            .setView(scroll)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun openDownloadsFolder() {
        try {
            activity.startActivity(Intent(
                DownloadManager.ACTION_VIEW_DOWNLOADS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            toast("Downloads folder could not open: " +
                (e.message ?: "no file app found"))
        }
    }

    // ---------------------------------------- extensions
    private fun pickExtensionFile() {
        try {
            activity.startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .apply {
                        addCategory(
                            Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        addFlags(Intent
                            .FLAG_GRANT_READ_URI_PERMISSION)
                    }, REQ_EXT)
        } catch (e: Exception) {
            toast("File picker could not open: " +
                e.message)
        }
    }

    private fun savedExtensions(): List<String> {
        return try {
            val arr = JSONArray(Hub.prefs(activity)
                .getString("browser_extensions", "[]"))
            List(arr.length()) { arr.optString(it) }
                .filter { it.isNotBlank() }
        } catch (_: Exception) { emptyList() }
    }

    /**
     * Extension file jitna sach me ho sake: file app
     * ke extensions folder me save, zip/crx ho to
     * manifest.json se asal naam/version padho.
     * WebView me Chrome extension chal nahi sakta —
     * saaf message, jhootha success nahi.
     */
    private fun saveExtensionFile(uri: Uri) {
        val name = queryName(uri)
        thread {
            var detail = name
            try {
                val dir = File(activity.filesDir,
                    "browser-extensions")
                    .apply { mkdirs() }
                val out = File(dir, name.replace(
                    Regex("[/\\\\]"), "_"))
                activity.contentResolver
                    .openInputStream(uri)?.use { inp ->
                        out.outputStream().use { o ->
                            inp.copyTo(o)
                        }
                    } ?: throw Exception(
                        "File could not be read")
                // manifest.json se naam/version (asal).
                try {
                    java.util.zip.ZipFile(out).use { zip ->
                        val entry = zip.getEntry(
                            "manifest.json")
                        if (entry != null) {
                            val manifest = JSONObject(
                                zip.getInputStream(entry)
                                    .readBytes()
                                    .toString(Charsets.UTF_8))
                            val extName = manifest
                                .optString("name")
                            val version = manifest
                                .optString("version")
                            if (extName.isNotBlank() &&
                                    !extName.startsWith(
                                        "__MSG_"))
                                detail = extName +
                                    if (version.isNotBlank())
                                        " v$version"
                                    else ""
                        }
                    }
                } catch (_: Exception) {}
                val list = savedExtensions()
                    .toMutableList()
                if (!list.contains(detail))
                    list.add(detail)
                Hub.prefs(activity).edit().putString(
                    "browser_extensions",
                    JSONArray(list).toString()).apply()
            } catch (e: Exception) {
                activity.runOnUiThread {
                    toast("Extension file could not " +
                        "be saved: " +
                        (e.message ?: name))
                }
                return@thread
            }
            activity.runOnUiThread {
                AlertDialog.Builder(activity,
                    browserDialogTheme())
                    .setTitle("Extension file saved")
                    .setMessage(detail + "\n\nChrome " +
                        "extensions cannot run in " +
                        "Android WebView, so this " +
                        "extension is saved but will " +
                        "not be installed or run in " +
                        "MyDesk Browser.")
                    .setPositiveButton("OK", null)
                    .show()
                if (settingsDialog?.isShowing == true)
                    showBrowserSettings()
            }
        }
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
        rootView = root
        populateBrowser(root, initial = true)
        return root
    }

    /**
     * Appearance badla: chrome (bar, buttons, panel)
     * naye dark/light rang me dobara bane, khule tabs
     * aur DeepSeek page wahi ke wahi bache rahein —
     * page reload nahi hota.
     */
    private fun rebuildChrome() {
        val root = rootView ?: return
        val panelWasOpen =
            deepSeekPanel?.visibility == View.VISIBLE
        tabs.forEach {
            (it.parent as? ViewGroup)?.removeView(it)
        }
        deepSeekWeb?.let {
            (it.parent as? ViewGroup)?.removeView(it)
        }
        root.removeAllViews()
        root.setBackgroundColor(bg)
        populateBrowser(root, initial = false)
        tabs.forEach {
            host.addView(it,
                FrameLayout.LayoutParams(-1, -1))
        }
        if (tabs.isNotEmpty())
            selectTab(active.coerceIn(tabs.indices))
        deepSeekWeb?.let {
            deepSeekWebHost?.addView(it,
                FrameLayout.LayoutParams(-1, -1))
        }
        if (panelWasOpen && deepSeekOn())
            deepSeekPanel?.visibility = View.VISIBLE
        paintDeepSeekVisibility()
        paintBookmarks()
        paintModeSwitch()
        refreshConnected()
        paintChrome()
    }

    private fun populateBrowser(
        root: LinearLayout, initial: Boolean
    ) {
        builtDark = browserDark()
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
                stroke)
            minWidth = 0; minimumWidth = 0
            minHeight = 0; minimumHeight = 0
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(-2, -2)
            setOnClickListener { onHome() }
        })
        // Notch ke liye beech ki khaali jagah.
        topRow.addView(View(activity),
            LinearLayout.LayoutParams(0, dp(1), 1f))
        // One-tap Send tab: sirf connected device ho
        // tab dikhe (refreshConnected), disconnected
        // par hide.
        sendTabBtn = Button(activity).apply {
            text = "Send tab"; isAllCaps = false
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(onPrimary)
            contentDescription =
                "Send this tab to the connected device"
            background = rounded(
                teal, 12,
                stroke)
            minWidth = 0; minimumWidth = 0
            minHeight = 0; minimumHeight = 0
            maxLines = 1
            setPadding(dp(12), dp(6), dp(12), dp(6))
            layoutParams =
                LinearLayout.LayoutParams(-2, -2)
                    .apply { rightMargin = dp(6) }
            visibility = View.GONE
            setOnClickListener { sendCurrentTab() }
        }
        // Bookmark star: tap = current page bookmark
        // (logo ke saath) / hatao.
        bookmarkBtn = Button(activity).apply {
            text = "\u2606"; isAllCaps = false
            textSize = 16f
            setTextColor(ink)
            contentDescription = "Bookmark this page"
            background = rounded(card2, 12,
                stroke)
            minWidth = 0; minimumWidth = 0
            minHeight = 0; minimumHeight = 0
            setPadding(dp(10), dp(4), dp(10), dp(4))
            layoutParams =
                LinearLayout.LayoutParams(-2, -2)
                    .apply { rightMargin = dp(6) }
            setOnClickListener { toggleBookmark() }
        }
        topRow.addView(bookmarkBtn)
        topRow.addView(sendTabBtn)
        // Temp/Save: ek hi chhota switch notch ke
        // right; tap par Temp <-> Save badle, chalu
        // mode green dikhe (paintModeSwitch).
        modeSwitchBtn = Button(activity).apply {
            text = "Save"; isAllCaps = false
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            minWidth = 0; minimumWidth = 0
            minHeight = 0; minimumHeight = 0
            maxLines = 1
            setPadding(dp(12), dp(6), dp(12), dp(6))
            layoutParams =
                LinearLayout.LayoutParams(-2, -2)
            visibility = if (browserOpen) View.VISIBLE
                else View.GONE
            setOnClickListener {
                setTempMode(!isTempMode())
            }
        }
        topRow.addView(modeSwitchBtn)
        // Voice mic (v1.0.9): bolkar search / tab /
        // screen badlo. Sunna MainActivity karta hai.
        topRow.addView(Button(activity).apply {
            text = "\uD83C\uDFA4"; isAllCaps = false
            textSize = 15f
            setTextColor(ink)
            contentDescription =
                "Voice control — bolkar command do"
            background = rounded(card2, 12,
                stroke)
            minWidth = 0; minimumWidth = 0
            minHeight = 0; minimumHeight = 0
            setPadding(dp(10), dp(4), dp(10), dp(4))
            layoutParams =
                LinearLayout.LayoutParams(-2, -2)
                    .apply { leftMargin = dp(6) }
            setOnClickListener { onVoice() }
        })
        // Browser ki apni Settings (gear).
        topRow.addView(Button(activity).apply {
            text = "\u2699"; isAllCaps = false
            textSize = 16f
            setTextColor(ink)
            contentDescription = "Browser settings"
            background = rounded(card2, 12,
                stroke)
            minWidth = 0; minimumWidth = 0
            minHeight = 0; minimumHeight = 0
            setPadding(dp(10), dp(4), dp(10), dp(4))
            layoutParams =
                LinearLayout.LayoutParams(-2, -2)
                    .apply { leftMargin = dp(6) }
            setOnClickListener { showBrowserSettings() }
        })
        root.addView(topRow)
        paintModeSwitch()

        // Bookmark strip upar wale bar ke bilkul
        // neeche attach: koi line/divider nahi, gap
        // nahi (rn). Background wahi jo browser ka.
        bookmarkRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(bg)
            setPadding(0, dp(6), 0, 0)
        }
        bookmarkStrip = HorizontalScrollView(activity)
            .apply {
                isHorizontalScrollBarEnabled = false
                setBackgroundColor(bg)
                layoutParams =
                    LinearLayout.LayoutParams(-1, -2)
                addView(bookmarkRow)
            }
        root.addView(bookmarkStrip)
        paintBookmarks()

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
            // Shuru me home/new tab: control bar hide.
            visibility = View.GONE
        }
        controlBar = bar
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
            // Full URL short/ellipsize na ho: lamba URL
            // andar scroll hoga, kata hua nahi dikhega.
            ellipsize = null
            setHorizontallyScrolling(true)
            background = rounded(card2, 12,
                stroke)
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
        // PDF (rn): ek tap me current page PDF bankar
        // seedha Downloads me — Chrome/print screen
        // beech me nahi. Plugin Off ho to button hide.
        pdfBtn = Button(activity).apply {
            text = "PDF"; isAllCaps = false
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(onPrimary)
            contentDescription =
                "Save page as PDF to Downloads"
            background = rounded(teal, 12, stroke)
            minWidth = 0; minimumWidth = 0
            minHeight = 0; minimumHeight = 0
            maxLines = 1
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams =
                LinearLayout.LayoutParams(-2, -2)
                    .apply { leftMargin = dp(6) }
            visibility = if (pdfPluginOn())
                View.VISIBLE else View.GONE
            setOnClickListener { savePageAsPdf() }
        }
        bar.addView(pdfBtn)
        // Send: sirf connected device ho tab dikhe.
        sendBtn = Button(activity).apply {
            text = "Send"; isAllCaps = false; textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(onPrimary)
            contentDescription =
                "Send to connected device"
            background = rounded(teal, 12,
                stroke)
            minWidth = 0; minimumWidth = 0
            minHeight = 0; minimumHeight = 0
            maxLines = 1
            maxWidth = dp(112)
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
                if (browserDark())
                    Color.parseColor("#050B18")
                else Color.WHITE)
        }
        hostWrap.addView(host)
        // Drag ka drop target: sirf drag ke time dikhta
        // hai, connected device ka naam ke saath.
        dropZone = TextView(activity).apply {
            text = "Drop to send"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(onPrimary)
            background = rounded(teal, 18,
                stroke)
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
        // DeepSeek built-in extension: bottom-right
        // button (sirf On ho tab), tap = bottom
        // panel me chat.deepseek.com. Panel page ke
        // upar khulta hai, page peeche rehta hai.
        val dsOpenBtn = Button(activity).apply {
            text = "AI Chat"; isAllCaps = false
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(onPrimary)
            contentDescription =
                "Open AI Chat (DeepSeek) panel"
            background = rounded(
                teal, 16,
                stroke)
            minWidth = 0; minimumWidth = 0
            minHeight = 0; minimumHeight = 0
            setPadding(dp(14), dp(8), dp(14), dp(8))
            layoutParams = FrameLayout.LayoutParams(
                -2, -2, Gravity.BOTTOM or Gravity.END)
                .apply {
                    rightMargin = dp(12)
                    bottomMargin = dp(16)
                }
            setOnClickListener {
                toggleDeepSeekPanel(true)
            }
        }
        deepSeekBtn = dsOpenBtn
        hostWrap.addView(dsOpenBtn)
        val dsPanel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(
                card, 18,
                stroke)
            setPadding(dp(10), dp(8), dp(10), dp(10))
            visibility = View.GONE
            val panelH = (activity.resources
                .displayMetrics.heightPixels * 0.55)
                .toInt()
            layoutParams = FrameLayout.LayoutParams(
                -1, panelH, Gravity.BOTTOM).apply {
                leftMargin = dp(8); rightMargin = dp(8)
                bottomMargin = dp(8)
            }
        }
        val dsHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams =
                LinearLayout.LayoutParams(-1, -2)
        }
        dsHeader.addView(TextView(activity).apply {
            text = "AI Chat (DeepSeek)"; textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ink)
            layoutParams =
                LinearLayout.LayoutParams(0, -2, 1f)
        })
        fun dsBtn(label: String, desc: String,
                  click: () -> Unit) =
            Button(activity).apply {
                text = label; isAllCaps = false
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ink)
                contentDescription = desc
                background = rounded(card2, 12,
                    stroke)
                minWidth = 0; minimumWidth = 0
                minHeight = 0; minimumHeight = 0
                setPadding(dp(10), dp(6), dp(10),
                    dp(6))
                layoutParams =
                    LinearLayout.LayoutParams(-2, -2)
                        .apply { leftMargin = dp(6) }
                setOnClickListener { click() }
            }
        dsHeader.addView(dsBtn("Send page",
            "Send this page's title, link and " +
                "text to DeepSeek") {
            sendPageToDeepSeek()
        })
        dsHeader.addView(dsBtn("Insert text",
            "Insert text into this page") {
            showInsertTextDialog()
        })
        dsHeader.addView(dsBtn("\u00D7",
            "Close AI Chat panel") {
            toggleDeepSeekPanel(false)
        })
        dsPanel.addView(dsHeader)
        val dsStatus = TextView(activity).apply {
            text = "Internet required. Log in to " +
                "DeepSeek yourself — no API key " +
                "is stored in the app. " +
                "\"Send page\" puts this page's " +
                "title, link and text in the " +
                "message box — press Send in " +
                "DeepSeek yourself."
            textSize = 12f
            setTextColor(muted)
            setPadding(dp(2), dp(4), dp(2), dp(4))
            layoutParams =
                LinearLayout.LayoutParams(-1, -2)
        }
        deepSeekStatus = dsStatus
        dsPanel.addView(dsStatus)
        val dsWebHost = FrameLayout(activity).apply {
            layoutParams =
                LinearLayout.LayoutParams(-1, 0, 1f)
            setBackgroundColor(
                if (browserDark())
                    Color.parseColor("#050B18")
                else Color.WHITE)
        }
        deepSeekWebHost = dsWebHost
        dsPanel.addView(dsWebHost)
        deepSeekPanel = dsPanel
        hostWrap.addView(dsPanel)
        paintDeepSeekVisibility()
        root.addView(hostWrap)

        refreshConnected()
        if (!initial) return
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
    }

    /**
     * Download seedha phone ke Downloads folder me.
     * http/https: DownloadManager (cookies + user-agent
     * ke saath, notification me progress/completion).
     * data: MediaStore Downloads (API 29+) ya public
     * Downloads folder; blob: bahar se download nahi
     * hota, saaf failure. Kahin aur save nahi hota.
     */
    private fun downloadToDownloads(
        url: String, userAgent: String?,
        contentDisposition: String?, mimeType: String?
    ) {
        val name = URLUtil.guessFileName(
            url, contentDisposition, mimeType)
            .ifBlank { fileNameFor(url, mimeType,
                contentDisposition) }
        try {
            when {
                url.startsWith("http://", true) ||
                    url.startsWith("https://", true) -> {
                    val req = DownloadManager.Request(
                        Uri.parse(url)).apply {
                        setTitle(name)
                        setDescription(
                            "Downloading to Downloads")
                        if (!mimeType.isNullOrBlank())
                            setMimeType(mimeType)
                        addRequestHeader("User-Agent",
                            userAgent ?: web().settings
                                .userAgentString)
                        try {
                            CookieManager.getInstance()
                                .getCookie(url)?.let {
                                    addRequestHeader(
                                        "Cookie", it)
                                }
                        } catch (_: Exception) {}
                        setNotificationVisibility(
                            DownloadManager.Request
                                .VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                        setDestinationInExternalPublicDir(
                            Environment.DIRECTORY_DOWNLOADS,
                            name)
                        setAllowedOverMetered(true)
                        setAllowedOverRoaming(true)
                    }
                    val dm = activity.getSystemService(
                        Context.DOWNLOAD_SERVICE)
                        as DownloadManager
                    dm.enqueue(req)
                    setSendStatus(
                        "Downloading to Downloads: $name",
                        indeterminate = true,
                        hideAfter = true)
                    toast("Downloading to Downloads: $name")
                }
                url.startsWith("data:", true) -> {
                    thread {
                        val ok = saveDataUrlToDownloads(
                            url, name, mimeType)
                        activity.runOnUiThread {
                            if (ok) {
                                setSendStatus(
                                    "Saved to Downloads: " +
                                        name,
                                    percent = 100,
                                    hideAfter = true)
                                toast("Saved to " +
                                    "Downloads: $name")
                            } else {
                                setSendStatus(
                                    "Download failed: " +
                                        name,
                                    percent = 0,
                                    hideAfter = true)
                                toast("Download failed: " +
                                    name)
                            }
                        }
                    }
                }
                else -> {
                    setSendStatus(
                        "This download cannot be saved " +
                            "directly (blob).",
                        percent = 0, hideAfter = true)
                    toast("This download cannot be " +
                        "saved directly")
                }
            }
        } catch (e: Exception) {
            setSendStatus(
                "Download failed: ${e.message ?: name}",
                percent = 0, hideAfter = true)
            toast("Download failed: ${e.message ?: name}")
        }
    }

    /** data: URL ke bytes Downloads folder me hi. */
    private fun saveDataUrlToDownloads(
        url: String, name: String, mimeType: String?
    ): Boolean {
        return try {
            val comma = url.indexOf(',')
            if (comma < 0) return false
            val meta = url.substring(5, comma)
            val mime = mimeType?.takeIf { it.isNotBlank() }
                ?: meta.substringBefore(';')
                    .ifBlank { "application/octet-stream" }
            val bytes = if (meta.contains("base64"))
                android.util.Base64.decode(
                    url.substring(comma + 1),
                    android.util.Base64.DEFAULT)
            else URLDecoder.decode(
                url.substring(comma + 1), "UTF-8")
                .toByteArray(Charsets.UTF_8)
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME,
                        name)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = activity.contentResolver
                val uri = resolver.insert(
                    MediaStore.Downloads
                        .EXTERNAL_CONTENT_URI, values)
                    ?: return false
                resolver.openOutputStream(uri)?.use {
                    it.write(bytes)
                } ?: return false
                values.clear()
                values.put(
                    MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                true
            } else {
                @Suppress("DEPRECATION")
                val dir = Environment
                    .getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS)
                dir.mkdirs()
                File(dir, name).writeBytes(bytes)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * System back: DeepSeek panel khula ho to pehle
     * wahi band; phir page history; warna false.
     */
    fun handleBack(): Boolean {
        if (deepSeekPanel?.visibility ==
                View.VISIBLE) {
            toggleDeepSeekPanel(false)
            return true
        }
        if (tabs.isNotEmpty() && web().canGoBack()) {
            web().goBack(); paintChrome()
            return true
        }
        return false
    }

    fun onPause() {
        tabs.forEach { it.onPause() }
        try { deepSeekWeb?.onPause() }
        catch (_: Exception) {}
    }

    fun onResume() {
        tabs.forEach { it.onResume() }
        // Panel khula ho tabhi DeepSeek resume —
        // Browser screen ke bahar AI chalta nahi.
        if (deepSeekPanel?.visibility ==
                View.VISIBLE) {
            try { deepSeekWeb?.onResume() }
            catch (_: Exception) {}
        }
        refreshConnected()
        paintDeepSeekVisibility()
        if (tabs.isNotEmpty()) paintChrome()
    }

    fun destroy() {
        if (isTempMode()) {
            clearAllBrowserData()
            return
        }
        deepSeekPanel?.visibility = View.GONE
        deepSeekWeb?.let { v ->
            deepSeekWebHost?.removeView(v)
            v.stopLoading(); v.destroy()
        }
        deepSeekWeb = null
        val old = tabs.toList()
        tabs.clear()
        old.forEach {
            if (::host.isInitialized) host.removeView(it)
            it.stopLoading(); it.destroy()
        }
    }

    companion object {
        private const val HOME_URL = "https://mydesk.local/home"
        private const val DEEPSEEK_URL =
            "https://chat.deepseek.com/"
        private const val MENU_SEND = 0x4d44
        private const val MENU_TRANSLATE = 0x4d45
        const val REQ_FILE = 71
        const val REQ_EXT = 73
        private val AD_HOSTS = listOf(
            "doubleclick.net", "googlesyndication.com",
            "googleadservices.com", "adservice.google.com",
            "2mdn.net", "ads.yahoo.com",
            "amazon-adsystem.com", "taboola.com",
            "outbrain.com", "scorecardresearch.com",
            "quantserve.com", "adnxs.com", "adsrvr.org",
            "criteo.com", "criteo.net", "pubmatic.com",
            "rubiconproject.com", "openx.net",
            "smartadserver.com", "teads.tv",
            "moatads.com", "adsafeprotected.com",
            "doubleverify.com", "adform.net",
            "bidswitch.net", "casalemedia.com",
            "indexww.com", "sharethrough.com",
            "triplelift.com", "mgid.com",
            "revcontent.com", "zergnet.com",
            "popads.net", "propellerads.com",
            "adcash.com", "exoclick.com",
            "trafficjunky.net")
        const val REQ_PHOTO = 72
        // Build.VERSION ka istemal sirf API note ke liye;
        // minSdk 26 par drag API uplabdh hai.
        @Suppress("unused")
        private val MIN_DRAG_SDK = Build.VERSION_CODES.N
    }
}
