package com.rn.twindesk

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout

/**
 * Bottom nav (rn): Dashboard, Tools, Browser, Settings
 * — isi order mein chaar tab. Tools ke andar PDF Tool /
 * Image Tool; Browser aur Settings usi window ke
 * section mein khulte hain. Upar alag Settings gear
 * nahi hai. Nav kabhi connection par nirbhar nahi.
 */
object BottomNav {
    fun build(activity: Activity, active: String,
              onDashboard: () -> Unit,
              onTools: () -> Unit,
              onBrowser: () -> Unit,
              onSettings: () -> Unit): LinearLayout {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        fun rounded(fill: Int, r: Int, stroke: Int) =
            GradientDrawable().apply {
                setColor(fill); cornerRadius = dp(r).toFloat()
                setStroke(dp(1), stroke)
            }
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(AppTheme.bg(activity))
            setPadding(dp(12), dp(8), dp(12), dp(12))
        }
        val items = listOf(
            Triple("dashboard", "Dashboard", onDashboard),
            Triple("tools", "Tools", onTools),
            Triple("browser", "Browser", onBrowser),
            Triple("settings", "Settings", onSettings))
        items.forEachIndexed { i, (key, text, click) ->
            val selected = key == active
            bar.addView(Button(activity).apply {
                this.text = text; isAllCaps = false
                // Chaar tab barabar chaudi (weight 1f);
                // Button ki default minWidth alignment
                // bigaadti, isliye 0. Text chhota taaki
                // Dashboard/Settings cut na hon.
                minWidth = 0; minimumWidth = 0
                textSize = 12.5f; maxLines = 1
                gravity = Gravity.CENTER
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
                setPadding(dp(4), dp(10), dp(4), dp(10))
                setOnClickListener { click() }
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    .apply { if (i > 0) leftMargin = dp(8) }
            })
        }
        return bar
    }
}
