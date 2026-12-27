package com.rn.twindesk

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.widget.RemoteViews

/**
 * Asli home-screen widget (v1.0.9): Mac aur PC connected
 * hain ya nahi (green/red dot), saath mein battery/storage
 * jab AppState mein asal data ho — na ho to dash, fake
 * value kabhi nahi. Tap par app khulta hai.
 *
 * Refresh: system har 30 minute (updatePeriodMillis ka
 * minimum) onUpdate bhejta hai; app ke andar connection/
 * battery/storage badalte hi [ensureHook] wala AppState
 * listener turant refresh karta hai, taaki widget purana
 * status na dikhaye. Process band ho to AppState khaali
 * hota hai aur widget sach mein "Not connected" + dash
 * dikhata hai — purana green chipka nahi rehta.
 */
class MyDeskWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        manager: AppWidgetManager,
        ids: IntArray
    ) {
        ids.forEach { id ->
            manager.updateAppWidget(id, buildViews(context))
        }
        lastSignature = signature()
    }

    companion object {
        private val GREEN = Color.parseColor("#22C55E")
        private val RED = Color.parseColor("#F87171")

        @Volatile private var lastSignature: String = ""
        @Volatile private var hookInstalled = false

        /**
         * AppState badalte hi widget refresh — ek hi baar
         * listener lagta hai, MainActivity/SyncService dono
         * bula sakte hain. Signature same ho to kuch nahi
         * hota, isliye baar-baar ke notify par bhi halka hai.
         */
        fun ensureHook(ctx: Context) {
            if (hookInstalled) return
            hookInstalled = true
            val app = ctx.applicationContext
            AppState.addListener { refresh(app) }
            refresh(app)
        }

        /** State badla ho tabhi saare widget dobara banao. */
        fun refresh(ctx: Context) {
            try {
                val sig = signature()
                if (sig == lastSignature) return
                val manager = AppWidgetManager.getInstance(ctx)
                val ids = manager.getAppWidgetIds(
                    ComponentName(ctx, MyDeskWidgetProvider::class.java))
                if (ids.isEmpty()) return
                lastSignature = sig
                ids.forEach { id ->
                    manager.updateAppWidget(id, buildViews(ctx))
                }
            } catch (_: Exception) {
                // Widget refresh fail ho to app ka kaam na ruke.
            }
        }

        private fun signature(): String = listOf(
            AppState.connected, AppState.pcConnected,
            AppState.macBattery, AppState.pcBattery,
            AppState.macStorage, AppState.pcStorage
        ).joinToString("|")

        private fun detailLine(): String {
            fun part(label: String, battery: Int, storage: String): String {
                val bat = if (battery in 0..100) "$battery%" else "\u2014"
                val stor = storage.ifBlank { "\u2014" }
                return "$label battery $bat \u00B7 storage $stor"
            }
            return part("Mac", AppState.macBattery, AppState.macStorage) +
                "\n" +
                part("PC", AppState.pcBattery, AppState.pcStorage)
        }

        private fun buildViews(ctx: Context): RemoteViews {
            val views = RemoteViews(ctx.packageName, R.layout.widget_mydesk)
            val mac = AppState.connected
            val pc = AppState.pcConnected
            views.setTextColor(
                R.id.widget_mac_dot, if (mac) GREEN else RED)
            views.setTextViewText(
                R.id.widget_mac_status,
                if (mac) "Connected" else "Not connected")
            views.setTextColor(
                R.id.widget_pc_dot, if (pc) GREEN else RED)
            views.setTextViewText(
                R.id.widget_pc_status,
                if (pc) "Connected" else "Not connected")
            views.setTextViewText(R.id.widget_detail, detailLine())
            val open = PendingIntent.getActivity(
                ctx, 0,
                Intent(ctx, MainActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE)
            views.setOnClickPendingIntent(R.id.widget_root, open)
            return views
        }
    }
}
