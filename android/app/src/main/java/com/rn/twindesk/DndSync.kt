package com.rn.twindesk

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import java.util.UUID
import kotlin.concurrent.thread

/**
 * Do Not Disturb sync — teeno device ek saath (rn,
 * v1.0.9): phone par DND on/off ho (system Quick
 * Settings se ya MyDesk Settings ke switch se) to
 * Mac + Windows PC dono ko `dnd_state` jaata hai;
 * Mac/PC se `dnd_toggle`/`dnd_state` aaye to phone
 * par lagta hai aur dusre device ko aage bhej diya
 * jaata hai, taaki teeno ek hi haalat mein rahein.
 *
 * Asal system DND badalne ke liye Android
 * NotificationManager ki DND policy access
 * permission chahiye (Settings > Do Not Disturb
 * access > MyDesk Plus). Permission na ho to jhootha
 * success kabhi nahi: sirf MyDesk ki apni
 * notification awaaz band hoti hai (silent channel,
 * fallback), system DND off hi rehta hai, aur
 * message/status/report mein ye saaf likha jaata
 * hai. Permission baad mein mil jaye to fallback
 * khud asal system DND mein badal jaata hai.
 *
 * Protocol (Mac/PC ke liye):
 *  - Phone bhejta hai: action `dnd_state`, data
 *    {on, enabled, dnd, doNotDisturb, systemDnd,
 *     fallback, permissionGranted, source:"phone",
 *     origin:"phone"|"mac"|"pc", id, at}.
 *  - Phone maanta hai: `dnd_toggle`, `dnd_set`,
 *    `dnd_state`, `set_dnd`, `do_not_disturb`,
 *    `dnd_sync`; on/enabled/dnd/value/state field,
 *    field na ho to toggle (ulta).
 *  - Jawab: origin device ko `dnd_result`
 *    {ok, on, systemDnd, fallback,
 *     permissionGranted, message, id}; dusre device
 *    ko wahi `dnd_state` aage.
 *  - Device report (har second, Mac + PC) mein bhi
 *    dnd/dndOn/doNotDisturb/systemDnd/dndFallback/
 *    dndPermissionGranted jaate hain.
 *  - Loop rok: har sync ka id yaad rehta hai; wahi
 *    id wapas aaye to ignore. Origin "phone" wala
 *    echo bhi ignore.
 */
object DndSync {

    private const val TAG = "MyDeskDnd"
    const val SILENT_CHANNEL_ID = "mydesk_dnd_silent"
    private const val PREF_FALLBACK = "dnd_fallback_silent"

    val ACTIONS = setOf(
        "dnd_toggle", "dnd_set", "dnd_state",
        "set_dnd", "do_not_disturb", "dnd_sync")

    data class State(
        val systemOn: Boolean,
        val fallbackOn: Boolean,
        val permissionGranted: Boolean
    ) {
        /** Switch/sync wali haalat: system DND ya
         *  fallback (app-only silence) — dono mein
         *  se koi bhi on ho to DND on maana jaata
         *  hai, par systemOn alag se hamesha sach
         *  batata hai. */
        val effectiveOn: Boolean get() = systemOn || fallbackOn
    }

    data class Result(
        /** true = maangi gayi haalat asal system
         *  DND mein lag gayi. Fallback-only par
         *  false — jhootha success nahi. */
        val ok: Boolean,
        val state: State,
        val message: String
    )

    private val lock = Any()
    @Volatile private var lastSystemOn: Boolean? = null
    @Volatile private var suppressCheckUntil = 0L
    @Volatile private var lastBroadcastAt = 0L
    @Volatile private var lastBroadcastEffective: Boolean? = null
    @Volatile private var lastUpgradeAttemptAt = 0L
    private val seenIds = ArrayDeque<String>()

    // ------------------------------------------------ state

    private fun nm(ctx: Context): NotificationManager? =
        ctx.getSystemService(NotificationManager::class.java)

    fun permissionGranted(ctx: Context): Boolean = try {
        nm(ctx)?.isNotificationPolicyAccessGranted == true
    } catch (_: Exception) { false }

    fun systemOn(ctx: Context): Boolean {
        val filter = try {
            nm(ctx)?.currentInterruptionFilter
                ?: NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        } catch (_: Exception) {
            NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        }
        if (filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN) {
            return filter !=
                NotificationManager.INTERRUPTION_FILTER_ALL
        }
        // Kuch OEM par filter UNKNOWN aata hai; tab
        // system zen_mode padho (0 = off, baaki = on).
        return try {
            Settings.Global.getInt(
                ctx.contentResolver, "zen_mode", 0) != 0
        } catch (_: Exception) { false }
    }

    fun fallbackOn(ctx: Context): Boolean =
        Hub.prefs(ctx).getBoolean(PREF_FALLBACK, false)

    private fun setFallback(ctx: Context, on: Boolean) {
        Hub.prefs(ctx).edit()
            .putBoolean(PREF_FALLBACK, on).apply()
        if (on) ensureSilentChannel(ctx)
    }

    fun state(ctx: Context): State = State(
        systemOn = systemOn(ctx),
        fallbackOn = fallbackOn(ctx),
        permissionGranted = permissionGranted(ctx))

    /** Settings row ke neeche asal haalat, saaf shabdon mein. */
    fun statusText(ctx: Context): String {
        val s = state(ctx)
        return when {
            s.systemOn ->
                "On — phone, Mac and PC stay in sync"
            s.fallbackOn ->
                "App notifications silent only — system " +
                    "DND is OFF. Allow Do Not Disturb " +
                    "access for full DND."
            !s.permissionGranted ->
                "Off — Allow Do Not Disturb access so " +
                    "MyDesk can turn system DND on/off"
            else ->
                "Off — phone, Mac and PC stay in sync"
        }
    }

    fun addToReport(ctx: Context, obj: JSONObject): JSONObject {
        val s = state(ctx)
        return obj
            .put("dnd", s.effectiveOn)
            .put("dndOn", s.effectiveOn)
            .put("doNotDisturb", s.effectiveOn)
            .put("systemDnd", s.systemOn)
            .put("dndFallback", s.fallbackOn)
            .put("dndPermissionGranted", s.permissionGranted)
    }

    // ------------------------------------------------ apply

    /**
     * Phone par DND lagao. Caller broadcast alag se
     * karta hai (applyFromPhone / applyFromRemote /
     * system-change), taaki origin ko echo na jaye.
     */
    fun apply(ctx: Context, on: Boolean): Result =
        synchronized(lock) { applyLocked(ctx, on) }

    private fun applyLocked(ctx: Context, on: Boolean): Result {
        val permission = permissionGranted(ctx)
        var ok = false
        var message: String
        if (on) {
            if (permission) {
                var threw: String? = null
                try {
                    nm(ctx)?.setInterruptionFilter(
                        NotificationManager
                            .INTERRUPTION_FILTER_PRIORITY)
                } catch (e: Exception) {
                    threw = e.message
                    Log.w(TAG, "setInterruptionFilter on failed", e)
                }
                // Filter badalna kuch phone par ek pal
                // leta hai; utni der system-change check
                // purani haalat ko "bahar se badla"
                // samajhkar ulta broadcast na kare.
                suppressCheckUntil =
                    System.currentTimeMillis() + 2_500L
                lastSystemOn = true
                if (systemOn(ctx)) {
                    setFallback(ctx, false)
                    ok = true
                    message = "Do Not Disturb on"
                } else {
                    setFallback(ctx, true)
                    message = "System Do Not Disturb did " +
                        "not turn on" +
                        (threw?.let { " ($it)" } ?: "") +
                        ". Only MyDesk notifications are " +
                        "silent — check Do Not Disturb " +
                        "access for MyDesk Plus in phone " +
                        "Settings."
                }
            } else {
                setFallback(ctx, true)
                message = "Do Not Disturb access is not " +
                    "allowed for MyDesk Plus, so system " +
                    "DND is still OFF. Only MyDesk " +
                    "notifications are silent. Allow it: " +
                    "phone Settings > Do Not Disturb " +
                    "access > MyDesk Plus."
            }
        } else {
            setFallback(ctx, false)
            if (!systemOn(ctx)) {
                ok = true
                message = "Do Not Disturb off"
            } else if (permission) {
                var threw: String? = null
                try {
                    nm(ctx)?.setInterruptionFilter(
                        NotificationManager
                            .INTERRUPTION_FILTER_ALL)
                } catch (e: Exception) {
                    threw = e.message
                    Log.w(TAG, "setInterruptionFilter off failed", e)
                }
                suppressCheckUntil =
                    System.currentTimeMillis() + 2_500L
                lastSystemOn = false
                if (!systemOn(ctx)) {
                    ok = true
                    message = "Do Not Disturb off"
                } else {
                    message = "System Do Not Disturb did " +
                        "not turn off" +
                        (threw?.let { " ($it)" } ?: "") +
                        ". Turn it off from the phone's " +
                        "Quick Settings."
                }
            } else {
                message = "System Do Not Disturb is ON " +
                    "and MyDesk Plus has no Do Not " +
                    "Disturb access, so it cannot turn " +
                    "it off. Turn it off from Quick " +
                    "Settings, or allow access: phone " +
                    "Settings > Do Not Disturb access " +
                    "> MyDesk Plus."
            }
        }
        val s = state(ctx)
        if (lastSystemOn == null) lastSystemOn = s.systemOn
        AppState.setLiveStatus(message)
        AppState.notifyChanged()
        return Result(ok, s, message)
    }

    /** Phone ke switch se: lagao + Mac/PC dono ko bhejo. */
    fun applyFromPhone(ctx: Context, on: Boolean): Result {
        val result = apply(ctx, on)
        broadcast(ctx, origin = "phone", exclude = null)
        return result
    }

    /**
     * Mac/PC se aaya DND. True = command yahin
     * sambhala. Origin ko `dnd_result` jawab, dusre
     * device ko `dnd_state` aage — teeno ek saath.
     */
    fun applyFromRemote(
        ctx: Context, source: String,
        action: String, data: JSONObject
    ): Boolean {
        if (action !in ACTIONS) return false
        val origin = data.optString("origin")
            .ifBlank { data.optString("source") }
            .lowercase()
        if (origin == "phone") {
            Log.i(TAG, "DND echo from phone ignored")
            return true
        }
        val id = data.optString("id")
            .ifBlank { data.optString("syncId") }
        synchronized(lock) {
            if (id.isNotBlank() && seenIds.contains(id)) {
                Log.i(TAG, "DND sync id already seen, ignored")
                return true
            }
            if (id.isNotBlank()) rememberIdLocked(id)
        }
        val before = state(ctx)
        val target = parseOn(data) ?: !before.effectiveOn
        val result = apply(ctx, target)
        // Haalat pehle se wahi thi aur abhi-abhi wahi
        // broadcast gaya tha: dusre device ko dobara
        // bhejkar loop mat banao. Jawab phir bhi do.
        val unchanged = before.effectiveOn == target &&
            result.state.effectiveOn == target
        val recentSame = lastBroadcastEffective == target &&
            System.currentTimeMillis() - lastBroadcastAt < 15_000L
        if (!(unchanged && recentSame)) {
            broadcast(
                ctx,
                origin = origin.ifBlank { source },
                exclude = source,
                reuseId = id.ifBlank { null })
        }
        sendResult(ctx, source, result, id)
        return true
    }

    private fun parseOn(data: JSONObject): Boolean? {
        for (key in listOf(
                "on", "enabled", "dnd", "doNotDisturb",
                "value", "state")) {
            if (!data.has(key) || data.isNull(key)) continue
            return when (val v = data.opt(key)) {
                is Boolean -> v
                is Number -> v.toInt() != 0
                is String -> when (v.trim().lowercase()) {
                    "true", "on", "1", "yes" -> true
                    "false", "off", "0", "no" -> false
                    else -> null
                }
                else -> null
            }
        }
        return null
    }

    // ------------------------------------------------ broadcast

    private fun rememberIdLocked(id: String) {
        if (!seenIds.contains(id)) {
            seenIds.addLast(id)
            while (seenIds.size > 32) seenIds.removeFirst()
        }
    }

    private fun payload(
        ctx: Context, origin: String, id: String
    ): JSONObject {
        val s = state(ctx)
        return JSONObject()
            .put("on", s.effectiveOn)
            .put("enabled", s.effectiveOn)
            .put("dnd", s.effectiveOn)
            .put("doNotDisturb", s.effectiveOn)
            .put("systemDnd", s.systemOn)
            .put("fallback", s.fallbackOn)
            .put("permissionGranted", s.permissionGranted)
            .put("source", "phone")
            .put("origin", origin)
            .put("id", id)
            .put("at", System.currentTimeMillis())
    }

    /**
     * `dnd_state` paired Mac/PC ko (exclude wala
     * chhodkar). Network blocking hai, isliye apne
     * thread par; nateeja live status mein sach ke
     * saath — pahuncha to "synced", na pahuncha to
     * device ka naam lekar wajah.
     */
    fun broadcast(
        ctx: Context, origin: String, exclude: String?,
        reuseId: String? = null
    ) {
        val appCtx = ctx.applicationContext
        val id = reuseId ?: UUID.randomUUID().toString()
        synchronized(lock) { rememberIdLocked(id) }
        val data = payload(appCtx, origin, id)
        val effective = data.optBoolean("on")
        lastBroadcastAt = System.currentTimeMillis()
        lastBroadcastEffective = effective
        thread(name = "mydesk-dnd-sync") {
            val targets = mutableListOf<Pair<String, String>>()
            if (exclude != "mac" && Hub.hasValidPin(appCtx))
                targets.add("mac" to "MacBook")
            if (exclude != "pc" && Hub.hasValidPcPin(appCtx))
                targets.add("pc" to "Windows PC")
            if (targets.isEmpty()) {
                if (exclude == null) {
                    AppState.setLiveStatus(
                        "Do Not Disturb " +
                            (if (effective) "on" else "off") +
                            " on this phone. No Mac or " +
                            "Windows PC is paired to sync to.")
                    AppState.notifyChanged()
                }
                return@thread
            }
            val failed = mutableListOf<String>()
            for ((device, label) in targets) {
                val r = try {
                    UniversalSearch.sendToDesktop(
                        appCtx, device, "dnd_state", data)
                } catch (e: Exception) {
                    Hub.Result.Err(e.message ?: "send failed")
                }
                if (r is Hub.Result.Err) {
                    failed.add(label)
                    Log.w(TAG, "dnd_state to $device failed: ${r.message}")
                }
            }
            val base = "Do Not Disturb " +
                (if (effective) "on" else "off")
            AppState.setLiveStatus(
                if (failed.isEmpty())
                    "$base — synced to " +
                        targets.joinToString(" + ") { it.second }
                else
                    "$base on this phone, but sync to " +
                        failed.joinToString(" + ") +
                        " did not reach. It will sync " +
                        "when that device reconnects.")
            AppState.notifyChanged()
        }
    }

    private fun sendResult(
        ctx: Context, source: String,
        result: Result, id: String
    ) {
        val appCtx = ctx.applicationContext
        val s = result.state
        val data = JSONObject()
            .put("ok", result.ok)
            .put("on", s.effectiveOn)
            .put("enabled", s.effectiveOn)
            .put("dnd", s.effectiveOn)
            .put("systemDnd", s.systemOn)
            .put("fallback", s.fallbackOn)
            .put("permissionGranted", s.permissionGranted)
            .put("message", result.message)
            .put("source", "phone")
            .put("id", id)
            .put("at", System.currentTimeMillis())
        thread(name = "mydesk-dnd-result") {
            try {
                UniversalSearch.sendToDesktop(
                    appCtx, source, "dnd_result", data)
            } catch (e: Exception) {
                Log.w(TAG, "dnd_result to $source failed", e)
            }
        }
    }

    // ------------------------------------------------ system change

    /**
     * Phone ka system DND bahar se badla ho (Quick
     * Settings / schedule / dusri app) to Mac/PC ko
     * sync karo. Broadcast receiver, Notification
     * Listener callback aur har-second device-report
     * tick — teeno yahin aate hain; asal badlav ek
     * hi baar broadcast hota hai.
     */
    fun checkSystemChanged(ctx: Context) {
        val appCtx = ctx.applicationContext
        var broadcastNeeded = false
        synchronized(lock) {
            // Permission baad mein mili aur fallback
            // chal raha tha: asal system DND lagao.
            if (fallbackOn(appCtx) &&
                permissionGranted(appCtx) &&
                !systemOn(appCtx) &&
                System.currentTimeMillis() > suppressCheckUntil &&
                System.currentTimeMillis() -
                    lastUpgradeAttemptAt > 30_000L
            ) {
                lastUpgradeAttemptAt =
                    System.currentTimeMillis()
                val r = applyLocked(appCtx, true)
                if (r.ok) broadcastNeeded = true
            }
            val cur = systemOn(appCtx)
            val last = lastSystemOn
            if (last == null) {
                lastSystemOn = cur
            } else if (cur != last) {
                if (System.currentTimeMillis() <
                        suppressCheckUntil) {
                    // Hamare apne apply ka settle time;
                    // agle check mein asal haalat pakdi
                    // jayegi.
                    return
                }
                lastSystemOn = cur
                // System DND khud on/off hua: fallback
                // ki zaroorat khatm (on par system hi
                // kaafi, off par user ne band kiya).
                if (fallbackOn(appCtx)) setFallback(appCtx, false)
                broadcastNeeded = true
                AppState.setLiveStatus(
                    "Do Not Disturb " +
                        (if (cur) "on" else "off") +
                        " on this phone — syncing to " +
                        "Mac and PC")
                AppState.notifyChanged()
            }
        }
        if (broadcastNeeded)
            broadcast(appCtx, origin = "phone", exclude = null)
    }

    // ------------------------------------------------ silent channel

    /**
     * Fallback (permission nahi): MyDesk ki apni
     * notification bina awaaz/vibration ke. Channel
     * banne ke baad uski awaaz badli nahi ja sakti,
     * isliye alag silent channel hai aur notification
     * wahi se jaati hai jab tak fallback on hai.
     * Find Phone isse bahar hai (ring karna hi uska
     * kaam hai).
     */
    fun ensureSilentChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val manager = nm(ctx) ?: return
            if (manager.getNotificationChannel(
                    SILENT_CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        SILENT_CHANNEL_ID,
                        "MyDesk (Do Not Disturb)",
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = "MyDesk notifications " +
                            "without sound while Do Not " +
                            "Disturb fallback is on"
                        setSound(null, null)
                        enableVibration(false)
                        setShowBadge(false)
                    })
            }
        } catch (e: Exception) {
            Log.w(TAG, "Silent channel create failed", e)
        }
    }

    /** Fallback on ho to silent channel, warna asal channel. */
    fun channelFor(ctx: Context, requested: String): String {
        if (!fallbackOn(ctx)) return requested
        ensureSilentChannel(ctx)
        return SILENT_CHANNEL_ID
    }
}
