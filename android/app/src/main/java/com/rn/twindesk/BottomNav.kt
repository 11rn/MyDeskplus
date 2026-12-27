package com.rn.twindesk

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout

/**
 * Main tab bar (rn v1.0.9, order rn ne badla):
 * saari category ek hi tab bar mein — Dashboard,
 * Tools, Browser, AI, Devices, Social, Files,
 * Settings (8 tab, isi order mein).
 * Category ke andar alag tab row nahi hai.
 *
 * 8 naam chhoti screen par ek saath saaf nahi aate,
 * isliye bar horizontally scroll hoti hai: har tab
 * apni poori chaudaai leta hai, naam cut/ellipsize
 * nahi hota, aur active tab apne aap dikhai dene
 * wali jagah par scroll ho jata hai. Badi screen par
 * saare tab bina scroll ke aa jate hain.
 * Nav kabhi connection par nirbhar nahi.
 */
object BottomNav {
    val TABS = listOf(
        "dashboard" to "Dashboard",
        "tools" to "Tools",
        "browser" to "Browser",
        "ai" to "AI",
        "devices" to "Devices",
        "social" to "Social",
        "files" to "Files",
        "settings" to "Settings")

    /** Category tab keys (ToolsHub ke content wale),
     *  tab bar wale hi order mein. */
    val CATEGORIES = listOf(
        "tools", "ai", "devices", "social", "files")

    fun build(activity: Activity, active: String,
              onTab: (String) -> Unit): View {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        fun rounded(fill: Int, r: Int, stroke: Int) =
            GradientDrawable().apply {
                setColor(fill); cornerRadius = dp(r).toFloat()
                setStroke(dp(1), stroke)
            }
        // Ek hi line (rn): bar hamesha HORIZONTAL aur
        // wrap-content chaudaai ki — 8 tab screen se
        // zyada chaudi hon to doosri line me nahi
        // girti, HorizontalScrollView me left-right
        // scroll hoti hai. Weight bilkul nahi, warna
        // tab sikud kar naam cut/wrap ho jayega.
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(AppTheme.bg(activity))
            setPadding(dp(12), dp(8), dp(12), dp(12))
            layoutParams = FrameLayout.LayoutParams(-2, -2)
        }
        var activeBtn: Button? = null
        TABS.forEachIndexed { i, (key, text) ->
            val selected = key == active
            val btn = Button(activity).apply {
                this.text = text; isAllCaps = false
                // Naam poora dikhe: minWidth 0 par bhi
                // padding ke saath wrap-content chaudaai,
                // ek line, ellipsize nahi.
                minWidth = 0; minimumWidth = 0
                minHeight = 0; minimumHeight = 0
                textSize = 12.5f
                // Naam ek hi line me poora: singleLine
                // ke baad ellipsize null, taaki naam
                // na kate na doosri line me jaye.
                setSingleLine(true); maxLines = 1
                ellipsize = null
                includeFontPadding = false
                gravity = Gravity.CENTER
                contentDescription = "$text tab"
                setTextColor(if (selected) Color.WHITE
                    else AppTheme.muted(activity))
                typeface = if (selected)
                    android.graphics.Typeface.DEFAULT_BOLD
                else android.graphics.Typeface.DEFAULT
                background = if (selected)
                    rounded(Color.parseColor("#3B82F6"), 12,
                        Color.parseColor("#6366F1"))
                else rounded(AppTheme.card(activity), 12,
                    AppTheme.strokeSoft(activity))
                setPadding(dp(14), dp(10), dp(14), dp(10))
                setOnClickListener { onTab(key) }
                layoutParams = LinearLayout.LayoutParams(-2, -2)
                    .apply { if (i > 0) leftMargin = dp(8) }
            }
            if (selected) activeBtn = btn
            bar.addView(btn)
        }
        val scroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            isVerticalScrollBarEnabled = false
            // fillViewport false: bar ko screen ki
            // chaudaai me sikoda nahi jayega; wo apni
            // asal chaudaai legi aur scroll hogi.
            isFillViewport = false
            setBackgroundColor(AppTheme.bg(activity))
            layoutParams =
                LinearLayout.LayoutParams(-1, -2)
            addView(bar, FrameLayout.LayoutParams(-2, -2))
        }
        // Active tab (jaise Settings/Browser taraf ka)
        // scroll ke bahar na rahe: layout ke baad use
        // beech mein le aao. Dashboard par scroll 0 hi
        // rehta hai.
        scroll.post {
            val b = activeBtn ?: return@post
            val target = (b.left - dp(12)).coerceAtLeast(0)
            if (target > 0) scroll.smoothScrollTo(target, 0)
        }
        return scroll
    }
}
