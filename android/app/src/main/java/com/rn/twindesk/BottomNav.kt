package com.rn.twindesk

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout

/**
 * Main bar (rn final design, 28 Dec 2026): EK hi
 * dark glass rounded bar mein Dashboard, Tools,
 * Settings tab AUR right side inbuilt
 * "Search file & settings" field. Alag search bar
 * row nahi, round search button nahi, bottom bar
 * nahi. Browser, AI,
 * Devices, Social aur Files tab permanently
 * delete hain; Browser feature received tab/QR se
 * phir bhi khulta hai, bas uska tab option nahi.
 *
 * Teeno tab barabar chaudaai lete hain, side padding
 * header jaisi 16dp hai taaki bar ke kinare search
 * bar se align rahein. Active tab neela bhara hua
 * saaf dikhta hai. Nav kabhi connection par
 * nirbhar nahi.
 */
object BottomNav {
    val TABS = listOf(
        "dashboard" to "Dashboard",
        "tools" to "Tools",
        "settings" to "Settings")

    /** Category tab keys (ToolsHub ke content wale).
     *  Ab sirf Tools category bachi hai. */
    val CATEGORIES = listOf("tools")

    fun build(activity: Activity, active: String,
              searchView: View? = null,
              onTab: (String) -> Unit): View {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        fun rounded(fill: Int, r: Int, stroke: Int) =
            GradientDrawable().apply {
                setColor(fill); cornerRadius = dp(r).toFloat()
                if (stroke != 0) setStroke(dp(1), stroke)
            }
        // rn final design photo: ek hi dark glass
        // rounded bar; andar teen tab (active neeli
        // pill, safed bold; baaki halka text, koi
        // icon nahi) aur right mein gol inbuilt
        // search field. 360dp par sab fit: tab text
        // single line chhota, search field flex.
        // Light theme mein bar halka card rang.
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(
                AppTheme.panelBg(activity), 26,
                AppTheme.strokeSoft(activity))
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        val weights = mapOf(
            "dashboard" to 0.95f,
            "tools" to 0.55f,
            "settings" to 0.8f)
        TABS.forEach { (key, text) ->
            val selected = key == active
            val btn = Button(activity).apply {
                this.text = text; isAllCaps = false
                minWidth = 0; minimumWidth = 0
                minHeight = 0; minimumHeight = 0
                textSize = 11.5f
                setSingleLine(true); maxLines = 1
                ellipsize =
                    android.text.TextUtils.TruncateAt.END
                includeFontPadding = false
                gravity = Gravity.CENTER
                contentDescription = "$text tab"
                setTextColor(if (selected) Color.WHITE
                    else AppTheme.muted(activity))
                typeface = if (selected)
                    android.graphics.Typeface.DEFAULT_BOLD
                else android.graphics.Typeface.DEFAULT
                background = if (selected)
                    rounded(Color.parseColor("#4F6BFF"), 22, 0)
                else rounded(Color.TRANSPARENT, 22, 0)
                setPadding(dp(4), dp(11), dp(4), dp(11))
                setOnClickListener { onTab(key) }
                layoutParams = LinearLayout.LayoutParams(
                    0, -2, weights[key] ?: 1f)
            }
            bar.addView(btn)
        }
        if (searchView != null) {
            // Wahi EditText dobara paint par reparent:
            // typed query/focus bana rehta hai.
            (searchView.parent as? android.view.ViewGroup)
                ?.removeView(searchView)
            searchView.layoutParams =
                LinearLayout.LayoutParams(0, -2, 1.95f)
                    .apply { leftMargin = dp(4) }
            bar.addView(searchView)
        }
        // Bahari host sirf side alignment (16dp,
        // header jaisa); dikhne wali bar ek hi hai.
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(AppTheme.bg(activity))
            setPadding(dp(16), dp(6), dp(16), dp(8))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
            addView(bar)
        }
    }
}
