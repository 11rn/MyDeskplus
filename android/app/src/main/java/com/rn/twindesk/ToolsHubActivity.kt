package com.rn.twindesk

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.widget.ImageView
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
