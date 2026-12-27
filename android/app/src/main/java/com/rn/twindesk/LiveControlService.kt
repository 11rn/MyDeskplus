package com.rn.twindesk

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.hardware.HardwareBuffer
import android.os.Build
import android.os.Bundle
import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.graphics.Rect

/**
 * Accessibility service used for remote control of the phone from the Mac
 * (mirror input). Coordinates are ratios (0f..1f) of the real screen size so
 * the Mac can send positions relative to the mirrored frame.
 *
 * The accessibility config XML (res/xml/live_control.xml) must declare
 * canPerformGestures and canRetrieveWindowContent.
 */
class LiveControlService : AccessibilityService() {

    companion object {
        private const val TAG = "MyDeskLiveControl"

        @Volatile
        var instance: LiveControlService? = null
            private set

        // Gesture cancel/fail ki khabar Mac tak (khamoshi nahi):
        // SyncService ye listener lagata hai.
        @Volatile
        var onGestureProblem: ((String) -> Unit)? = null

        @Volatile
        var lastGestureResult: String = ""

        fun isRunning(): Boolean = instance != null

        // Banking/payment apps (rn, 25 Dec 2026): YONO SBI ne
        // "suspicious accessibility service" bolkar khulne se
        // roka. Sach ye hai ki banking apps on accessibility
        // service ko hi shak ki nazar se dekhti hain; koi app
        // apne aap ko chhupa nahi sakti. Isliye MyDesk khud ko
        // banking/payment apps ke bahar rakhta hai: service ka
        // package scope in apps ko chhodkar banta hai, taaki
        // MyDesk unki screen padh hi na sake, aur Mac control
        // bhi unke andar band rehta hai. Baaki sab apps mein
        // control pehle jaisa chalta hai.
        private val FINANCIAL_PACKAGES = setOf(
            "com.sbi.lotusintouch", "com.sbi.SBIFreedomPlus",
            "com.sbi.yono", "org.npci.upiapp", "com.phonepe.app",
            "com.google.android.apps.nbu.paisa.user",
            "net.one97.paytm", "com.paytm.business",
            "com.csam.icici.bank.imobile",
            "com.icicibank.pockets", "com.hdfcbank.retail",
            "com.axis.mobile", "com.kotak811mobilebankingapp",
            "com.msf.kbank.mobile", "com.bankofbaroda.mconnect",
            "com.pnb.pnbone", "com.canarabank.mobility",
            "com.unionbank.ecommerce.mobilebanking",
            "com.idbi.mpassbook", "com.yesbank",
            "com.indusind.mobilebanking", "com.federalbank.mobility",
            "com.idfcfirstbank.optimus", "com.rblbank.mobank",
            "com.aubank.aubank", "com.bandhanbank.mbanking",
            "com.freecharge.android", "com.mobikwik_new",
            "com.dreamplug.androidapp", "money.super.payments",
            "com.jupiter.money", "com.slice.app",
            "com.zerodha.kite3", "in.groww.app",
            "com.upstox.pro", "com.angelbroking.angelone"
        )
        private val FINANCIAL_HINTS = listOf(
            "yono", "sbi", "hdfc", "icici", "kotak", "axisbank",
            "pnb", "canarabank", "unionbank", "idbi", "yesbank",
            "indusind", "federalbank", "bandhanbank", "idfc",
            "rblbank", "aubank", "paytm", "phonepe", "bhim",
            ".upi", "wallet", "banking", "bank."
        )

        fun isFinancialPackage(pkg: String?): Boolean {
            if (pkg.isNullOrBlank()) return false
            val p = pkg.lowercase()
            if (FINANCIAL_PACKAGES.any { it.lowercase() == p })
                return true
            return FINANCIAL_HINTS.any { p.contains(it) }
        }

        /** Banking mode: service khud band ho jaye taaki bank
         *  app bina roke khule. Dobara on sirf phone Settings
         *  > Accessibility se hota hai (Android ka niyam). */
        fun pauseForBanking(): Boolean {
            val svc = instance ?: return false
            svc.notifyBankingResume()
            return try {
                svc.disableSelf()
                if (instance === svc) instance = null
                true
            } catch (e: Exception) {
                Log.w(TAG, "disableSelf failed: ${e.message}")
                false
            }
        }
    }

    @Volatile
    private var lastForegroundPackage: String = ""

    private var packageReceiver: android.content.BroadcastReceiver? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        applyBankingSafeScope()
        registerPackageReceiver()
        Log.i(TAG, "Live control accessibility service connected")
        AppState.setLiveStatus("Live control is on")
        AppState.notifyChanged()
    }

    // Jad (rn repeat 25 Dec 14:52): pehle scope se banking
    // apps bahar the, isliye bank app foreground aane ka
    // event service ko milta hi nahi tha — auto-pause chal
    // hi nahi sakta tha, aur YONO enabled-service dekhkar
    // rukta raha. Ab scope poora hai par capability sirf
    // gesture + window-state event hai (content kabhi nahi
    // padha jaata): bank app saamne aate hi onAccessibility
    // Event service ko disableSelf kar deta hai, phir bank
    // app dobara kholne par koi accessibility service on
    // nahi milegi. Dobara on sirf Settings > Accessibility
    // se hota hai (Android niyam).
    private fun applyBankingSafeScope() {
        try {
            val info = serviceInfo ?: return
            info.packageNames = null
            info.eventTypes =
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            info.notificationTimeout = 0
            setServiceInfo(info)
            Log.i(TAG, "Gesture-only scope: window-state " +
                "event only, bank app par auto-pause")
        } catch (e: Exception) {
            Log.w(TAG, "Banking-safe scope failed: ${e.message}")
        }
    }

    private fun registerPackageReceiver() {
        if (packageReceiver != null) return
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context?,
                                   i: android.content.Intent?) {
                // Naya app aaya/gaya: scope taaza karo taaki
                // naye app mein bhi control chale aur naya
                // bank app scope se bahar rahe.
                applyBankingSafeScope()
            }
        }
        try {
            val filter = android.content.IntentFilter().apply {
                addAction(android.content.Intent.ACTION_PACKAGE_ADDED)
                addAction(android.content.Intent.ACTION_PACKAGE_REMOVED)
                addDataScheme("package")
            }
            registerReceiver(receiver, filter)
            packageReceiver = receiver
        } catch (e: Exception) {
            Log.w(TAG, "Package receiver failed: ${e.message}")
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Sirf foreground app ka naam (banking guard ke liye).
        // Screen ka content kabhi nahi padha jaata.
        val pkg = event?.packageName?.toString()
        if (pkg.isNullOrBlank()) return
        lastForegroundPackage = pkg
        // Auto banking mode (rn): bank/payment app saamne
        // aate hi Live Control khud band. YONO pehli baar
        // phir bhi ruk sakta hai kyunki woh khulte hi check
        // karta hai; service band hone ke baad bank app
        // dobara kholo — tab koi service on nahi hogi.
        if (pkg != packageName && isFinancialPackage(pkg)) {
            Log.i(TAG, "Banking app foreground ($pkg): " +
                "Live Control auto-pause")
            AppState.setLiveStatus(
                "Live Control paused for banking — reopen " +
                    "the bank app. Turn it back on later in " +
                    "Settings > Accessibility > MyDesk")
            AppState.notifyChanged()
            try {
                android.widget.Toast.makeText(this,
                    "MyDesk Live Control paused for banking. " +
                        "Reopen the bank app now.",
                    android.widget.Toast.LENGTH_LONG).show()
            } catch (_: Exception) {}
            pauseForBanking()
        }
    }

    // Bank app band hone par accessibility auto-on Android
    // kisi app ko karne nahi deta (WRITE_SECURE_SETTINGS
    // sirf system app ko milta hai) — isliye sabse aasan
    // raasta: one-tap notification, tap karte hi seedha
    // MyDesk Live Control wali Accessibility screen khule,
    // wahan sirf toggle on karna hai (rn).
    private fun notifyBankingResume() {
        try {
            val nm = getSystemService(
                android.app.NotificationManager::class.java)
                ?: return
            if (android.os.Build.VERSION.SDK_INT >=
                    android.os.Build.VERSION_CODES.O &&
                    nm.getNotificationChannel("mydesk_banking")
                        == null) {
                nm.createNotificationChannel(
                    android.app.NotificationChannel(
                        "mydesk_banking", "MyDesk banking",
                        android.app.NotificationManager
                            .IMPORTANCE_HIGH).apply {
                        description = "Turn Live Control back " +
                            "on after banking" })
            }
            val comp = android.content.ComponentName(
                this, LiveControlService::class.java)
            val settings = android.content.Intent(
                android.provider.Settings
                    .ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(android.content.Intent
                    .FLAG_ACTIVITY_NEW_TASK)
                putExtra(":settings:fragment_args_key",
                    comp.flattenToString())
                val args = android.os.Bundle().apply {
                    putString(":settings:fragment_args_key",
                        comp.flattenToString()) }
                putExtra(":settings:show_fragment_args", args)
            }
            val tap = android.app.PendingIntent.getActivity(
                this, 4711, settings,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                    android.app.PendingIntent.FLAG_IMMUTABLE)
            val builder = if (android.os.Build.VERSION.SDK_INT >=
                    android.os.Build.VERSION_CODES.O)
                android.app.Notification.Builder(
                    this, DndSync.channelFor(
                        this, "mydesk_banking"))
            else @Suppress("DEPRECATION")
                android.app.Notification.Builder(this)
            nm.notify(4711, builder
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .setContentTitle(
                    "Banking done? Turn Live Control back on")
                .setContentText("Tap to open MyDesk Live " +
                    "Control in Accessibility settings, then " +
                    "switch it on.")
                .setStyle(android.app.Notification
                    .BigTextStyle().bigText(
                        "Tap to open MyDesk Live Control in " +
                            "Accessibility settings, then " +
                            "switch it on. Android does not " +
                            "allow apps to turn accessibility " +
                            "back on by themselves."))
                .setContentIntent(tap)
                .setAutoCancel(true)
                .build())
        } catch (e: Exception) {
            Log.w(TAG, "Banking resume notification failed", e)
        }
    }

    // Banking/payment app saamne ho to Mac control band:
    // na tap/swipe, na typing, na screenshot.
    private fun bankingGuardBlocks(): Boolean {
        // Financial app read/write pakka band (rn): guard
        // sirf foreground package naam dekhta hai, screen
        // content kabhi nahi padhta.
        val pkg = lastForegroundPackage
        if (!isFinancialPackage(pkg)) return false
        lastGestureResult = "blocked in banking app"
        onGestureProblem?.invoke(
            "A banking/payment app is open on the phone, so " +
                "MyDesk control is paused inside it for safety. " +
                "Use the phone directly for banking.")
        return true
    }

    override fun onInterrupt() {
        Log.w(TAG, "Live control accessibility service interrupted")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        try {
            packageReceiver?.let { unregisterReceiver(it) }
        } catch (_: Exception) {}
        packageReceiver = null
        super.onDestroy()
    }

    // Asli display size (status/nav bar samet). Pehle
    // resources.displayMetrics tha — service context mein woh
    // aksar system bar ghata kar deta hai, isliye ratio wale
    // tap asal jagah se upar padte the: home screen ke bade
    // icon phir bhi lag jate the, app ke chhote button miss
    // ho jate the (rn: poori screen control hoti hai, single
    // app sahi control nahi hota).
    private fun screenSize(): Pair<Int, Int> {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                val wm = getSystemService(
                    android.view.WindowManager::class.java)
                val b = wm?.maximumWindowMetrics?.bounds
                if (b != null && b.width() > 0 && b.height() > 0)
                    return b.width() to b.height()
            }
            @Suppress("DEPRECATION")
            val wm = getSystemService(
                android.view.WindowManager::class.java)
            @Suppress("DEPRECATION")
            val display = wm?.defaultDisplay
            if (display != null) {
                val pt = android.graphics.Point()
                @Suppress("DEPRECATION")
                display.getRealSize(pt)
                if (pt.x > 0 && pt.y > 0) return pt.x to pt.y
            }
        } catch (e: Exception) {
            Log.w(TAG, "Real display size failed: ${e.message}")
        }
        val metrics = resources.displayMetrics
        return metrics.widthPixels.coerceAtLeast(1) to
            metrics.heightPixels.coerceAtLeast(1)
    }

    // Ratio -> asal pixel. Single-app cast mein frame sirf app
    // window ka hota hai (status bar frame mein nahi), isliye
    // ratio ko app window ke bounds par map karo — pehle poori
    // screen par map hota tha aur tap app ke andar neeche/
    // galat jagah padta tha (rn: single app control sahi nahi,
    // poori screen sahi thi). Poori screen cast mein purana
    // full-screen mapping hi rehta hai.
    private fun mapRatio(xRatio: Float, yRatio: Float): Pair<Float, Float> {
        val (w, h) = screenSize()
        val xr = xRatio.coerceIn(0f, 1f)
        val yr = yRatio.coerceIn(0f, 1f)
        if (AppState.mirrorSingleApp) {
            try {
                val root = rootInActiveWindow
                if (root != null) {
                    val b = android.graphics.Rect()
                    root.getBoundsInScreen(b)
                    // Keyboard/SystemUI jaisi chhoti window par
                    // map mat karo — sirf badi app window.
                    if (b.width() > w * 0.5 && b.height() > h * 0.4 &&
                        b.left >= 0 && b.top >= 0 &&
                        b.right <= w + 2 && b.bottom <= h + 2) {
                        return (b.left + xr * b.width()) to
                            (b.top + yr * b.height())
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Single-app bounds failed: ${e.message}")
            }
            // Bounds na mile to content size se andaza: app
            // aam taur par status bar ke neeche se shuru hoti
            // hai, isliye content height ko screen ke neeche
            // hisse mein rakho.
            val cw = AppState.mirrorContentW
            val ch = AppState.mirrorContentH
            if (cw > 0 && ch > 0 && ch < h) {
                val top = (h - ch).coerceAtLeast(0)
                val left = ((w - cw) / 2).coerceAtLeast(0)
                return (left + xr * cw) to (top + yr * ch)
            }
        }
        return (xr * w) to (yr * h)
    }

    /**
     * Chalti call mein phone ke apne dialer ka Speaker/Mute
     * button dabao (rn jad, 25 Dec 02:51): AudioManager ke
     * purane speaker/mute tareeke ko Telecom/ColorOS aksar
     * nazarandaaz kar deta hai kyunki MyDesk default phone
     * app nahi hai — End chal raha tha, Speaker/Mute nahi.
     * Dialer ka asal button dabne se haalat pakki badalti
     * hai. Sirf tab dabao jab maujooda haalat target se
     * alag ho, warna toggle ulta ho jayega.
     */
    fun clickCallControl(kind: String, target: Boolean,
                         current: Boolean): Boolean {
        if (bankingGuardBlocks()) return false
        if (current == target) return true
        val words = if (kind == "speaker")
            listOf("speaker", "loudspeaker", "स्पीकर")
        else listOf("mute", "unmute", "microphone", "म्यूट")
        val roots = mutableListOf<AccessibilityNodeInfo>()
        try {
            windows?.forEach { w -> w.root?.let { roots.add(it) } }
        } catch (_: Exception) {}
        if (roots.isEmpty()) rootInActiveWindow?.let { roots.add(it) }
        var best: AccessibilityNodeInfo? = null
        var bestScore = -1
        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 40) return
            try {
                val label = listOfNotNull(
                    node.contentDescription?.toString(),
                    node.text?.toString(),
                    if (Build.VERSION.SDK_INT >= 30)
                        node.stateDescription?.toString() else null
                ).joinToString(" ").lowercase()
                val bounds = Rect(); node.getBoundsInScreen(bounds)
                if (label.isNotBlank() &&
                    words.any { label.contains(it) } &&
                    node.isVisibleToUser &&
                    bounds.width() > 0 && bounds.height() > 0 &&
                    node.packageName?.toString() != packageName) {
                    var score = 0
                    if (node.isClickable) score += 4
                    if (node.isCheckable) score += 4
                    if (label == kind || label == "unmute") score += 2
                    if (bounds.width() in 40..500 &&
                        bounds.height() in 40..500) score += 1
                    if (score > bestScore) {
                        bestScore = score; best = node
                    }
                }
                for (i in 0 until node.childCount)
                    visit(node.getChild(i), depth + 1)
            } catch (_: Exception) {}
        }
        roots.forEach { visit(it, 0) }
        val node = best ?: return false
        // Checkable button pehle se target par hai to mat dabao.
        try {
            if (node.isCheckable && node.isChecked == target)
                return true
        } catch (_: Exception) {}
        var cur: AccessibilityNodeInfo? = node
        while (cur != null) {
            try {
                if (cur.isClickable && cur.isEnabled &&
                    cur.performAction(
                        AccessibilityNodeInfo.ACTION_CLICK))
                    return true
            } catch (_: Exception) {}
            cur = try { cur.parent } catch (_: Exception) { null }
        }
        // Click action na chale to button ke beech tap karo.
        val bounds = Rect(); node.getBoundsInScreen(bounds)
        if (bounds.width() <= 0 || bounds.height() <= 0)
            return false
        val (w, h) = screenSize()
        return tap(bounds.exactCenterX() / w,
            bounds.exactCenterY() / h)
    }

    fun diagInfo(): String {
        val (w, h) = screenSize()
        val pkg = if (isFinancialPackage(
                lastForegroundPackage)) "financial app"
            else lastForegroundPackage
        return "screen=${w}x$h app=$pkg singleApp=${AppState.mirrorSingleApp} " +
            "content=${AppState.mirrorContentW}x${AppState.mirrorContentH} " +
            "lastGesture=$lastGestureResult"
    }

    // Gesture ek-ek karke: wheel swipe flood mein overlapping
    // gesture ek dusre ko cancel kar dete the, app ke andar
    // scroll/tap mar jata tha. Cancel ho to tap ek baar retry,
    // aur khabar Mac ko.
    private val gestureLock = Any()
    private var gestureBusy = false
    private val gestureQueue = ArrayDeque<() -> Unit>()

    private fun dispatch(path: Path, durationMs: Long,
                         what: String = "gesture",
                         retry: Boolean = false): Boolean {
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(
                path, 0L, durationMs.coerceAtLeast(1L)))
            .build()
        return dispatchGestureQueued(gesture, what, retry)
    }

    private fun dispatchGestureQueued(
        gesture: GestureDescription, what: String,
        retry: Boolean = false
    ): Boolean {
        if (bankingGuardBlocks()) return false
        synchronized(gestureLock) {
            if (gestureBusy) {
                if (gestureQueue.size > 10) gestureQueue.removeFirst()
                gestureQueue.addLast {
                    dispatchGestureQueued(gesture, what, retry)
                }
                return true
            }
            gestureBusy = true
        }
        val cb = object : GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) {
                lastGestureResult = "$what completed"
                nextGesture()
            }
            override fun onCancelled(g: GestureDescription?) {
                lastGestureResult = "$what cancelled"
                Log.w(TAG, "Gesture cancelled: $what")
                nextGesture()
                if (retry) {
                    android.os.Handler(mainLooper).postDelayed({
                        dispatchGestureQueued(gesture, what, false)
                    }, 150)
                } else {
                    onGestureProblem?.invoke(
                        "Phone gesture was cancelled by Android " +
                            "($what). If this keeps happening in " +
                            "one app, that app may block remote " +
                            "control; try again or use Back/Home.")
                }
            }
        }
        return try {
            val ok = dispatchGesture(gesture, cb, null)
            if (!ok) {
                lastGestureResult = "$what dispatch refused"
                nextGesture()
                onGestureProblem?.invoke(
                    "Phone refused the $what gesture — check " +
                        "Allow Live Control (Accessibility) is ON.")
            }
            ok
        } catch (e: Exception) {
            Log.e(TAG, "Gesture dispatch failed", e)
            nextGesture()
            false
        }
    }

    private fun nextGesture() {
        val next: (() -> Unit)?
        synchronized(gestureLock) {
            gestureBusy = false
            next = if (gestureQueue.isEmpty()) null
                else gestureQueue.removeFirst()
        }
        next?.invoke()
    }

    /** Tap at a ratio position (0f..1f) of the screen. */
    fun tap(xRatio: Float, yRatio: Float): Boolean {
        val (x, y) = mapRatio(xRatio, yRatio)
        // 60ms ka akela point kuch app (WebView/game) ignore
        // kar dete the; 110ms + halki si line asal ungli jaisa.
        val path = Path().apply {
            moveTo(x, y); lineTo(x + 1f, y + 1f)
        }
        return dispatch(path, 110L, "tap", retry = true)
    }

    /** Long press at a ratio position (0f..1f) of the screen. */
    fun longPress(xRatio: Float, yRatio: Float, durationMs: Long = 600L): Boolean {
        val (x, y) = mapRatio(xRatio, yRatio)
        val path = Path().apply {
            moveTo(x, y); lineTo(x + 1f, y + 1f)
        }
        return dispatch(path, durationMs, "long press", retry = true)
    }

    /** Swipe between two ratio positions (0f..1f). */
    fun swipe(
        xRatio: Float,
        yRatio: Float,
        x2Ratio: Float,
        y2Ratio: Float,
        durationMs: Long = 300L
    ): Boolean {
        val (w, h) = screenSize()
        // Upar kinare se neeche swipe = notification shade (rn).
        // Shade tabhi khulta hai jab gesture bilkul upar (y=0)
        // se shuru ho aur kaafi neeche tak jaye; beech se shuru
        // swipe app scroll kar deta tha, shade nahi khulta tha.
        if (!AppState.mirrorSingleApp &&
            yRatio < 0.04f && y2Ratio - yRatio > 0.12f) {
            val path = Path().apply {
                moveTo(xRatio.coerceIn(0.05f, 0.95f) * w, 1f)
                lineTo(x2Ratio.coerceIn(0.05f, 0.95f) * w, h * 0.55f)
            }
            return dispatch(path, 380L, "notification shade",
                retry = true)
        }
        val (sx, sy) = mapRatio(xRatio, yRatio)
        val (ex, ey) = mapRatio(x2Ratio, y2Ratio)
        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        return dispatch(path, durationMs, "swipe")
    }

    /** Pinch in/out centred at a ratio position (two-finger gesture). */
    fun pinch(xRatio: Float, yRatio: Float, zoomIn: Boolean): Boolean {
        val (w, h) = screenSize()
        val (cx, cy) = mapRatio(xRatio, yRatio)
        val near = minOf(w, h) * 0.08f
        val far = minOf(w, h) * 0.30f
        val start = if (zoomIn) near else far
        val end = if (zoomIn) far else near
        fun finger(dx: Float, dy: Float, from: Float, to: Float): Path =
            Path().apply {
                moveTo(cx + dx * from, cy + dy * from)
                lineTo(cx + dx * to, cy + dy * to)
            }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(
                finger(-0.7f, -0.7f, start, end), 0L, 350L))
            .addStroke(GestureDescription.StrokeDescription(
                finger(0.7f, 0.7f, start, end), 0L, 350L))
            .build()
        return dispatchGestureQueued(gesture, "pinch")
    }

    private fun focusedEditable(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findEditable(root) ?: return null
        return if (focused.isEditable || focused.isFocused) focused else null
    }

    private fun currentText(node: AccessibilityNodeInfo): String =
        if (node.isShowingHintText) ""
        else node.text?.toString().orEmpty()

    private fun setText(node: AccessibilityNodeInfo, text: String,
                        cursor: Int): Boolean {
        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                text)
        }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
            return false
        val sel = Bundle().apply {
            putInt(AccessibilityNodeInfo
                .ACTION_ARGUMENT_SELECTION_START_INT, cursor)
            putInt(AccessibilityNodeInfo
                .ACTION_ARGUMENT_SELECTION_END_INT, cursor)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
        return true
    }

    /** Delete one character before the cursor (or the selection). */
    fun backspace(): Boolean {
        if (bankingGuardBlocks()) return false
        val node = focusedEditable() ?: return false
        val text = currentText(node)
        if (text.isEmpty()) return true
        var start = node.textSelectionStart
        var end = node.textSelectionEnd
        if (start < 0 || end < 0 || start > text.length || end > text.length) {
            start = text.length; end = text.length
        }
        if (start == end) {
            if (start == 0) return true
            start -= 1
        }
        return setText(node, text.removeRange(start, end), start)
    }

    /** Delete one character after the cursor (or the selection). */
    fun deleteForward(): Boolean {
        if (bankingGuardBlocks()) return false
        val node = focusedEditable() ?: return false
        val text = currentText(node)
        if (text.isEmpty()) return true
        var start = node.textSelectionStart
        var end = node.textSelectionEnd
        if (start < 0 || end < 0 || start > text.length || end > text.length) {
            start = text.length; end = text.length
        }
        if (start == end) {
            if (end >= text.length) return true
            end += 1
        }
        return setText(node, text.removeRange(start, end), start)
    }

    /** Enter: IME action (send/search/go) when available, else newline. */
    fun enter(): Boolean {
        if (bankingGuardBlocks()) return false
        val node = focusedEditable() ?: return false
        if (Build.VERSION.SDK_INT >= 30) {
            val imeEnter = AccessibilityNodeInfo.AccessibilityAction
                .ACTION_IME_ENTER
            if (node.actionList.contains(imeEnter) &&
                node.performAction(imeEnter.id)) return true
        }
        return typeText("\n")
    }

    /** Cursor / selection editing keys from the Mac keyboard. */
    fun editKey(key: String): Boolean {
        if (bankingGuardBlocks()) return false
        val node = focusedEditable() ?: return false
        val text = currentText(node)
        var start = node.textSelectionStart
        var end = node.textSelectionEnd
        if (start < 0 || end < 0) { start = text.length; end = text.length }
        fun select(a: Int, b: Int): Boolean {
            val sel = Bundle().apply {
                putInt(AccessibilityNodeInfo
                    .ACTION_ARGUMENT_SELECTION_START_INT,
                    a.coerceIn(0, text.length))
                putInt(AccessibilityNodeInfo
                    .ACTION_ARGUMENT_SELECTION_END_INT,
                    b.coerceIn(0, text.length))
            }
            return node.performAction(
                AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
        }
        return when (key.lowercase()) {
            "left" -> select(start - 1, start - 1)
            "right" -> select(end + 1, end + 1)
            "up", "home_cursor" -> select(0, 0)
            "down", "end_cursor" -> select(text.length, text.length)
            "select_all" -> select(0, text.length)
            "copy" -> node.performAction(AccessibilityNodeInfo.ACTION_COPY)
            "cut" -> node.performAction(AccessibilityNodeInfo.ACTION_CUT)
            "paste" -> node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            "tab" -> typeText("\t")
            else -> false
        }
    }

    /**
     * Type text into the currently focused editable field. Appends to the
     * existing text. Falls back to clipboard + paste when ACTION_SET_TEXT
     * is not supported by the focused node. Returns false honestly when
     * there is no focused input field.
     */
    fun typeText(text: String): Boolean {
        if (text.isEmpty()) return false
        if (bankingGuardBlocks()) return false
        // Control characters from the Mac keyboard mean editing actions,
        // never literal characters in the field.
        if (text == "\b" || text == "\u007F") return backspace()
        if (text == "\n" || text == "\r") return enter()
        val node = focusedEditable()
        if (node == null) {
            // Gesture-only service (banking safety): screen
            // content padhna band hai, isliye seedha type
            // nahi ho sakta. Text clipboard par rakh do,
            // phone par field long-press karke Paste karo.
            return try {
                val clipboard = getSystemService(
                    Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(
                    ClipData.newPlainText("MyDesk", text))
                android.widget.Toast.makeText(this,
                    "Text copied — long-press the field " +
                        "and tap Paste",
                    android.widget.Toast.LENGTH_SHORT).show()
                true
            } catch (e: Exception) {
                Log.e(TAG, "Clipboard typing failed", e)
                false
            }
        }
        val current = currentText(node)
        var start = node.textSelectionStart
        var end = node.textSelectionEnd
        if (start < 0 || end < 0 || start > current.length ||
            end > current.length) {
            start = current.length; end = current.length
        }
        val updated = current.replaceRange(start, end, text)
        if (setText(node, updated, start + text.length)) return true
        // Fallback: put the text on the clipboard and paste it.
        return try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("MyDesk", text))
            node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        } catch (e: Exception) {
            Log.e(TAG, "Paste fallback failed", e)
            false
        }
    }

    private fun findEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isFocused) return node
        for (i in 0 until node.childCount) {
            val found = findEditable(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    /**
     * Ek screenshot JPEG ke roop mein (Accessibility fallback preview).
     * MediaProjection Allow prompt phone par na aaye to bhi Mac par
     * screen dikhe — dheema hoga, lekin blank nahi. Android 11+ par
     * takeScreenshot chalta hai; purane par null + wajah.
     * Callback hamesha bulaya jaata hai: (jpeg, width, height, error).
     */
    fun takeScreenshotJpeg(
        maxWidth: Int = 540,
        callback: (ByteArray?, Int, Int, String?) -> Unit
    ) {
        if (bankingGuardBlocks()) {
            callback(null, 0, 0,
                "A banking/payment app is open; MyDesk does " +
                    "not take screenshots inside it.")
            return
        }
        // Gesture-only service (banking safety): screenshot
        // capability band hai. Preview MediaProjection
        // Allow prompt se aayega.
        callback(null, 0, 0,
            "Live Control is gesture-only for banking " +
                "safety, so it cannot take screenshots. " +
                "Tap Allow in the screen prompt on the phone.")
        return
        val executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "mydesk-a11y-shot").apply { isDaemon = true }
        }
        try {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY, executor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        var buffer: HardwareBuffer? = null
                        try {
                            buffer = result.hardwareBuffer
                            val full = Bitmap.wrapHardwareBuffer(
                                buffer, result.colorSpace)
                                ?: throw IllegalStateException(
                                    "Screenshot bitmap was empty")
                            // Hardware bitmap ko software copy mein
                            // badlo, warna compress fail hota hai.
                            val soft = full.copy(
                                Bitmap.Config.ARGB_8888, false)
                            full.recycle()
                            val scale = minOf(
                                maxWidth.toFloat() / soft.width, 1f)
                            val w = (soft.width * scale).toInt()
                                .coerceAtLeast(2)
                            val h = (soft.height * scale).toInt()
                                .coerceAtLeast(2)
                            val scaled = if (scale < 1f)
                                Bitmap.createScaledBitmap(soft, w, h, true)
                            else soft
                            val out = ByteArrayOutputStream()
                            scaled.compress(
                                Bitmap.CompressFormat.JPEG, 50, out)
                            if (scaled !== soft) scaled.recycle()
                            soft.recycle()
                            callback(out.toByteArray(), w, h, null)
                        } catch (e: Exception) {
                            Log.e(TAG, "Accessibility screenshot " +
                                "encode failed", e)
                            callback(null, 0, 0,
                                "Screenshot encode failed: ${e.message}")
                        } finally {
                            try { buffer?.close() } catch (_: Exception) {}
                            executor.shutdown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.w(TAG, "Accessibility screenshot failed: " +
                            "code $errorCode")
                        callback(null, 0, 0,
                            if (errorCode == 3)
                                "Accessibility screenshot was throttled " +
                                "by Android (too frequent); retrying slower."
                            else
                                "Accessibility screenshot failed " +
                                "(code $errorCode). Some secure apps " +
                                "block screenshots.")
                        executor.shutdown()
                    }
                })
        } catch (e: Exception) {
            Log.e(TAG, "takeScreenshot call failed", e)
            callback(null, 0, 0,
                "Accessibility screenshot could not start: ${e.message}")
            executor.shutdown()
        }
    }

    /**
     * Global navigation keys: "back", "home", "recents".
     * Notifications toggle hai (rn): pehla click shade khole,
     * dusra click band kare. Shade khula ho to active window
     * SystemUI hoti hai; tab Back se band karo, warna
     * GLOBAL_ACTION_NOTIFICATIONS dobara dabane par kuch
     * phone par shade band nahi hota tha.
     */
    fun key(action: String): Boolean {
        if (bankingGuardBlocks()) return false
        val normalized = action.lowercase()
        // Single-app mirror (rn v3.74): sirf Back chalega.
        // Home / Recents / Notifications (aur shade wala
        // quick_settings) phone par bhi band, chahe Mac ki
        // purani window se command aa jaye. Intentionally
        // handled=true taaki Mac par galat error na dikhe.
        if (AppState.mirrorSingleApp && normalized in setOf(
                "home", "recents", "recent", "overview",
                "notifications", "quick_settings")) {
            lastGestureResult =
                "blocked in single-app mirror: $normalized"
            Log.i(TAG, "Single-app mirror: $normalized blocked, " +
                "only Back is allowed")
            return true
        }
        if (normalized == "notifications") {
            val shadeOpen = try {
                rootInActiveWindow?.packageName?.toString() ==
                    "com.android.systemui"
            } catch (e: Exception) { false }
            return try {
                performGlobalAction(
                    if (shadeOpen) GLOBAL_ACTION_BACK
                    else GLOBAL_ACTION_NOTIFICATIONS)
            } catch (e: Exception) {
                Log.e(TAG, "Notifications toggle failed", e)
                false
            }
        }
        val globalAction = when (normalized) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents", "recent", "overview" -> GLOBAL_ACTION_RECENTS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "lock_screen" -> GLOBAL_ACTION_LOCK_SCREEN
            else -> return false
        }
        return try {
            performGlobalAction(globalAction)
        } catch (e: Exception) {
            Log.e(TAG, "Global action $action failed", e)
            false
        }
    }
}
