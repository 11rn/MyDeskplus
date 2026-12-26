package com.rn.twindesk

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Accessibility screenshot fallback preview.
 *
 * MediaProjection ka Allow prompt phone par kabhi-kabhi dikhta hi
 * nahi (notification permission off, Android 14+ full-screen intent
 * restricted, background activity launch block, OEM battery) — rn
 * ne confirm kiya prompt aaya hi nahi tha, isliye Mac preview
 * blank raha jabki control (Accessibility) chal raha tha.
 *
 * Ye fallback LiveControlService.takeScreenshot se frame lekar
 * wahi `mirror_frame` bhejta hai jo MediaProjection bhejta hai,
 * bas dheema (lagbhag 2 frame/second). MediaProjection shuru hote
 * hi ye khud band ho jata hai — asal tez preview wahi hai.
 */
object AccessibilityMirror {

    private const val TAG = "MyDeskA11yMirror"
    // takeScreenshot is throttled by Android (error code 3 if
    // called too often, stricter on ColorOS): 1 frame/second
    // is the safe pace; faster calls fail and preview stalls.
    private const val FRAME_GAP_MS = 1000L

    private val running = AtomicBoolean(false)
    private val handler = Handler(Looper.getMainLooper())
    private val sendExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mydesk-a11y-mirror-send").apply { isDaemon = true }
    }
    @Volatile private var appCtx: Context? = null
    @Volatile private var framesSent = 0L
    @Volatile private var failures = 0
    @Volatile private var lastFailureStatusAt = 0L
    private var tick: Runnable? = null

    fun isRunning(): Boolean = running.get()

    /** Fallback shuru karo (agar Accessibility on hai). */
    fun start(ctx: Context, reason: String): Boolean {
        appCtx = ctx.applicationContext
        if (MirrorService.isRunning()) return false
        val service = LiveControlService.instance
        if (service == null) {
            Log.w(TAG, "Accessibility is off — fallback cannot run")
            sendStatus("error",
                "To preview the phone screen, open MyDesk on the phone " +
                "and tap Allow in the prompt. With " +
                "Accessibility (Live Control) on, a slower preview " +
                "works even without Allow.")
            return false
        }
        if (!running.compareAndSet(false, true)) return true
        framesSent = 0
        failures = 0
        AppState.setMirror("fallback", "accessibility")
        AppState.setLiveStatus(
            "Phone screen is showing on the Mac (Accessibility preview)")
        Log.i(TAG, "Accessibility fallback preview started: $reason")
        sendStatus("fallback",
            "Preview is coming via Accessibility (slower). For a " +
            "faster preview, open MyDesk on the phone, tap " +
            "Allow in the prompt.")
        schedule(0L)
        return true
    }

    fun stop(notifyDesktop: Boolean = true, reason: String = "stopped") {
        if (!running.getAndSet(false)) return
        tick?.let { handler.removeCallbacks(it) }
        tick = null
        Log.i(TAG, "Accessibility fallback preview stopped ($reason)")
        if (AppState.mirrorMode == "accessibility")
            AppState.setMirror(reason, "")
        if (notifyDesktop) sendStatus(reason, null)
    }

    private fun schedule(delayMs: Long) {
        val r = Runnable { captureOnce() }
        tick = r
        handler.postDelayed(r, delayMs)
    }

    private fun captureOnce() {
        if (!running.get()) return
        // MediaProjection aa gaya to fallback ki zaroorat nahi.
        if (MirrorService.isRunning()) {
            stop(notifyDesktop = false, reason = "started")
            return
        }
        val service = LiveControlService.instance
        if (service == null) {
            stop(notifyDesktop = false, reason = "error")
            sendStatus("error",
                "Accessibility (Live Control) turned off — open MyDesk " +
                "on the phone and tap Allow in the prompt, " +
                "or turn on Allow Live Control in Settings.")
            return
        }
        val startedAt = System.currentTimeMillis()
        service.takeScreenshotJpeg { jpeg, width, height, error ->
            if (!running.get()) return@takeScreenshotJpeg
            if (jpeg != null && jpeg.isNotEmpty()) {
                sendFrame(jpeg, width, height)
                failures = 0
            } else {
                failures++
                Log.w(TAG, "Fallback frame failed ($failures): $error")
                val now = System.currentTimeMillis()
                if (failures >= 3 && now - lastFailureStatusAt > 10000L) {
                    lastFailureStatusAt = now
                    sendStatus("error",
                        "Preview frame could not be captured: " +
                        "${error ?: "unknown"}. Open MyDesk on the " +
                        "phone and tap Allow in the prompt.")
                }
            }
            val elapsed = System.currentTimeMillis() - startedAt
            schedule((FRAME_GAP_MS - elapsed).coerceAtLeast(250L))
        }
    }

    private fun sendFrame(jpeg: ByteArray, width: Int, height: Int) {
        val ctx = appCtx ?: return
        val at = System.currentTimeMillis()
        sendExecutor.execute {
            try {
                if (!running.get()) return@execute
                val payload = JSONObject()
                    .put("image", Base64.encodeToString(jpeg, Base64.NO_WRAP))
                    .put("width", width)
                    .put("height", height)
                    .put("at", at)
                    .put("session", AppState.mirrorSession)
                    .put("mode", "accessibility")
                val result = Hub.sendCommandDetailed(
                    ctx, "desktop", "mirror_frame", payload,
                    connectTimeoutMs = 2500, readTimeoutMs = 3000)
                if (result is Hub.Result.Err) {
                    Log.w(TAG, "Fallback frame not delivered: " +
                        result.message)
                } else {
                    framesSent++
                    if (framesSent == 1L) {
                        Log.i(TAG, "First Accessibility frame delivered")
                        sendStatus("fallback",
                            "Preview is coming via Accessibility " +
                            "(slower). For a faster preview, open " +
                            "MyDesk on the phone, tap \"Show phone " +
                            "screen on Mac\" and Allow.")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Sending fallback frame failed", e)
            }
        }
    }

    private fun sendStatus(status: String, message: String?) {
        val ctx = appCtx ?: return
        val session = AppState.mirrorSession
        sendExecutor.execute {
            try {
                val payload = JSONObject()
                    .put("status", status).put("state", status)
                    .put("session", session)
                    .put("mode", "accessibility")
                if (!message.isNullOrBlank()) payload.put("message", message)
                Hub.sendCommandDetailed(ctx, "desktop", "mirror_status",
                    payload)
            } catch (e: Exception) {
                Log.e(TAG, "Sending fallback status failed", e)
            }
        }
    }
}
