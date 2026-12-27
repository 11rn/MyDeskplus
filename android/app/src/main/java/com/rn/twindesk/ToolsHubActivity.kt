package com.rn.twindesk

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.TrafficStats
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.app.AlertDialog
import android.widget.ImageView
import android.widget.Toast
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Category screen (v1.0.9 rn): Tools / AI / Devices /
 * Social / Files alag andar wale tab nahi hain — ye
 * main tab bar ke hi tab hain (Dashboard, Tools,
 * Browser, AI, Devices, Social, Files, Settings;
 * BottomNav).
 * Jo category tab dabaya, wahi content yahan khulta
 * hai; dusra category tab dabane par content yahin
 * badal jata hai. Har existing feature sirf ek
 * category mein hai — duplicate nahi, gayab nahi.
 * PDF/Image offline aur disconnected par bhi chalte
 * hain.
 */
class ToolsHubActivity : Activity() {
    private val bg: Int get() = AppTheme.bg(this@ToolsHubActivity)
    private val card: Int get() = AppTheme.card(this@ToolsHubActivity)
    private val card2: Int get() = AppTheme.card2(this@ToolsHubActivity)
    private val ink: Int get() = AppTheme.ink(this@ToolsHubActivity)
    private val muted: Int get() = AppTheme.muted(this@ToolsHubActivity)

    private fun dp(v: Int) =
        (v * resources.displayMetrics.density).toInt()

    private fun rounded(fill: Int, r: Int, stroke: Int = 0) =
        GradientDrawable().apply {
            setColor(fill); cornerRadius = dp(r).toFloat()
            if (stroke != 0) setStroke(dp(1), stroke)
        }

    private fun label(t: String, size: Float, color: Int,
                      bold: Boolean = false) =
        TextView(this).apply {
            text = t; textSize = size; setTextColor(color)
            includeFontPadding = true
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    private fun toolCard(iconRes: Int, title: String,
                         sub: String, open: () -> Unit) =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(card, 20,
                AppTheme.strokeSoft(this@ToolsHubActivity))
            setPadding(dp(16), dp(16), dp(16), dp(16))
            isClickable = true
            contentDescription = title
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(14) }
            setOnClickListener { open() }
            addView(ImageView(this@ToolsHubActivity).apply {
                setImageResource(iconRes)
                layoutParams =
                    LinearLayout.LayoutParams(dp(52), dp(52))
            })
            addView(LinearLayout(this@ToolsHubActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    .apply { leftMargin = dp(14) }
                addView(label(title, 19f, ink, true))
                addView(label(sub, 12.5f, muted).apply {
                    layoutParams =
                        LinearLayout.LayoutParams(-1, -2)
                            .apply { topMargin = dp(2) }
                })
            })
            addView(label("›", 26f, muted, true).apply {
                gravity = Gravity.CENTER
                background = rounded(card2, 14,
                    AppTheme.stroke(this@ToolsHubActivity))
                setPadding(dp(12), dp(4), dp(12), dp(6))
            })
        }

    // Voice (v1.0.9): Tools par bhi mic + AI Chat.
    // Screen/search/tab command MainActivity ko
    // voice_command extra se jaata hai; PDF/Image
    // tool yahin khulta hai.
    private var speechVoice: SpeechVoice? = null

    private fun startVoice() {
        if (speechVoice == null) {
            speechVoice = SpeechVoice(this,
                onHeard = { heard ->
                    val cmd = heard.firstNotNullOfOrNull {
                        parseVoiceCommand(it) }
                    if (cmd == null) {
                        AlertDialog.Builder(this)
                            .setTitle("Voice control")
                            .setMessage(
                                voiceUnknownMessage(
                                    heard.firstOrNull()
                                        .orEmpty()))
                            .setPositiveButton("OK", null)
                            .show()
                    } else when (cmd.kind) {
                        VoiceKind.TOOLS ->
                            showCategory("tools")
                        VoiceKind.PDF_TOOL ->
                            startActivity(Intent(this,
                                ToolsActivity::class.java)
                                .putExtra("mode", "pdf"))
                        VoiceKind.IMAGE_TOOL ->
                            startActivity(Intent(this,
                                ImageToolActivity::class.java))
                        VoiceKind.AI_CHAT ->
                            AiChat.show(this)
                        else -> {
                            val intent = Intent(this,
                                MainActivity::class.java)
                                .addFlags(Intent
                                    .FLAG_ACTIVITY_CLEAR_TOP
                                    or Intent
                                    .FLAG_ACTIVITY_SINGLE_TOP)
                                .putExtra("voice_command",
                                    cmd.kind.name)
                                .putExtra("voice_arg",
                                    cmd.arg)
                            startActivity(intent)
                            finish()
                            @Suppress("DEPRECATION")
                            overridePendingTransition(0, 0)
                        }
                    }
                },
                onMessage = {
                    Toast.makeText(this, it,
                        Toast.LENGTH_LONG).show() })
        }
        speechVoice?.start()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(
            requestCode, permissions, grantResults)
        speechVoice?.handlePermissionResult(
            requestCode, grantResults)
    }

    override fun onDestroy() {
        speechVoice?.destroy(); speechVoice = null
        super.onDestroy()
    }

    private fun goDashboard() = goMain(null)

    // Browser / Settings tab: MainActivity ke usi
    // window/section mein khulega.
    private fun goMain(extra: String?) {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (extra != null) intent.putExtra(extra, true)
        startActivity(intent)
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    // Left se right swipe = Dashboard wapas (v1.0.9 rn,
    // dashboard ke right-se-left swipe ka ulta). Sirf
    // tez, zyada-horizontal swipe — scroll/tap se
    // takraav nahi, swipe par card click nahi chalta.
    private var swipeDownX = 0f
    private var swipeDownY = 0f
    private var swipeDownAt = 0L
    private var swipeFired = false

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                swipeDownX = ev.x; swipeDownY = ev.y
                swipeDownAt = ev.eventTime
                swipeFired = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (swipeFired) return true
                val dx = ev.x - swipeDownX
                val dy = ev.y - swipeDownY
                if (dx > dp(90) &&
                    kotlin.math.abs(dx) >
                        2 * kotlin.math.abs(dy) &&
                    ev.eventTime - swipeDownAt < 800) {
                    swipeFired = true
                    goDashboard()
                    return true
                }
            }
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                if (swipeFired) {
                    swipeFired = false
                    return true
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    // Khuli hui category (main tab bar se aati hai).
    private var category = "tools"
    private lateinit var titleTv: TextView
    private lateinit var content: LinearLayout
    private lateinit var navHost: LinearLayout

    private fun categoryTitle(key: String): String =
        BottomNav.TABS.firstOrNull { it.first == key }
            ?.second ?: "Tools"

    // Main tab bar dobara banao taaki active category
    // tab sahi highlight/scroll ho.
    private fun paintNav() {
        if (!::navHost.isInitialized) return
        navHost.removeAllViews()
        navHost.addView(BottomNav.build(this, category) { key ->
            when (key) {
                "dashboard" -> goDashboard()
                "browser" -> goMain("open_browser")
                "settings" -> goMain("open_settings")
                else -> showCategory(key)
            }
        })
    }

    private fun remote(mode: String) {
        startActivity(Intent(this,
            RemoteToolsActivity::class.java)
            .putExtra("mode", mode))
    }

    private fun fmtBytes(b: Long): String = when {
        b < 0 -> "—"
        b < 1024 * 1024 -> "%.1f KB".format(b / 1024.0)
        b < 1024L * 1024 * 1024 ->
            "%.1f MB".format(b / 1048576.0)
        else -> "%.2f GB".format(b / 1073741824.0)
    }

    // Find Phone asal mein Mac/PC se ring hota hai;
    // yahan wahi SyncService action test/stop ke liye.
    private fun findPhoneDialog() {
        AlertDialog.Builder(this, AppTheme.dialogTheme(this))
            .setTitle("Find Phone")
            .setMessage(
                "Mac/PC se Find Phone dabane par ye phone " +
                    "poori alarm volume par bajta hai, " +
                    "chahe silent/DND ho. 60 second mein " +
                    "apne aap band, ya notification / tap " +
                    "se band. Yahan test ring bhi chala " +
                    "sakte ho.")
            .setPositiveButton("Ring this phone (test)") { _, _ ->
                try {
                    val i = Intent(this,
                        SyncService::class.java)
                        .setAction("find_phone")
                    if (Build.VERSION.SDK_INT >=
                        Build.VERSION_CODES.O)
                        startForegroundService(i)
                    else startService(i)
                } catch (_: Exception) {}
            }
            .setNegativeButton("Stop ringing") { _, _ ->
                try {
                    startService(Intent(this,
                        SyncService::class.java)
                        .setAction("find_phone_stop"))
                } catch (_: Exception) {}
            }
            .setNeutralButton("Close", null)
            .show()
    }

    // Hotspot data: asal mobile data hi dikhta hai
    // (Android hotspot ka alag data nahi deta); yahi
    // values connected Mac/PC ko report hoti hain.
    private fun hotspotDialog() {
        val rx = try { TrafficStats.getMobileRxBytes() }
            catch (_: Exception) { -1L }
        val tx = try { TrafficStats.getMobileTxBytes() }
            catch (_: Exception) { -1L }
        val total = if (rx >= 0 && tx >= 0) rx + tx else -1L
        AlertDialog.Builder(this, AppTheme.dialogTheme(this))
            .setTitle("Hotspot Data")
            .setMessage(
                "Mobile data since phone restart\n" +
                    "Download: ${fmtBytes(rx)}\n" +
                    "Upload: ${fmtBytes(tx)}\n" +
                    "Total: ${fmtBytes(total)}\n\n" +
                    "Hotspot se gaya data Android alag " +
                    "nahi deta, isliye mobile data hi " +
                    "asal value hai. Hotspot on/off, " +
                    "aaj ka usage aur speed connected " +
                    "Mac/PC par dikhta hai.")
            .setPositiveButton("OK", null)
            .show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppTheme.applyWindow(this@ToolsHubActivity)
        // Main tab bar se jo category aayi wahi khule;
        // galat/na aayi ho to Tools.
        val wanted = intent.getStringExtra("category")
        if (wanted in BottomNav.CATEGORIES)
            category = wanted!!
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(20))
            setBackgroundColor(bg)
            // ScrollView ke andar poori chaudaai pakki:
            // wrap-content par card sikud/blank na hon.
            layoutParams =
                android.widget.FrameLayout.LayoutParams(-1, -2)
        }
        titleTv = label(categoryTitle(category), 26f,
            ink, true)
        col.addView(titleTv)
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        col.addView(content)
        showCategory(category)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
        }
        // v1.0.5 (rn): upar wala section slide hokar aaye,
        // neeche tab bar fixed rahe (hile nahi).
        val contentScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            setBackgroundColor(bg); addView(col)
        }
        root.addView(contentScroll,
            LinearLayout.LayoutParams(-1, 0, 1f))
        contentScroll.post {
            contentScroll.translationX =
                contentScroll.width.toFloat()
            // Animation cancel/end dono par translation
            // pakka 0: content screen ke bahar atka reh
            // kar category blank kabhi na dikhe.
            contentScroll.animate().translationX(0f)
                .setDuration(220)
                .withEndAction {
                    contentScroll.translationX = 0f }
                .start()
        }
        navHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(navHost)
        paintNav()
        setContentView(root)
    }

    // Category ka content: main tab bar ke Devices / AI /
    // Social / Files / Tools tab se badalta hai; andar
    // alag category tab row nahi hai.
    private fun showCategory(key: String) {
        if (key !in BottomNav.CATEGORIES) return
        category = key
        if (::titleTv.isInitialized)
            titleTv.text = categoryTitle(key)
        paintNav()
        if (!::content.isInitialized) return
        content.removeAllViews()
        when (key) {
            "devices" -> {
                content.addView(toolCard(
                    android.R.drawable.ic_menu_call,
                    "Find Phone",
                    "Ring this phone from the " +
                        "connected Mac/PC, even on " +
                        "silent / DND") {
                    findPhoneDialog() })
                content.addView(toolCard(
                    android.R.drawable.ic_menu_camera,
                    "Phone Camera",
                    "Webcam: phone camera inside " +
                        "MyDesk on the connected " +
                        "Mac/PC (not a system webcam)") {
                    remote("camera") })
                content.addView(toolCard(
                    android.R.drawable.ic_media_play,
                    "Presentation Remote",
                    "Next / Previous / Start / Stop " +
                        "on the connected Mac/PC") {
                    remote("presentation") })
                content.addView(toolCard(
                    android.R.drawable.ic_menu_info_details,
                    "Hotspot Data",
                    "Mobile / hotspot data usage " +
                        "and speed, reported to the " +
                        "connected Mac/PC") {
                    hotspotDialog() })
                content.addView(toolCard(
                    android.R.drawable.ic_lock_silent_mode,
                    "Do Not Disturb",
                    DndSync.statusText(this) +
                        " — tap to open the switch " +
                        "in Settings") {
                    goMain("open_settings") })
            }
            "ai" -> {
                content.addView(toolCard(
                    android.R.drawable.ic_dialog_email,
                    "AI Chat",
                    "AI chat inside MyDesk — " +
                        "internet required") {
                    AiChat.show(this@ToolsHubActivity) })
                content.addView(toolCard(
                    android.R.drawable.ic_btn_speak_now,
                    "Voice Control",
                    "Bolkar command do — Dashboard, " +
                        "Tools, Browser, Settings, " +
                        "search aur tab") {
                    startVoice() })
            }
            "social" -> {
                content.addView(toolCard(
                    android.R.drawable.ic_menu_share,
                    "WhatsApp",
                    "Tap par asal app khulega; app " +
                        "na ho to website") {
                    SocialLinks.open(
                        this@ToolsHubActivity,
                        SocialApp.WHATSAPP) })
                content.addView(toolCard(
                    android.R.drawable.ic_menu_gallery,
                    "Instagram",
                    "Tap par asal app khulega; app " +
                        "na ho to website") {
                    SocialLinks.open(
                        this@ToolsHubActivity,
                        SocialApp.INSTAGRAM) })
                content.addView(toolCard(
                    android.R.drawable.ic_menu_myplaces,
                    "Facebook",
                    "Tap par asal app khulega; app " +
                        "na ho to website") {
                    SocialLinks.open(
                        this@ToolsHubActivity,
                        SocialApp.FACEBOOK) })
                content.addView(toolCard(
                    android.R.drawable.ic_lock_idle_alarm,
                    "Notifications",
                    "WhatsApp / Instagram / Facebook " +
                        "notifications — naam ke saath, " +
                        "Reply jahan zinda ho") {
                    SocialLinks.showNotifications(
                        this@ToolsHubActivity) })
            }
            "files" -> {
                // Universal Search yahan duplicate nahi
                // (rn): woh Dashboard par End-to-End
                // Encrypted bar ke bagal main search hai.
                content.addView(toolCard(
                    android.R.drawable.ic_menu_save,
                    "Shelf",
                    "Files and text shelf — " +
                        "triple-shake se bhi khulta " +
                        "hai") {
                    goMain("open_drop") })
                content.addView(toolCard(
                    android.R.drawable.ic_menu_gallery,
                    "Screenshot",
                    "One-tap screenshot sent to " +
                        "the connected Mac/PC") {
                    remote("screenshot") })
            }
            else -> { // tools
                content.addView(toolCard(
                    android.R.drawable.ic_menu_agenda,
                    "QR Code",
                    "Make a QR code, or scan one — " +
                        "links open inside MyDesk " +
                        "Browser") {
                    remote("qr") })
                content.addView(toolCard(
                    android.R.drawable.ic_menu_edit,
                    "OCR — Photo to Text",
                    "Read text from a photo on " +
                        "this phone; Copy saves it " +
                        "as a synced note") {
                    remote("ocr") })
                content.addView(toolCard(
                    android.R.drawable.ic_menu_edit,
                    "Notes",
                    "Notes sync with the connected " +
                        "Mac/PC over local network " +
                        "— no cloud") {
                    remote("notes") })
                content.addView(toolCard(
                    R.drawable.pdf_symbol, "PDF Tool",
                    "Compress PDF to your Custom " +
                        "KB size — works offline") {
                    startActivity(Intent(this,
                        ToolsActivity::class.java)
                        .putExtra("mode", "pdf")) })
                content.addView(toolCard(
                    R.drawable.image_symbol,
                    "Image Tool",
                    "Compress and resize images " +
                        "to Custom KB — works " +
                        "offline") {
                    startActivity(Intent(this,
                        ImageToolActivity::class.java)) })
            }
        }
    }
}
