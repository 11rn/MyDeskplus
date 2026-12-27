package com.rn.twindesk

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.app.AlertDialog
import android.widget.Button
import android.widget.ImageView
import android.widget.Toast
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Tools (v6.05 rn, Mac jaisa): PDF Tool + Image Tool ek
 * hi "Tools" ke andar. Dono tool offline aur disconnected
 * par bhi chalte hain — yahan sirf dono ke option hain,
 * asal kaam unki apni screen par pehle jaisa hi hai.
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
                        VoiceKind.TOOLS -> Toast.makeText(
                            this, "Tools khula hai",
                            Toast.LENGTH_SHORT).show()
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppTheme.applyWindow(this@ToolsHubActivity)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(20))
            setBackgroundColor(bg)
        }
        col.addView(label("Tools", 26f, ink, true))
        col.addView(label(
            "PDF Tool and Image Tool — both work offline, " +
                "even while disconnected.", 13f, muted).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(4) }
        })
        // AI Chat + Voice row (v1.0.9).
        val aiRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(14) }
        }
        fun aiBtn(text: String, desc: String,
                  click: () -> Unit) =
            Button(this).apply {
                this.text = text; isAllCaps = false
                textSize = 14f
                contentDescription = desc
                setTextColor(ink)
                background = rounded(card2, 14,
                    AppTheme.stroke(this@ToolsHubActivity))
                setPadding(dp(10), dp(8), dp(10), dp(8))
                setOnClickListener { click() }
            }
        aiRow.addView(aiBtn("AI Chat",
            "AI Chat — internet required") {
            AiChat.show(this@ToolsHubActivity)
        }.apply {
            layoutParams =
                LinearLayout.LayoutParams(0, -2, 1f)
        })
        aiRow.addView(aiBtn("\uD83C\uDFA4 Voice",
            "Voice control — bolkar command do") {
            startVoice()
        }.apply {
            layoutParams =
                LinearLayout.LayoutParams(0, -2, 1f)
                    .apply { leftMargin = dp(8) }
        })
        col.addView(aiRow)
        col.addView(toolCard(R.drawable.pdf_symbol, "PDF Tool",
            "Compress PDF to your Custom KB size") {
            startActivity(Intent(this, ToolsActivity::class.java)
                .putExtra("mode", "pdf"))
        })
        col.addView(toolCard(R.drawable.image_symbol, "Image Tool",
            "Compress and resize images to Custom KB") {
            startActivity(Intent(this,
                ImageToolActivity::class.java))
        })
        // v1.0.9 naye Tools: connected Mac/PC ke saath.
        col.addView(toolCard(
            android.R.drawable.ic_media_play,
            "Presentation Remote",
            "Next / Previous / Start / Stop on the " +
                "connected Mac/PC") {
            startActivity(Intent(this,
                RemoteToolsActivity::class.java)
                .putExtra("mode", "presentation"))
        })
        col.addView(toolCard(
            android.R.drawable.ic_menu_camera,
            "Phone Camera",
            "Phone camera inside MyDesk on the " +
                "connected Mac/PC (not a system webcam)") {
            startActivity(Intent(this,
                RemoteToolsActivity::class.java)
                .putExtra("mode", "camera"))
        })
        col.addView(toolCard(
            android.R.drawable.ic_menu_search,
            "Universal Search",
            "Search files on Phone, Mac and PC " +
                "together, with device and folder") {
            startActivity(Intent(this,
                RemoteToolsActivity::class.java)
                .putExtra("mode", "search"))
        })
        col.addView(toolCard(
            android.R.drawable.ic_menu_edit,
            "Notes",
            "Notes sync with the connected Mac/PC " +
                "over local network — no cloud") {
            startActivity(Intent(this,
                RemoteToolsActivity::class.java)
                .putExtra("mode", "notes"))
        })
        col.addView(toolCard(
            android.R.drawable.ic_menu_agenda,
            "OCR — Photo to Text",
            "Read text from a photo on this phone; " +
                "Copy saves it as a synced note") {
            startActivity(Intent(this,
                RemoteToolsActivity::class.java)
                .putExtra("mode", "ocr"))
        })
        col.addView(toolCard(
            android.R.drawable.ic_menu_share,
            "QR Code",
            "Make a QR code, or scan one — links " +
                "open inside MyDesk Browser") {
            startActivity(Intent(this,
                RemoteToolsActivity::class.java)
                .putExtra("mode", "qr"))
        })
        col.addView(toolCard(
            android.R.drawable.ic_menu_gallery,
            "Screenshot",
            "One-tap screenshot sent to the " +
                "connected Mac/PC") {
            startActivity(Intent(this,
                RemoteToolsActivity::class.java)
                .putExtra("mode", "screenshot"))
        })

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
        }
        // v1.0.5 (rn): upar wala section slide hokar aaye,
        // neeche Dashboard/Tools fixed rahe (hile nahi).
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
            contentScroll.animate().translationX(0f)
                .setDuration(220).start()
        }
        root.addView(BottomNav.build(this, "tools",
            onDashboard = { goDashboard() },
            onTools = { },
            onBrowser = { goMain("open_browser") },
            onSettings = { goMain("open_settings") }))
        setContentView(root)
    }
}
