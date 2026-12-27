package com.rn.twindesk

import android.content.Context
import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View

/**
 * Theme (v6.05 rn): Dark / Light asal mein poora app
 * badalta hai — Dashboard, Tools, Settings, panels sab
 * yahin se rang lete hain. Choice prefs mein save,
 * restart ke baad bhi wahi theme. Default Dark
 * (purana design).
 */
object AppTheme {
    fun isDark(ctx: Context): Boolean =
        Hub.prefs(ctx).getBoolean("theme_dark", true)

    fun setDark(ctx: Context, dark: Boolean) {
        Hub.prefs(ctx).edit().putBoolean("theme_dark", dark)
            .apply()
    }

    private fun c(ctx: Context, dark: String, light: String) =
        Color.parseColor(if (isDark(ctx)) dark else light)

    fun bg(ctx: Context) = c(ctx, "#050B18", "#F1F5F9")
    fun card(ctx: Context) = c(ctx, "#101E36", "#FFFFFF")
    fun card2(ctx: Context) = c(ctx, "#16263F", "#E8EEF7")
    fun ink(ctx: Context) = c(ctx, "#F2F6FF", "#0F172A")
    fun muted(ctx: Context) = c(ctx, "#93A4C3", "#475569")
    fun teal(ctx: Context) = c(ctx, "#2DD4BF", "#0F766E")
    fun onPrimary(ctx: Context) = c(ctx, "#04211C", "#FFFFFF")
    fun blue(ctx: Context) = c(ctx, "#7DD3FC", "#0284C7")
    fun green(ctx: Context) = c(ctx, "#22C55E", "#16A34A")
    fun amber(ctx: Context) = c(ctx, "#F59E0B", "#D97706")
    fun red(ctx: Context) = c(ctx, "#F87171", "#DC2626")
    fun stroke(ctx: Context) = c(ctx, "#2A3F5F", "#C3D0E4")
    fun strokeSoft(ctx: Context) = c(ctx, "#22375A", "#D3DEEE")
    fun stroke2(ctx: Context) = c(ctx, "#2B4166", "#B6C6DE")
    fun pillBg(ctx: Context) = c(ctx, "#13233F", "#E2E8F0")
    fun greenBg(ctx: Context) = c(ctx, "#052E16", "#DCFCE7")
    fun greenInk(ctx: Context) = c(ctx, "#6EE7B7", "#15803D")
    fun greenStroke(ctx: Context) = c(ctx, "#14532D", "#86EFAC")
    fun indigoBg(ctx: Context) = c(ctx, "#1E1B4B", "#E0E7FF")
    fun indigoStroke(ctx: Context) = c(ctx, "#3730A3", "#A5B4FC")
    fun indigoInk(ctx: Context) = c(ctx, "#A5B4FC", "#4338CA")
    fun skyBg(ctx: Context) = c(ctx, "#0C2A3E", "#E0F2FE")
    fun panelBg(ctx: Context) = c(ctx, "#0B1830", "#EFF6FF")
    fun dangerBg(ctx: Context) = c(ctx, "#2A0E12", "#FEE2E2")
    fun dangerStroke(ctx: Context) = c(ctx, "#7F1D1D", "#FCA5A5")
    fun dangerInk(ctx: Context) = c(ctx, "#FCA5A5", "#B91C1C")
    fun track(ctx: Context) = c(ctx, "#1E293B", "#E2E8F0")
    fun liveBg(ctx: Context) = c(ctx, "#04211C", "#CCFBF1")
    fun estimate(ctx: Context) = c(ctx, "#93C5FD", "#2563EB")
    fun chipStroke(ctx: Context) = c(ctx, "#60A5FA", "#2563EB")
    fun fieldBg(ctx: Context) = c(ctx, "#0F172A", "#FFFFFF")
    fun fieldStroke(ctx: Context) = c(ctx, "#334155", "#94A3B8")
    fun statCpu(ctx: Context) = c(ctx, "#818CF8", "#4F46E5")
    fun statGpu(ctx: Context) = c(ctx, "#A78BFA", "#7C3AED")
    fun statRam(ctx: Context) = c(ctx, "#34D399", "#059669")
    fun statDisk(ctx: Context) = c(ctx, "#FBBF24", "#D97706")
    fun selectedStroke(ctx: Context) =
        c(ctx, "#818CF8", "#6366F1")
    fun skyStroke(ctx: Context) = c(ctx, "#38BDF8", "#0284C7")

    fun dialogTheme(ctx: Context): Int =
        if (isDark(ctx))
            android.R.style.Theme_Material_Dialog_Alert
        else
            android.R.style.Theme_Material_Light_Dialog_Alert

    fun applyWindow(activity: Activity) {
        val bg = bg(activity)
        val window = activity.window
        window.setBackgroundDrawable(ColorDrawable(bg))
        window.statusBarColor = bg
        window.navigationBarColor = bg
        // Full screen status bar ke neeche se (rn):
        // status bar apni jagah rahe, uske neeche ki
        // poori screen app ki ho — content status bar
        // ke peeche na jaye aur upar/neeche khaali
        // patti bhi na bache. Decor system bars ke
        // andar fit rehta hai, isliye Browser ke
        // Home/Temp/Save notch se takrate nahi.
        window.clearFlags(
            android.view.WindowManager.LayoutParams
                .FLAG_FULLSCREEN or
            android.view.WindowManager.LayoutParams
                .FLAG_LAYOUT_NO_LIMITS)
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(true)
        }
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            if (isDark(activity)) 0
            else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
    }
}
