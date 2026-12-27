package com.rn.twindesk

import android.content.ComponentName
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import java.util.concurrent.Executors

/**
 * Forwards phone notifications to the Mac and exposes the active media
 * sessions (used by SyncService for Now Playing reporting and seek).
 *
 * The user must grant Notification Access for this listener in system
 * settings; without it this service simply never connects.
 */
class NotifListener : NotificationListenerService() {

    /** WhatsApp/Instagram/Facebook notification
     *  history (v1.0.9 rn): phone par bhi naam ke
     *  saath dikhe, sirf Mac par nahi. Class-level
     *  hai taaki Social.kt ise
     *  NotifListener.SocialNotif se use kar sake —
     *  companion ke andar ki nested class bahar se
     *  us naam se nahi milti. */
    data class SocialNotif(
        val app: String, val pkg: String,
        val sender: String, val title: String,
        val text: String, val key: String,
        val at: Long)

    companion object {
        private const val TAG = "MyDeskNotif"

        @Volatile
        var instance: NotifListener? = null
            private set

        fun isConnected(): Boolean = instance != null

        /** Phone par abhi kitne notification khade hain (-1 =
         *  listener juda nahi). Status card/Mac ko dikhta hai
         *  taaki pata chale atka kahan. */
        fun activeCount(): Int = try {
            instance?.activeNotifications?.size ?: -1
        } catch (_: Exception) { -1 }

        /**
         * Mac se reply (rn): notification ke apne Reply
         * action (RemoteInput) se asal jawab bhejo — WhatsApp
         * samet jo app notification se reply deta hai.
         * Return: khaali = gaya, warna saaf wajah.
         */
        fun reply(ctx: Context, key: String,
                  text: String, appPackage: String = "",
                  title: String = "", body: String = ""): String {
            val live = instance ?: return "Notification " +
                "Access is not connected on the phone. " +
                "Allow Notification Access for MyDesk, " +
                "then try again."
            if (text.isBlank()) return "Reply is empty."
            val active = try {
                live.activeNotifications?.toList() ?: emptyList()
            } catch (e: Exception) { emptyList() }
            // v4.10 (rn): key badal/gayab ho jaye to bhi
            // usi app ki replyable notification title/text
            // se dhoondho — saare replyable apps.
            val sbn = active.firstOrNull { it.key == key }
                ?: active.filter {
                    (appPackage.isBlank() ||
                     it.packageName == appPackage) &&
                    replyAction(it) != null }
                    .maxByOrNull {
                        val ex = it.notification.extras
                        val t = ex.getCharSequence(
                            android.app.Notification.EXTRA_TITLE)
                            ?.toString() ?: ""
                        val b = ex.getCharSequence(
                            android.app.Notification.EXTRA_TEXT)
                            ?.toString() ?: ""
                        (if (title.isNotBlank() && t == title) 2 else 0) +
                        (if (body.isNotBlank() && b == body) 2 else 0)
                    }
                ?: return "That notification is no longer " +
                    "on the phone, so the reply could not " +
                    "be sent. Open the app on the phone " +
                    "to reply."
            // Jad (rn): WhatsApp group-summary par reply
            // action nahi hota, asal chat wali child
            // notification par hota hai. Summary ka key aaye
            // to usi app/group ki child se reply bhejo.
            var action = replyAction(sbn)
            if (action == null) {
                val sibling = try {
                    active.firstOrNull {
                        it.packageName == sbn.packageName &&
                        it.key != sbn.key &&
                        (sbn.groupKey == null ||
                         it.groupKey == sbn.groupKey) &&
                        replyAction(it) != null }
                } catch (_: Exception) { null }
                if (sibling != null) action = replyAction(sibling)
            }
            if (action == null)
                return "This app does not allow " +
                    "replying from its notification."
            return try {
                val intent = Intent()
                val results = Bundle()
                for (input in action.remoteInputs)
                    results.putCharSequence(
                        input.resultKey, text)
                RemoteInput.addResultsToIntent(
                    action.remoteInputs, intent, results)
                if (android.os.Build.VERSION.SDK_INT >= 29)
                    RemoteInput.setResultsSource(intent,
                        RemoteInput.SOURCE_FREE_FORM_INPUT)
                action.actionIntent.send(ctx, 0, intent)
                ""
            } catch (e: Exception) {
                Log.e(TAG, "Notification reply failed", e)
                "Reply could not be sent: " +
                    (e.message ?: "unknown error")
            }
        }

        /** Slide-remove (rn): Mac se notification dismiss —
         *  phone par bhi woh notification hat jaye. */
        fun dismiss(key: String): Boolean {
            val live = instance ?: return false
            return try { live.cancelNotification(key); true }
            catch (e: Exception) {
                Log.w(TAG, "Dismiss failed", e); false }
        }

        fun isSocialPackage(pkg: String): Boolean =
            Regex("whatsapp|instagram|facebook",
                RegexOption.IGNORE_CASE)
                .containsMatchIn(pkg)

        fun recordSocialHistory(ctx: Context,
                                item: SocialNotif) {
            if (!isSocialPackage(item.pkg)) return
            try {
                val prefs = Hub.prefs(ctx)
                val arr = try {
                    org.json.JSONArray(prefs.getString(
                        "social_notif_history", "[]"))
                } catch (_: Exception) {
                    org.json.JSONArray() }
                val id = item.key + "|" +
                    (item.title + "|" + item.text)
                        .hashCode()
                for (i in 0 until arr.length())
                    if (arr.optJSONObject(i)
                            ?.optString("id") == id)
                        return
                val out = org.json.JSONArray()
                out.put(org.json.JSONObject()
                    .put("id", id)
                    .put("app", item.app)
                    .put("pkg", item.pkg)
                    .put("sender", item.sender)
                    .put("title", item.title)
                    .put("text", item.text)
                    .put("key", item.key)
                    .put("at", item.at))
                for (i in 0 until minOf(arr.length(), 49))
                    out.put(arr.get(i))
                prefs.edit().putString(
                    "social_notif_history",
                    out.toString()).apply()
            } catch (e: Exception) {
                Log.w(TAG, "Social history save failed", e)
            }
        }

        fun socialHistory(ctx: Context):
                List<SocialNotif> {
            return try {
                val arr = org.json.JSONArray(
                    Hub.prefs(ctx).getString(
                        "social_notif_history", "[]"))
                (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.let { o ->
                        SocialNotif(
                            o.optString("app"),
                            o.optString("pkg"),
                            o.optString("sender"),
                            o.optString("title"),
                            o.optString("text"),
                            o.optString("key"),
                            o.optLong("at"))
                    }
                }
            } catch (_: Exception) { emptyList() }
        }

        /** Reply abhi asal mein ja sakta hai kya —
         *  notification zinda ho aur uspar (ya usi
         *  group ki child par) Reply action ho. */
        fun canReplyNow(key: String,
                        pkg: String): Boolean {
            val live = instance ?: return false
            return try {
                val active = live.activeNotifications
                    ?.toList() ?: return false
                val sbn = active.firstOrNull {
                    it.key == key }
                if (sbn != null &&
                    replyAction(sbn) != null)
                    return true
                active.any {
                    it.packageName == pkg &&
                    replyAction(it) != null &&
                    (sbn == null ||
                     sbn.groupKey == null ||
                     it.groupKey == sbn.groupKey) }
            } catch (_: Exception) { false }
        }

        private fun replyAction(
            sbn: StatusBarNotification):
                android.app.Notification.Action? {
            val all = mutableListOf<android.app.Notification.Action>()
            sbn.notification.actions?.let { all.addAll(it) }
            try { all.addAll(android.app.Notification
                .WearableExtender(sbn.notification).actions) }
            catch (_: Exception) {}
            return all.filter { !it.remoteInputs.isNullOrEmpty() }
                .maxByOrNull { a ->
                    var score = 0
                    if (a.semanticAction ==
                        android.app.Notification.Action
                            .SEMANTIC_ACTION_REPLY) score += 10
                    if (a.title?.toString()?.contains(
                            "reply", true) == true) score += 5
                    if (a.remoteInputs.any {
                            it.allowFreeFormInput }) score += 3
                    score
                }
        }

        @Volatile
        private var lastRebindAt = 0L

        /** Access hai par listener zinda nahi (ColorOS ne maara,
         *  ya APK update ke baad system ne dobara bind nahi
         *  kiya): pehle requestRebind, phir bhi na jude to
         *  component band-chalu karke system ko majboor karo —
         *  sirf requestRebind par kai phone (ColorOS) chup-chaap
         *  kuch nahi karte, isliye notification Mac jaate hi
         *  nahi the aur wajah kahin dikhti nahi thi (rn).
         *  SyncService waqt-waqt par ye bulata hai; band-chalu
         *  wala kadam minute mein ek baar se zyada nahi. */
        fun ensureBound(ctx: Context) {
            if (!hasAccess(ctx)) return
            // APK update ke baad system listener ko dobara bind
            // nahi karta (access ON dikhta hai, notification
            // Mac jaata hi nahi — rn). Har naye version par ek
            // baar component band-chalu karke pakka rebind karo.
            try {
                val prefs = Hub.prefs(ctx)
                val version = ctx.packageManager
                    .getPackageInfo(ctx.packageName, 0).versionName
                    ?: ""
                if (version.isNotEmpty() &&
                    prefs.getString("notif_rebind_version", "") !=
                        version) {
                    prefs.edit()
                        .putString("notif_rebind_version", version)
                        .apply()
                    forceRebind(ctx, "new app version $version")
                    return
                }
                // Access ON, listener juda dikhta hai, par
                // Android ne MyDesk ko ek bhi notification
                // nahi diya aur phone par khada bhi koi nahi —
                // ColorOS ka chup-chaap mara listener aisa hi
                // dikhta hai. 10 minute mein ek baar zor se
                // rebind; judte hi khade notification bhej
                // diye jaate hain, kuch girta nahi.
                val lastPosted = prefs.getLong(
                    "notif_last_posted_at", 0L)
                val connectedAt = prefs.getLong(
                    "notif_listener_connected_at", 0L)
                val nowMs = System.currentTimeMillis()
                if (instance != null && activeCount() == 0 &&
                    nowMs - maxOf(lastPosted, connectedAt) >
                        600_000L &&
                    nowMs - lastRebindAt > 600_000L) {
                    lastRebindAt = nowMs
                    forceRebind(ctx, "listener silent too long")
                    return
                }
            } catch (e: Exception) {
                Log.w(TAG, "Listener health check failed", e)
            }
            // Instance zinda dikhe par system ne chup-chaap unbind
            // kar diya ho (ColorOS) to onNotificationPosted aata
            // hi nahi aur status "Connected" jhooth bolta tha.
            // Active list maang kar asal haalat pakdo.
            instance?.let { live ->
                try {
                    live.activeNotifications
                    return
                } catch (e: Exception) {
                    Log.w(TAG, "Listener stale, forcing rebind", e)
                    if (instance === live) instance = null
                }
            }
            val cn = ComponentName(ctx, NotifListener::class.java)
            val now = System.currentTimeMillis()
            try {
                NotificationListenerService.requestRebind(cn)
                Log.i(TAG, "Requested notification listener rebind")
            } catch (e: Exception) {
                Log.w(TAG, "Listener rebind request failed", e)
            }
            if (now - lastRebindAt < 60_000L) return
            lastRebindAt = now
            forceRebind(ctx, "listener not connected")
        }

        /** Sirf requestRebind. Pehle component band-chalu
         *  (DISABLED phir ENABLED) kiya jaata tha — kai phone
         *  (ColorOS) par isse Notification Access ki entry hi
         *  system list se gir jaati hai / listener dobara
         *  bandhta hi nahi, aur har update ke baad notification
         *  Mac jaana band ho jaata tha (rn, kai build se).
         *  Access setting ko bilkul haath nahi lagana hai. */
        fun forceRebind(ctx: Context, why: String) {
            val cn = ComponentName(ctx, NotifListener::class.java)
            try {
                NotificationListenerService.requestRebind(cn)
                Log.i(TAG, "Requested listener rebind ($why)")
            } catch (e: Exception) {
                Log.w(TAG, "Listener rebind failed", e)
            }
        }

        /**
         * Active notification sweep: onNotificationPosted
         * ColorOS par kabhi aata hi nahi (listener juda dikhta
         * hai, callback chup). SyncService har ~10 second ye
         * bulata hai — phone par khade taaza notification
         * seedha Mac bhej do, callback ka intezaar nahi.
         * Dedupe (content + sent key) duplicate rokta hai.
         */
        fun sweepActive(ctx: Context) {
            val live = instance ?: return
            if (!hasAccess(ctx)) return
            try {
                // Mac list phone ki live haalat se mile (rn):
                // jo phone par khadi nahi, Mac se bhi hate.
                try {
                    val keys = org.json.JSONArray()
                    live.activeNotifications?.forEach {
                        if (it.packageName != ctx.packageName)
                            keys.put(it.key)
                    }
                    Hub.sendCommandDetailed(ctx, "desktop",
                        "notification_active_keys",
                        org.json.JSONObject().put("keys", keys))
                } catch (e: Exception) {
                    Log.w(TAG, "Active keys send failed", e)
                }
                // System notification (rn): ongoing wali
                // (hotspot, USB, charging, update) ghanton
                // purani hoti hai — 10 minute cutoff se woh
                // Mac kabhi jaati hi nahi thi. Phone par
                // active hai to live hai, saari bhejo; dedupe
                // duplicate rokta hai aur Mac list live-only
                // prune se phone jaisi rehti hai.
                live.activeNotifications
                    ?.filter { it.packageName != ctx.packageName }
                    ?.sortedBy { it.postTime }
                    ?.forEach { sbn ->
                        live.executor.execute {
                            try { live.forward(sbn) }
                            catch (e: Exception) {
                                Log.w(TAG, "Sweep forward failed", e)
                            }
                        }
                    }
            } catch (e: Exception) {
                // Active list hi na mile = listener asal mein
                // juda nahi hai, chahe instance zinda dikhe.
                Log.w(TAG, "Active sweep failed, rebind", e)
                if (instance === live) instance = null
                forceRebind(ctx, "active sweep failed")
            }
        }

        /**
         * Notification Access granted hai ya nahi. Bina iske
         * getActiveSessions SecurityException deta hai, isliye Mac
         * par gaane ka naam/seek kabhi nahi aata tha aur wajah bhi
         * kahin dikhti nahi thi. Mac ko ye state report hoti hai
         * taaki saaf English message + Allow button dikhe.
         */
        fun hasAccess(ctx: Context): Boolean {
            return try {
                val enabled = android.provider.Settings.Secure.getString(
                    ctx.contentResolver,
                    "enabled_notification_listeners") ?: return false
                enabled.split(':').any {
                    val cn = ComponentName.unflattenFromString(it)
                    cn != null && cn.packageName == ctx.packageName
                }
            } catch (e: Exception) {
                Log.w(TAG, "Reading notification access failed", e)
                false
            }
        }

        /**
         * Active media controllers, or an empty list when notification
         * access has not been granted (getActiveSessions throws
         * SecurityException in that case) or nothing is playing.
         */
        fun activeMediaControllers(ctx: Context): List<MediaController> {
            return try {
                val manager =
                    ctx.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
                manager.getActiveSessions(ComponentName(ctx, NotifListener::class.java))
                    ?: emptyList()
            } catch (e: SecurityException) {
                Log.w(TAG, "Media sessions unavailable: notification access not granted")
                emptyList()
            } catch (e: Exception) {
                Log.e(TAG, "Reading media sessions failed", e)
                emptyList()
            }
        }
    }

    // Network posts must not block the listener callback thread.
    // Ek atka post (Bluetooth slow) baaki notification na roke.
    private val executor = Executors.newFixedThreadPool(3) { runnable ->
        Thread(runnable, "mydesk-notif-post").apply { isDaemon = true }
    }

    // System DND badle to turant Mac/PC sync (rn);
    // asal haalat DndSync khud padhta hai.
    override fun onInterruptionFilterChanged(
        interruptionFilter: Int
    ) {
        super.onInterruptionFilterChanged(interruptionFilter)
        DndSync.checkSystemChanged(applicationContext)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        Log.i(TAG, "Notification listener connected")
        Hub.prefs(this).edit()
            .putLong("notif_listener_connected_at",
                System.currentTimeMillis())
            .apply()
        // Jude hue pending notification turant Mac bhejo.
        val appContext = applicationContext
        executor.execute {
            try { Hub.flushPendingNotifications(appContext) }
            catch (e: Exception) {
                Log.w(TAG, "Flushing pending notifications failed", e)
            }
            // Listener mare hue waqt jo notification aaye, woh
            // onNotificationPosted se kabhi gaye hi nahi — judte
            // hi phone par khade taaza notification bhej do
            // (pehle bheje hue dedupe se rukenge).
            try {
                activeNotifications
                    ?.filter { it.packageName != packageName }
                    ?.sortedBy { it.postTime }
                    ?.forEach { forward(it) }
            } catch (e: Exception) {
                Log.w(TAG, "Forwarding active notifications failed", e)
            }
        }
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        Log.w(TAG, "Notification listener disconnected")
        super.onListenerDisconnected()
        // ColorOS background mein listener ko maar deta hai;
        // system se dobara bind maango taaki notification
        // Mac tak jaana band na ho (rn).
        requestRebind()
    }

    private fun requestRebind() {
        try {
            NotificationListenerService.requestRebind(
                ComponentName(this, NotifListener::class.java))
        } catch (e: Exception) {
            Log.w(TAG, "Listener rebind request failed", e)
        }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        executor.shutdownNow()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        // Saboot ki Android ne notification MyDesk ko diya —
        // status card/Mac par dikhta hai, taaki "access ON
        // hai phir bhi nahi aa raha" mein atka hua hissa
        // saaf pata chale (rn).
        if (sbn.packageName != packageName) {
            Hub.prefs(this).edit()
                .putLong("notif_last_posted_at",
                    System.currentTimeMillis())
                .putString("notif_last_posted_app",
                    appLabel(sbn.packageName))
                .apply()
        }
        executor.execute {
            try { forward(sbn) }
            catch (e: Exception) {
                Log.e(TAG, "Forwarding notification failed", e)
            }
        }
    }

    override fun onNotificationRemoved(
            sbn: StatusBarNotification?) {
        // Live hi dikhe (rn): phone se hati notification Mac
        // list se bhi turant hate.
        if (sbn == null || sbn.packageName == packageName) return
        val key = sbn.key
        executor.execute {
            try {
                Hub.sendCommandDetailed(applicationContext,
                    "desktop", "notification_removed",
                    org.json.JSONObject().put("key", key))
            } catch (e: Exception) {
                Log.w(TAG, "Removed notify failed", e)
            }
        }
    }

    // Ek hi notification dobara na jaye (group summary + child,
    // listener judne par active dobara) — key+postTime yaad rakho.
    private fun alreadySent(key: String): Boolean {
        val prefs = Hub.prefs(this)
        val arr = try {
            org.json.JSONArray(
                prefs.getString("notif_sent_keys", "[]"))
        } catch (_: Exception) { org.json.JSONArray() }
        for (i in 0 until arr.length())
            if (arr.optString(i) == key) return true
        return false
    }

    // Bhejne ki koshish ke BAAD hi "bhej diya" likho — pehle
    // likh dene se atki hui notification hamesha ke liye
    // dedupe mein phans jaati thi.
    private fun markSent(key: String) {
        val prefs = Hub.prefs(this)
        val arr = try {
            org.json.JSONArray(
                prefs.getString("notif_sent_keys", "[]"))
        } catch (_: Exception) { org.json.JSONArray() }
        arr.put(key)
        val trimmed = org.json.JSONArray()
        for (i in maxOf(0, arr.length() - 80) until arr.length())
            trimmed.put(arr.get(i))
        prefs.edit().putString("notif_sent_keys",
            trimmed.toString()).apply()
    }

    private val recentContent = mutableMapOf<String, Long>()

    private fun forward(sbn: StatusBarNotification) {
        // Never forward our own notifications (foreground service,
        // connect prompt, file saved, ring phone, ...).
        if (sbn.packageName == packageName) return
        // Notifications toggle off (rn): phone notification
        // dusre device par na jaye/na dikhe. Pref har
        // notification par padho, toggle turant lage.
        if (!AppState.notificationsEnabled(this)) {
            Hub.noteNotificationError(this,
                "Notifications are off in MyDesk Settings, " +
                    "so this notification was not sent.")
            return
        }
        // Group summary pehle chhod diya jaata tha — kuch app
        // sirf summary bhejte hain, woh notification Mac kabhi
        // pahuncha hi nahi. Ab summary bhi jayega; child se
        // duplicate content dedupe se rukega.
        Hub.noteNotificationSeen(this, appLabel(sbn.packageName))
        // Pair na ho to Mac nahi jayega, par WhatsApp/
        // Instagram/Facebook history phone par phir bhi
        // bane (v1.0.9 rn) — isliye yahan return nahi,
        // neeche history ke baad rukega.
        val paired = Hub.hasValidPin(this)
        if (!paired) {
            Hub.noteNotificationError(this,
                "Phone is not paired with the Mac, so the " +
                    "notification was not sent.")
        }
        val extras = sbn.notification.extras
        // Android System extras mein android.template jaisi
        // technical class value bhi CharSequence hoti hai
        // (android.app.Notification$BigTextStyle) — woh asal
        // notification text nahi hai, Mac par kabhi na jaye (rn).
        fun cleanNotifText(value: String): String = value
            .replace(Regex(
                "(?i)\\b(?:[a-z][\\w]*\\.)+[A-Za-z][\\w]*\\$[A-Za-z][\\w]*\\b"), "")
            .lines().map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n").trim()
        fun extra(key: String): String = cleanNotifText(
            extras.getCharSequence(key)?.toString()?.trim().orEmpty())
        // Poori notification (rn, 25 Dec 02:46): pehle sirf
        // pehla mila hua chhota text jaata tha — WhatsApp ka
        // asal message EXTRA_MESSAGES mein hota hai aur woh
        // tabhi padha jaata tha jab baaki sab khaali ho, isliye
        // Mac par kata hua / aadha text dikhta tha. Ab saare
        // hisse padho aur sabse poora wala bhejo.
        var title = extra(android.app.Notification.EXTRA_TITLE_BIG)
            .ifEmpty { extra(android.app.Notification.EXTRA_TITLE) }
        var sender = ""
        val candidates = mutableListOf<String>()
        candidates += extra(android.app.Notification.EXTRA_BIG_TEXT)
        candidates += extra(android.app.Notification.EXTRA_TEXT)
        // Android system notification ka asal text aksar
        // ticker / info text mein hota hai — bina inke woh
        // khaali bankar Mac par dikhti hi nahi thi (rn).
        candidates += cleanNotifText(sbn.notification.tickerText
            ?.toString()?.trim().orEmpty())
        candidates += extra(
            android.app.Notification.EXTRA_INFO_TEXT)
        val progressMax = extras.getInt(
            android.app.Notification.EXTRA_PROGRESS_MAX, 0)
        val progress = extras.getInt(
            android.app.Notification.EXTRA_PROGRESS, 0)
        if (progressMax > 0)
            candidates += "$progress / $progressMax"
        val lines = extras.getCharSequenceArray(
            android.app.Notification.EXTRA_TEXT_LINES)
        if (!lines.isNullOrEmpty())
            candidates += cleanNotifText(lines.joinToString("\n") {
                cleanNotifText(it.toString().trim()) }.trim())
        // MessagingStyle (WhatsApp jaise app): saare message,
        // bhejnewale ke naam ke saath, ek-ek line mein.
        try {
            @Suppress("DEPRECATION")
            val msgs = extras.getParcelableArray(
                android.app.Notification.EXTRA_MESSAGES)
            val all = msgs?.filterIsInstance<android.os.Bundle>()
                ?.mapNotNull { m ->
                    val body = cleanNotifText(m.getCharSequence("text")
                        ?.toString()?.trim().orEmpty())
                    if (body.isEmpty()) null else {
                        val who = cleanNotifText(m.getCharSequence("sender")
                            ?.toString()?.trim().orEmpty())
                        if (who.isNotEmpty()) sender = who
                        if (who.isNotEmpty() && who != title)
                            "$who: $body" else body
                    }
                }.orEmpty()
            if (all.isNotEmpty())
                candidates += all.joinToString("\n")
            val conv = extra(
                android.app.Notification.EXTRA_CONVERSATION_TITLE)
            if (conv.isNotEmpty() && title.isEmpty()) title = conv
        } catch (e: Exception) {
            Log.w(TAG, "Reading messaging style failed", e)
        }
        // Android System hotspot/mobile-data MB wali
        // notification (rn): asal MB wala hissa aksar kisi
        // aur extra mein hota hai aur sabse lamba generic
        // text use daba deta tha — Mac par MB dikhta hi
        // nahi tha. System package ho to saare text extra
        // padho aur alag-alag hisse jodkar bhejo.
        val isSystemPkg = sbn.packageName == "android" ||
            sbn.packageName.startsWith("com.android.") ||
            sbn.packageName.startsWith("com.coloros.") ||
            sbn.packageName.startsWith("com.oplus.")
        if (isSystemPkg) {
            try {
                for (k in extras.keySet()) {
                    // Template/style wale technical extra asal
                    // text nahi hain — inhe padho hi mat (rn).
                    if (k == "android.template" ||
                        k.endsWith(".template") ||
                        k.contains("style", ignoreCase = true))
                        continue
                    val v = extras.get(k)
                    if (v is CharSequence) {
                        val t = cleanNotifText(
                            v.toString().trim())
                        if (t.isNotEmpty()) candidates += t
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Reading system extras failed", e)
            }
        }
        var text = if (isSystemPkg) {
            candidates.filter { it.isNotEmpty() }
                .distinct()
                .filter { c -> candidates.none { other ->
                    other !== c && other.length > c.length &&
                        other.contains(c) } }
                .joinToString("\n")
        } else candidates.filter { it.isNotEmpty() }
            .maxByOrNull { it.length }.orEmpty()
        // Sub/summary text alag ho to woh bhi jodo, kata na rahe.
        for (extraText in listOf(
            extra(android.app.Notification.EXTRA_SUB_TEXT),
            extra(android.app.Notification.EXTRA_SUMMARY_TEXT))) {
            if (extraText.isNotEmpty() &&
                !text.contains(extraText))
                text = if (text.isEmpty()) extraText
                    else "$text\n$extraText"
        }
        title = cleanNotifText(title)
        text = cleanNotifText(text)
        sender = cleanNotifText(sender)
        if (sender.isEmpty()) sender = title
        val app = cleanNotifText(appLabel(sbn.packageName))
        if (title.isEmpty() && text.isEmpty()) {
            title = app
            if (title.isEmpty()) return
        }
        // WhatsApp ek hi chat ki notification update karta hai:
        // key aur postTime wahi rehte hain, sirf text badalta
        // hai. Sirf key|postTime dedupe se us chat ke agle
        // message Mac kabhi jaate hi nahi the (rn). Content
        // hash bhi key mein rakho.
        val sentKey = "${sbn.key}|${sbn.postTime}|" +
            (title + "|" + text).hashCode()
        if (alreadySent(sentKey)) return
        val contentKey = "${sbn.packageName}|$title|$text"
        val now = System.currentTimeMillis()
        synchronized(recentContent) {
            val prev = recentContent[contentKey] ?: 0L
            if (now - prev < 15_000L) return
            recentContent[contentKey] = now
            if (recentContent.size > 60) {
                val cutoff = now - 60_000L
                recentContent.entries.removeAll { it.value < cutoff }
            }
        }
        // Reply WhatsApp/Instagram/Facebook/Telegram (rn);
        // baaki notification par Reply button nahi.
        val replyApp = Regex(
            "whatsapp|instagram|facebook|telegram|thunderdog",
            RegexOption.IGNORE_CASE)
            .containsMatchIn(sbn.packageName)
        var canReply = replyApp && replyAction(sbn) != null
        if (replyApp && !canReply) {
            // Summary ho to child mein reply hai kya dekho,
            // warna Mac par Reply button dikhega hi nahi (rn).
            canReply = try {
                activeNotifications?.any {
                    it.packageName == sbn.packageName &&
                    it.key != sbn.key &&
                    (sbn.groupKey == null ||
                     it.groupKey == sbn.groupKey) &&
                    replyAction(it) != null } ?: false
            } catch (_: Exception) { false }
        }
        recordSocialHistory(applicationContext,
            SocialNotif(app, sbn.packageName, sender,
                title, text, sbn.key, sbn.postTime))
        if (!paired) return
        val sent = Hub.postNotification(
            applicationContext, app, title, text,
            sbn.postTime / 1000, sender, sbn.key,
            sbn.packageName, sbn.notification.color,
            canReply)
        // Sirf asal mein gaya ho tabhi "bhej diya" likho.
        // Fail hua to pending queue + active sweep dobara
        // koshish karenge; Mac duplicate khud rokta hai.
        if (sent) markSent(sentKey)
    }

    private fun appLabel(packageName: String): String {
        return try {
            val pm = packageManager
            val info = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(info).toString()
        } catch (e: Exception) {
            packageName
        }
    }
}
