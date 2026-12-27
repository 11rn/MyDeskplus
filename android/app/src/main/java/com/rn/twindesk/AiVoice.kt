package com.rn.twindesk

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * AI Chat + Voice control (v1.0.9, rn).
 *
 * AI Chat: Browser wala DeepSeek panel hi app ke andar
 * AI Chat ke roop mein — chat.deepseek.com apne WebView
 * mein khulta hai. Internet lagega (saaf likha hai),
 * login user khud karta hai, koi API key app mein
 * hardcode/store nahi hai. Bina internet / bina login
 * AI jawab nahi dega — ye WebView hai, offline AI
 * model phone mein nahi hai.
 *
 * Voice control local hai: mic button dabane par
 * Android SpeechRecognizer sunta hai (RECORD_AUDIO
 * permission maangta hai), bola hua text yahin app ke
 * andar command mein badalta hai — Dashboard / Tools /
 * Browser / Settings / AI Chat, search, tab. Jo
 * pehchana jaye wahi hota hai; na pehchane to suna hua
 * text ke saath saaf message, kuch aur nahi chalta.
 * Privacy (rn): voice sirf on-device/offline
 * pehchani jaati hai. Android 12+ par on-device
 * recognizer mile to wahi; warna EXTRA_PREFER_OFFLINE
 * ke saath device ki speech service, aur offline fail
 * ho to online retry KABHI nahi — saaf message aata
 * hai. Awaaz kisi cloud/server ko nahi bheji jaati.
 */
enum class VoiceKind {
    DASHBOARD, TOOLS, BROWSER, SETTINGS, AI_CHAT,
    PDF_TOOL, IMAGE_TOOL, SEARCH, NEW_TAB, CLOSE_TAB,
    NEXT_TAB, PREV_TAB, SELECT_TAB, BACK, FORWARD,
    RELOAD, WHATSAPP_MESSAGE, OPEN_SOCIAL
}

data class VoiceCommand(val kind: VoiceKind,
                        val arg: String = "")

/** Bola hua text -> command, ya null (nahi pehchana). */
fun parseVoiceCommand(raw: String): VoiceCommand? {
    // WhatsApp message (v1.0.9 rn): "WhatsApp par
    // <naam> ko Hello message karo" — naam/message
    // asal case mein chahiye, isliye normalization se
    // pehle raw par. Arg = naam + \u0001 + message.
    // Message yahan bheja NAHI jaata: WhatsApp chat
    // bhara khulta hai, SEND user khud dabata hai.
    val spoken = raw.trim()
        .removeSuffix(".").removeSuffix("!").trim()
    fun wa(name: String, msg: String):
            VoiceCommand? {
        val n = name.trim().trim(',', ' ')
        val m = msg.trim().trim(',', ' ')
            .replaceFirstChar { it.uppercase() }
        if (n.isBlank() || m.isBlank()) return null
        return VoiceCommand(
            VoiceKind.WHATSAPP_MESSAGE,
            n + "\u0001" + m)
    }
    val waPatterns = listOf(
        Regex("^whats ?app (?:par|pe|per|mein|me) " +
            "(.+?) ko (.+?) (?:message|msg) " +
            "(?:karo|kar do|bhejo|bhej do|" +
            "send karo|send)$",
            RegexOption.IGNORE_CASE) to false,
        Regex("^whats ?app (?:par|pe|per|mein|me) " +
            "(.+?) ko (?:message|msg) " +
            "(?:karo|kar do|bhejo|bhej do) (.+)$",
            RegexOption.IGNORE_CASE) to false,
        Regex("^whats ?app (?:par |pe )?" +
            "(.+?) ko (.+?) " +
            "(?:bhejo|bhej do|send karo)$",
            RegexOption.IGNORE_CASE) to false,
        Regex("^message (.+?) on whats ?app (.+)$",
            RegexOption.IGNORE_CASE) to false,
        // send <message> to <naam> on WhatsApp
        Regex("^(?:send|bhejo) (.+?) to (.+?) " +
            "on whats ?app$",
            RegexOption.IGNORE_CASE) to true)
    for ((pattern, swapped) in waPatterns) {
        pattern.find(spoken)?.let { hit ->
            val first = hit.groupValues[1]
            val second = hit.groupValues[2]
            return if (swapped) wa(second, first)
                else wa(first, second)
        }
    }
    val text = raw.lowercase()
        .replace(Regex("[^a-z0-9 ]"), " ")
        .replace(Regex("\\s+"), " ").trim()
        .removePrefix("please ").trim()
    if (text.isBlank()) return null

    // Search sabse pehle: "search dashboard" par
    // Dashboard nahi, search chalega.
    Regex("^(?:search(?: for)?|google|find) (.+)$")
        .find(text)?.let {
            val q = it.groupValues[1]
                .removeSuffix(" karo").trim()
            if (q.isNotBlank())
                return VoiceCommand(VoiceKind.SEARCH, q)
        }
    Regex("^(.+?) (?:search karo|search kar do|" +
        "google karo)$").find(text)?.let {
        val q = it.groupValues[1].trim()
        if (q.isNotBlank())
            return VoiceCommand(VoiceKind.SEARCH, q)
    }

    // WhatsApp/Instagram/Facebook kholo (v1.0.9 rn).
    Regex("^(?:open )?(whatsapp|instagram|facebook)" +
        "(?: kholo| open karo| khol do)?$")
        .find(text)?.let {
            return VoiceCommand(VoiceKind.OPEN_SOCIAL,
                it.groupValues[1]
                    .replaceFirstChar { c ->
                        c.uppercase() })
        }
    if (text.contains("ai chat") ||
        text.contains("deepseek") ||
        text == "ai" || text.startsWith("ai kholo") ||
        text.startsWith("open ai"))
        return VoiceCommand(VoiceKind.AI_CHAT)
    if (text.contains("pdf tool") ||
        text == "pdf" || text.startsWith("pdf kholo"))
        return VoiceCommand(VoiceKind.PDF_TOOL)
    if (text.contains("image tool") ||
        text.contains("photo tool"))
        return VoiceCommand(VoiceKind.IMAGE_TOOL)

    // Tab commands (browser ke andar / browser kholkar).
    val numbers = mapOf(
        "one" to 1, "two" to 2, "three" to 3,
        "four" to 4, "five" to 5, "first" to 1,
        "second" to 2, "third" to 3, "fourth" to 4,
        "fifth" to 5, "pehla" to 1, "dusra" to 2,
        "doosra" to 2, "teesra" to 3, "chautha" to 4,
        "paanchva" to 5, "panchva" to 5)
    Regex("(?:tab|number) (\\d+)").find(text)?.let {
        return VoiceCommand(VoiceKind.SELECT_TAB,
            it.groupValues[1])
    }
    Regex("^(\\w+) tab$").find(text)?.let {
        numbers[it.groupValues[1]]?.let { n ->
            return VoiceCommand(VoiceKind.SELECT_TAB,
                n.toString())
        }
    }
    if (text.contains("new tab") ||
        text.contains("naya tab") ||
        text.contains("tab kholo") ||
        text.contains("ek tab"))
        return VoiceCommand(VoiceKind.NEW_TAB)
    if (text.contains("close tab") ||
        text.contains("tab band") ||
        text.contains("tab close"))
        return VoiceCommand(VoiceKind.CLOSE_TAB)
    if (text.contains("next tab") ||
        text.contains("agla tab"))
        return VoiceCommand(VoiceKind.NEXT_TAB)
    if (text.contains("previous tab") ||
        text.contains("prev tab") ||
        text.contains("pichla tab") ||
        text.contains("pichhla tab"))
        return VoiceCommand(VoiceKind.PREV_TAB)

    if (text == "back" || text == "peeche" ||
        text == "pichhe" || text == "go back")
        return VoiceCommand(VoiceKind.BACK)
    if (text == "forward" || text == "aage" ||
        text == "go forward")
        return VoiceCommand(VoiceKind.FORWARD)
    if (text == "reload" || text == "refresh" ||
        text.contains("page reload") ||
        text.contains("page refresh"))
        return VoiceCommand(VoiceKind.RELOAD)

    // Screen naam: jo pehle bola, wahi khule.
    val screens = listOf(
        "dashboard" to VoiceKind.DASHBOARD,
        "home" to VoiceKind.DASHBOARD,
        "tools" to VoiceKind.TOOLS,
        "tool" to VoiceKind.TOOLS,
        "browser" to VoiceKind.BROWSER,
        "settings" to VoiceKind.SETTINGS,
        "setting" to VoiceKind.SETTINGS)
    val hit = screens
        .map { (word, kind) ->
            Regex("\\b$word\\b").find(text)
                ?.range?.first?.let { it to kind }
        }
        .filterNotNull().minByOrNull { it.first }
    if (hit != null) return VoiceCommand(hit.second)
    return null
}

/** Na pehchane par saaf message (suna hua + examples). */
fun voiceUnknownMessage(heard: String): String =
    "Command samajh nahi aaya" +
        (if (heard.isBlank()) "."
         else ": \"$heard\".") +
        "\n\nBol sakte ho:\n" +
        "• Dashboard / Tools / Browser / Settings\n" +
        "• AI Chat\n" +
        "• Search <jo dhoondhna hai>\n" +
        "• New tab / Close tab / Next tab / " +
        "Tab 2\n" +
        "• Back / Forward / Reload (Browser mein)\n" +
        "• WhatsApp / Instagram / Facebook\n" +
        "• WhatsApp par <naam> ko Hello " +
        "message karo (chat bhara khulega, " +
        "SEND tum dabaaoge)"

/**
 * Mic se sunna. Permission na ho to maangta hai;
 * Allow mile to onRequestPermissionsResult se
 * handlePermissionResult() bulane par khud sunna
 * shuru kar deta hai. Mic dobara dabane par sunna
 * band (toggle). Error par recognizer dobara banta
 * hai taaki agla try asal mein chale.
 */
class SpeechVoice(
    private val activity: Activity,
    private val onHeard: (List<String>) -> Unit,
    private val onMessage: (String) -> Unit
) {
    companion object { const val REQ_MIC = 9101 }

    private var recognizer: SpeechRecognizer? = null
    private var usingOnDevice = false
    private var triedFallback = false
    // Result/error aane tak busy: onEndOfSpeech par
    // busy khatam karne se dobara tap par recognizer
    // busy error deta tha (mic bug).
    private var listening = false

    fun isListening(): Boolean = listening

    fun start() {
        if (listening) {
            // Dobara tap = sunna band, turant naya
            // start nahi (cancel async hota hai,
            // usi par startListening busy error deta).
            stopListening()
            onMessage("Voice band — mic dabakar " +
                "phir bol sakte ho.")
            return
        }
        if (activity.checkSelfPermission(
                Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            val prefs = Hub.prefs(activity)
            val askedBefore = prefs.getBoolean(
                "mic_permission_asked", false)
            val canAskAgain = activity
                .shouldShowRequestPermissionRationale(
                    Manifest.permission.RECORD_AUDIO)
            if (askedBefore && !canAskAgain) {
                // Permission hamesha ke liye band hai:
                // dialog dobara aayega hi nahi, isliye
                // seedha app settings kholo.
                onMessage("Microphone permission " +
                    "band hai — app Settings mein " +
                    "Microphone Allow karo, phir mic " +
                    "dabao.")
                try {
                    activity.startActivity(Intent(
                        android.provider.Settings
                            .ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" +
                            activity.packageName)))
                } catch (_: Exception) {}
                return
            }
            prefs.edit().putBoolean(
                "mic_permission_asked", true).apply()
            onMessage("Voice ke liye microphone " +
                "permission chahiye — Allow karo, " +
                "phir sunna shuru hoga.")
            activity.requestPermissions(
                arrayOf(Manifest.permission.RECORD_AUDIO),
                REQ_MIC)
            return
        }
        if (!SpeechRecognizer
                .isRecognitionAvailable(activity)) {
            onMessage("Is phone par speech " +
                "recognition service nahi hai — " +
                "voice control yahan nahi chal sakta. " +
                "Google app / speech service on karke " +
                "phir try karo.")
            return
        }
        triedFallback = false
        listen()
    }

    fun stopListening() {
        listening = false
        try { recognizer?.cancel() } catch (_: Exception) {}
    }

    /** true = ye result hamara tha. */
    fun handlePermissionResult(requestCode: Int,
                               grantResults: IntArray)
            : Boolean {
        if (requestCode != REQ_MIC) return false
        if (grantResults.firstOrNull() ==
            PackageManager.PERMISSION_GRANTED) {
            start()
        } else {
            onMessage("Microphone permission nahi " +
                "mili — voice control bina mic ke " +
                "nahi chalega. Mic button dabakar " +
                "Allow karo.")
        }
        return true
    }

    private fun createRecognizer(
        forceRegular: Boolean = false
    ): SpeechRecognizer {
        // Privacy: on-device recognizer mile to wahi
        // (awaaz phone se bahar nahi). Wo language
        // pack na hone se fail ho to regular
        // recognizer bhi EXTRA_PREFER_OFFLINE ke
        // saath hi chalega — online retry kabhi nahi.
        usingOnDevice = !forceRegular &&
            android.os.Build.VERSION.SDK_INT >= 31 &&
            SpeechRecognizer
                .isOnDeviceRecognitionAvailable(activity)
        val created = if (usingOnDevice)
            SpeechRecognizer
                .createOnDeviceSpeechRecognizer(activity)
        else SpeechRecognizer
            .createSpeechRecognizer(activity)
        created.setRecognitionListener(listener)
        return created
    }

    private fun listen(forceRegular: Boolean = false) {
        try {
            if (recognizer == null)
                recognizer = createRecognizer(forceRegular)
            val intent = Intent(
                RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent
                        .LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE,
                    "en-IN")
                .putExtra(
                    RecognizerIntent.EXTRA_PARTIAL_RESULTS,
                    false)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS,
                    3)
                // Privacy: hamesha offline pehle —
                // awaaz phone se bahar nahi jaani
                // chahiye, online retry kabhi nahi.
                .putExtra(
                    RecognizerIntent.EXTRA_PREFER_OFFLINE,
                    true)
                // Bolne ke beech chhota rukna command
                // kaat na de (v1.0.10).
                .putExtra(RecognizerIntent
                    .EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                    1200)
                .putExtra(RecognizerIntent
                    .EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                    800)
                .putExtra(RecognizerIntent
                    .EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS,
                    1000)
                .putExtra(RecognizerIntent.EXTRA_PROMPT,
                    "Boliye: Dashboard, Tools, " +
                        "Browser, Settings, Search…, " +
                        "New tab")
            listening = true
            // Dabate hi turant feedback; onReady ka
            // intezaar nahi (kuch phone par der se
            // aata hai, mic band lagta tha).
            onMessage("🎤 Sun raha hoon… boliye")
            recognizer?.startListening(intent)
        } catch (e: Exception) {
            listening = false
            destroyRecognizer()
            onMessage("Voice shuru nahi hua: " +
                (e.message ?: "speech service error") +
                " — phir se mic dabakar try karo.")
        }
    }

    private fun destroyRecognizer() {
        try { recognizer?.cancel() } catch (_: Exception) {}
        try { recognizer?.destroy() } catch (_: Exception) {}
        recognizer = null
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            onMessage("🎤 Sun raha hoon… boliye")
        }
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        // Busy result/error tak rehta hai.
        override fun onEndOfSpeech() {}
        override fun onPartialResults(
            partialResults: Bundle?) {}
        override fun onEvent(eventType: Int,
                             params: Bundle?) {}

        override fun onResults(results: Bundle?) {
            listening = false
            val heard = results?.getStringArrayList(
                SpeechRecognizer.RESULTS_RECOGNITION)
                ?.filter { it.isNotBlank() }
                ?: emptyList()
            if (heard.isEmpty()) {
                onMessage(voiceUnknownMessage(""))
            } else onHeard(heard)
        }

        override fun onError(error: Int) {
            listening = false
            // On-device recognizer language pack na
            // hone se fail ho to ek baar regular
            // recognizer (phir bhi prefer-offline)
            // se try karo — mic bilkul band na rahe.
            val languageError = error == 12 || error == 13 ||
                error == SpeechRecognizer.ERROR_CLIENT
            if (usingOnDevice && languageError &&
                !triedFallback) {
                triedFallback = true
                destroyRecognizer()
                listen(forceRegular = true)
                return
            }
            // Error ke baad recognizer aksar mara hua
            // rehta hai (OEM bug) — agle try ke liye
            // naya bane isliye yahin destroy karo.
            destroyRecognizer()
            // Privacy (rn): offline fail ho to online
            // service se retry KABHI nahi — awaaz cloud
            // ko nahi jayegi. Saaf message bas.
            onMessage(when (error) {
                SpeechRecognizer.ERROR_NO_MATCH ->
                    voiceUnknownMessage("")
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                    "Kuch suna nahi — mic dabakar " +
                        "turant boliye."
                SpeechRecognizer
                    .ERROR_INSUFFICIENT_PERMISSIONS ->
                    "Microphone permission nahi hai — " +
                        "mic dabakar Allow karo."
                SpeechRecognizer.ERROR_AUDIO ->
                    "Mic se awaaz nahi aayi — mic " +
                        "kisi aur app mein to nahi " +
                        "chal raha?"
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
                    "Voice pehle se chal raha hai — " +
                        "ek pal ruk kar phir dabao."
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                SpeechRecognizer.ERROR_SERVER, 12, 13 ->
                    "Offline voice is phone par " +
                        "available nahi hai, aur " +
                        "privacy ke liye awaaz online " +
                        "nahi bheji jaati. Phone " +
                        "Settings mein offline speech " +
                        "pack download karke try karo."
                else -> "Voice error ($error) — " +
                    "phir se mic dabakar boliye."
            })
        }
    }

    fun destroy() {
        listening = false
        destroyRecognizer()
    }
}

object AiChat {
    private const val AI_URL = "https://chat.deepseek.com/"

    @SuppressLint("SetJavaScriptEnabled")
    fun show(activity: Activity) {
        val density = activity.resources
            .displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        fun rounded(fill: Int, r: Int, stroke: Int) =
            GradientDrawable().apply {
                setColor(fill)
                cornerRadius = dp(r).toFloat()
                setStroke(dp(1), stroke)
            }
        val dialog = Dialog(activity,
            AppTheme.dialogTheme(activity))
        val status = TextView(activity).apply {
            text = "Loading AI Chat…"
            textSize = 12f
            setTextColor(AppTheme.muted(activity))
            setPadding(dp(2), dp(4), dp(2), dp(6))
        }
        val web = WebView(activity).apply {
            settings.apply {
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
                    .setAcceptThirdPartyCookies(this, false)
            } catch (_: Exception) {}
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    v: WebView?,
                    req: WebResourceRequest?
                ): Boolean {
                    val uri = req?.url ?: return false
                    val scheme = uri.scheme?.lowercase()
                    if (scheme == "http" ||
                        scheme == "https") return false
                    return try {
                        activity.startActivity(
                            Intent(Intent.ACTION_VIEW, uri)
                                .addFlags(Intent
                                    .FLAG_ACTIVITY_NEW_TASK))
                        true
                    } catch (_: Exception) {
                        Toast.makeText(activity,
                            "No app can open this link",
                            Toast.LENGTH_SHORT).show()
                        true
                    }
                }

                override fun onPageFinished(
                    v: WebView?, u: String?) {
                    status.text = "AI Chat ready. " +
                        "Log in yourself if asked."
                }

                override fun onReceivedError(
                    v: WebView?,
                    req: WebResourceRequest?,
                    err: WebResourceError?
                ) {
                    if (req?.isForMainFrame == true)
                        status.text = "AI Chat could " +
                            "not load — internet " +
                            "connection check karo. " +
                            "AI Chat bina internet ke " +
                            "nahi chalta."
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(
                    v: WebView?, p: Int) {
                    if (p in 1..99) status.text =
                        "Loading AI Chat… $p%"
                }
            }
            layoutParams = LinearLayout.LayoutParams(
                -1, 0, 1f)
            setBackgroundColor(Color.WHITE)
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(AppTheme.bg(activity))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(activity).apply {
            text = "AI Chat"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(AppTheme.ink(activity))
            layoutParams =
                LinearLayout.LayoutParams(0, -2, 1f)
        })
        header.addView(Button(activity).apply {
            text = "✕"
            isAllCaps = false
            textSize = 15f
            contentDescription = "Close AI Chat"
            setTextColor(AppTheme.ink(activity))
            background = rounded(
                AppTheme.card2(activity), 12,
                AppTheme.stroke(activity))
            minWidth = 0; minimumWidth = 0
            minHeight = 0; minimumHeight = 0
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(header)
        root.addView(TextView(activity).apply {
            // Saaf: internet lagega, key hardcode nahi.
            text = "Internet required — AI Chat " +
                "(DeepSeek) app ke andar khulta hai. " +
                "Log in yourself; no API key is " +
                "stored in the app."
            textSize = 12.5f
            setTextColor(AppTheme.muted(activity))
            setPadding(dp(2), dp(6), dp(2), 0)
        })
        root.addView(status)
        root.addView(FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                -1, 0, 1f)
            addView(web, FrameLayout.LayoutParams(-1, -1))
        })
        dialog.setContentView(root)
        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK &&
                event.action == KeyEvent.ACTION_UP &&
                web.canGoBack()) {
                web.goBack(); true
            } else false
        }
        dialog.setOnDismissListener {
            try { web.stopLoading() } catch (_: Exception) {}
            (web.parent as? FrameLayout)?.removeView(web)
            try { web.destroy() } catch (_: Exception) {}
        }
        dialog.show()
        dialog.window?.setLayout(
            WindowManager.LayoutParams.MATCH_PARENT,
            (activity.resources.displayMetrics
                .heightPixels * 0.92).toInt())
        web.loadUrl(AI_URL)
    }
}

/**
 * Voice wake (rn v1.0.9): default phrase "Hey Desk".
 * On ho to phrase sunne ke liye sunta rehta hai;
 * phrase ke saath command bola ho to wahi chalta
 * hai, sirf phrase ho to agli boli command banti
 * hai. Off = recognizer poori tarah band, mic
 * nahi sunta.
 *
 * Sach ye hai: ye hardware wake-word engine nahi
 * hai — SpeechRecognizer lagatar chalane se battery
 * zyada lagti hai, kuch phone par restart par halki
 * beep aa sakti hai, aur Android background/screen
 * off mein mic band kar sakta hai. Isliye wake sirf
 * app khula (foreground) rehne par chalta hai aur
 * indicator dikhta hai. Awaaz hamesha offline
 * prefer hoti hai, online retry kabhi nahi.
 */
class WakeListener(
    // Context (Activity ya SyncService): app band/
    // background ho tab bhi service se wake chale
    // (v1.0.10) — pehle sirf foreground app sunta tha.
    private val activity: android.content.Context,
    private val onCommand: (List<String>) -> Unit,
    private val onState: (Boolean) -> Unit,
    private val onMessage: (String) -> Unit
) {
    companion object { const val REQ_WAKE_MIC = 9102 }

    private val handler = android.os.Handler(
        android.os.Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var usingOnDevice = false
    private var triedFallback = false
    private var running = false
    private var commandMode = false
    private var triggered = false

    fun isRunning(): Boolean = running

    private fun phrase(): String =
        Hub.prefs(activity).getString(
            WakePhrase.PREF_PHRASE,
            WakePhrase.DEFAULT_PHRASE)
            ?: WakePhrase.DEFAULT_PHRASE

    fun start() {
        if (running) return
        if (activity.checkSelfPermission(
                Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            onMessage("Voice Wake ke liye " +
                "microphone permission chahiye.")
            onState(false)
            return
        }
        if (!SpeechRecognizer
                .isRecognitionAvailable(activity)) {
            onMessage("Is phone par speech " +
                "recognition service nahi hai — " +
                "Voice Wake nahi chal sakta.")
            onState(false)
            return
        }
        running = true
        commandMode = false
        triedFallback = false
        onState(true)
        listen()
    }

    fun stop() {
        if (!running && recognizer == null) {
            onState(false); return
        }
        running = false
        commandMode = false
        handler.removeCallbacksAndMessages(null)
        destroyRecognizer()
        onState(false)
    }

    /** Phrase badla ho to naye phrase se phir suno. */
    fun restartIfRunning() {
        if (!running) return
        stop()
        start()
    }

    private fun destroyRecognizer() {
        try { recognizer?.cancel() } catch (_: Exception) {}
        try { recognizer?.destroy() } catch (_: Exception) {}
        recognizer = null
    }

    private fun createRecognizer(
        forceRegular: Boolean = false
    ): SpeechRecognizer {
        usingOnDevice = !forceRegular &&
            android.os.Build.VERSION.SDK_INT >= 31 &&
            SpeechRecognizer
                .isOnDeviceRecognitionAvailable(activity)
        val created = if (usingOnDevice)
            SpeechRecognizer
                .createOnDeviceSpeechRecognizer(activity)
        else SpeechRecognizer
            .createSpeechRecognizer(activity)
        created.setRecognitionListener(listener)
        return created
    }

    private fun listen(forceRegular: Boolean = false) {
        if (!running) return
        try {
            if (recognizer == null)
                recognizer = createRecognizer(forceRegular)
            triggered = false
            val intent = Intent(
                RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent
                        .LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE,
                    "en-IN")
                .putExtra(
                    RecognizerIntent.EXTRA_PARTIAL_RESULTS,
                    true)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS,
                    3)
                .putExtra(
                    RecognizerIntent.EXTRA_PREFER_OFFLINE,
                    true)
                // Bolne ke beech chhota rukna command
                // kaat na de (v1.0.10).
                .putExtra(RecognizerIntent
                    .EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                    1200)
                .putExtra(RecognizerIntent
                    .EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                    800)
                .putExtra(RecognizerIntent
                    .EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS,
                    1000)
                .putExtra(RecognizerIntent.EXTRA_PROMPT,
                    phrase())
            recognizer?.startListening(intent)
        } catch (e: Exception) {
            destroyRecognizer()
            scheduleRestart(1500)
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        if (!running) return
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed({ listen() }, delayMs)
    }

    private fun phraseHeard(remainder: String) {
        // Is session ka recognizer roko; command
        // chalega ya command mode mein naya sunega.
        try { recognizer?.cancel() } catch (_: Exception) {}
        destroyRecognizer()
        if (remainder.isNotBlank()) {
            commandMode = false
            onCommand(listOf(remainder))
            scheduleRestart(800)
        } else {
            commandMode = true
            onMessage("🎤 Boliye…")
            scheduleRestart(350)
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int,
                             params: Bundle?) {}

        override fun onPartialResults(
            partialResults: Bundle?) {
            if (!running || commandMode || triggered)
                return
            val heard = partialResults
                ?.getStringArrayList(
                    SpeechRecognizer
                        .RESULTS_RECOGNITION)
                ?: return
            for (h in heard) {
                val remainder = WakePhrase
                    .commandAfterPhrase(h, phrase())
                // Partial mein sirf phrase pakka ho
                // tabhi roko; phrase+command final
                // result mein poora milta hai.
                if (remainder != null &&
                    remainder.isBlank()) {
                    triggered = true
                    phraseHeard("")
                    return
                }
            }
        }

        override fun onResults(results: Bundle?) {
            if (!running) return
            val heard = results?.getStringArrayList(
                SpeechRecognizer.RESULTS_RECOGNITION)
                ?.filter { it.isNotBlank() }
                ?: emptyList()
            if (commandMode) {
                commandMode = false
                if (heard.isNotEmpty()) onCommand(heard)
                scheduleRestart(800)
                return
            }
            for (h in heard) {
                val remainder = WakePhrase
                    .commandAfterPhrase(h, phrase())
                if (remainder != null) {
                    phraseHeard(remainder)
                    return
                }
            }
            // Phrase nahi suna — chup chaap phir suno.
            scheduleRestart(500)
        }

        override fun onError(error: Int) {
            if (!running) return
            val languageError = error == 12 || error == 13 ||
                error == SpeechRecognizer.ERROR_CLIENT
            if (usingOnDevice && languageError &&
                !triedFallback) {
                triedFallback = true
                destroyRecognizer()
                listen(forceRegular = true)
                return
            }
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    if (commandMode) {
                        commandMode = false
                        onMessage("Kuch suna nahi — " +
                            "\"" + phrase() +
                            "\" bolkar phir try karo.")
                    }
                    // Recognizer zinda rakho (v1.0.10):
                    // har khaali cycle par destroy+create
                    // se beep/der aur kuch phone par
                    // ERROR_CLIENT aata tha, wake mar
                    // jaata tha. Cancel karke wahi
                    // dobara sunega.
                    try { recognizer?.cancel() }
                    catch (_: Exception) {}
                    scheduleRestart(600)
                }
                SpeechRecognizer
                    .ERROR_INSUFFICIENT_PERMISSIONS -> {
                    onMessage("Microphone permission " +
                        "nahi hai — Voice Wake band.")
                    stop()
                }
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                SpeechRecognizer.ERROR_SERVER, 12, 13 -> {
                    onMessage("Offline voice is " +
                        "phone par available nahi " +
                        "hai, aur privacy ke liye " +
                        "awaaz online nahi bheji " +
                        "jaati. Offline speech pack " +
                        "download karke Voice Wake " +
                        "phir on karo.")
                    stop()
                }
                else -> {
                    // Busy/audio: thoda ruk kar phir.
                    destroyRecognizer()
                    scheduleRestart(1500)
                }
            }
        }
    }
}
