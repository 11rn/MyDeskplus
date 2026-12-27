package com.rn.twindesk

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.provider.ContactsContract
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * WhatsApp / Instagram / Facebook link (v1.0.9, rn).
 *
 * - Shortcut tap: asal app khulta hai; app phone par
 *   na ho to uski website browser mein khulti hai.
 * - Notifications: existing NotifListener jo
 *   notification Mac bhejta hai, unhi mein se in teeno
 *   app ki history phone par bhi save hoti hai
 *   (app + bhejnewale ke naam ke saath) aur yahan
 *   dikhti hai. Notification Access off ho to history
 *   nahi banegi — dialog mein saaf likha aata hai.
 * - Reply: jahan notification ka apna Reply action
 *   (RemoteInput) zinda hai, wahin Reply button —
 *   existing NotifListener.reply() wala rasta. Jo
 *   notification phone se hat gayi, uspar reply
 *   mumkin nahi, button bhi nahi dikhta.
 * - Voice WhatsApp message: contact mile to us chat
 *   ke saath message bhara hua WhatsApp khulta hai,
 *   SEND user khud dabata hai. Android kisi dusri
 *   app ko chupke se message bhejne nahi deta — ye
 *   baat khulne se pehle dialog mein saaf dikhti hai,
 *   "bhej diya" kabhi nahi bola jaata. Contact na
 *   mile to WhatsApp share/chooser khulta hai jahan
 *   user khud chat chunta hai.
 */
enum class SocialApp(val display: String,
                     val packages: List<String>,
                     val web: String) {
    WHATSAPP("WhatsApp",
        listOf("com.whatsapp", "com.whatsapp.w4b"),
        "https://www.whatsapp.com/"),
    INSTAGRAM("Instagram",
        listOf("com.instagram.android"),
        "https://www.instagram.com/"),
    FACEBOOK("Facebook",
        listOf("com.facebook.katana",
            "com.facebook.lite"),
        "https://www.facebook.com/");

    companion object {
        fun fromKey(key: String): SocialApp? =
            values().firstOrNull {
                it.display.equals(key, true) }
        fun fromPackage(pkg: String): SocialApp? =
            values().firstOrNull { app ->
                app.packages.any { pkg == it } ||
                    pkg.contains(
                        app.display.lowercase())
            }
    }
}

object SocialLinks {
    const val REQ_CONTACTS = 9102

    private fun installedPackage(
        activity: Activity, app: SocialApp): String? =
        app.packages.firstOrNull { pkg ->
            try {
                activity.packageManager
                    .getPackageInfo(pkg, 0)
                true
            } catch (_: Exception) { false }
        }

    /** Asal app kholo; na ho to website. */
    fun open(activity: Activity, app: SocialApp) {
        val pkg = installedPackage(activity, app)
        if (pkg != null) {
            val launch = activity.packageManager
                .getLaunchIntentForPackage(pkg)
            if (launch != null) {
                try {
                    activity.startActivity(launch)
                    return
                } catch (_: Exception) {}
            }
        }
        try {
            activity.startActivity(Intent(
                Intent.ACTION_VIEW, Uri.parse(app.web)))
            Toast.makeText(activity,
                "${app.display} app phone par nahi " +
                    "mila — website khol di hai.",
                Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
            Toast.makeText(activity,
                "${app.display} khul nahi paya — " +
                    "app bhi nahi hai aur browser " +
                    "bhi nahi mila.",
                Toast.LENGTH_LONG).show()
        }
    }

    // ---- Voice: "WhatsApp par <naam> ko <message>
    // message karo" ----

    /**
     * Naam se phone contact ka number. READ_CONTACTS
     * permission caller pehle pakki kare. Return:
     * number (digits, country code ke saath) ya null
     * (contact nahi mila / ek se zyada alag contact
     * match hue — galat chat kholne se achha chooser).
     */
    fun findContactNumber(activity: Activity,
                          name: String): String? {
        val wanted = name.trim().lowercase()
        if (wanted.isBlank()) return null
        val matches = mutableListOf<Pair<String, String>>()
        try {
            val uri = ContactsContract.CommonDataKinds
                .Phone.CONTENT_URI
            activity.contentResolver.query(uri,
                arrayOf(
                    ContactsContract.CommonDataKinds
                        .Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds
                        .Phone.NUMBER),
                null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val display = c.getString(0)
                        ?.trim().orEmpty()
                    val number = c.getString(1)
                        ?.trim().orEmpty()
                    if (display.isEmpty() ||
                        number.isEmpty()) continue
                    val lower = display.lowercase()
                    if (lower == wanted ||
                        lower.startsWith("$wanted ") ||
                        lower.split(" ").firstOrNull() ==
                            wanted)
                        matches += display to number
                }
            }
        } catch (_: Exception) { return null }
        if (matches.isEmpty()) return null
        // Exact naam wale pehle; alag-alag naam match
        // hue to andaza nahi — chooser khulega.
        val exact = matches.filter {
            it.first.equals(name.trim(), true) }
        val pool = if (exact.isNotEmpty()) exact
            else matches
        if (pool.map { it.first.lowercase() }
                .distinct().size > 1) return null
        return normalizeNumber(pool.first().second)
    }

    private fun normalizeNumber(raw: String): String? {
        var digits = raw.filter { it.isDigit() }
        if (digits.startsWith("00"))
            digits = digits.drop(2)
        // 10-digit Indian number / 0 se shuru: 91 jodo,
        // warna wa.me chat khulegi hi nahi.
        if (digits.length == 11 &&
            digits.startsWith("0"))
            digits = "91" + digits.drop(1)
        if (digits.length == 10)
            digits = "91$digits"
        return if (digits.length in 11..15) digits
            else null
    }

    /**
     * Voice command execute: pehle saaf dialog (SEND
     * khud dabana hai, chupke se nahi bhej sakte),
     * phir contact mila to bhari chat, na mila to
     * WhatsApp share/chooser.
     */
    fun whatsappVoiceMessage(activity: Activity,
                             name: String,
                             message: String) {
        if (activity.checkSelfPermission(
                Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED) {
            // Caller pending rakhkar permission maange;
            // yahan seedha chooser par girna galat hoga.
            AlertDialog.Builder(activity,
                AppTheme.dialogTheme(activity))
                .setTitle("WhatsApp message")
                .setMessage("Contact dhoondhne ke " +
                    "liye Contacts permission " +
                    "chahiye. Allow karo, phir " +
                    "command dobara bolo — ya " +
                    "bina contact ke WhatsApp " +
                    "chooser kholo jahan chat " +
                    "tum khud chunoge.")
                .setPositiveButton(
                    "Contacts Allow karo") { _, _ ->
                    activity.requestPermissions(
                        arrayOf(Manifest.permission
                            .READ_CONTACTS),
                        REQ_CONTACTS)
                }
                .setNeutralButton(
                    "Chooser kholo") { _, _ ->
                    openWhatsappShare(activity,
                        message)
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        val number = findContactNumber(activity, name)
        val body = if (number != null)
            "\"$name\" ki WhatsApp chat message " +
                "bhara hua khulegi:\n\n\"$message\"\n\n" +
                "SEND tumhe khud dabana hai — " +
                "Android kisi app ko chupke se " +
                "WhatsApp message bhejne nahi " +
                "deta, isliye message abhi gaya " +
                "nahi hai."
        else
            "\"$name\" naam ka contact nahi mila " +
                "(ya ek se zyada mile). WhatsApp " +
                "chooser khulega — chat tum khud " +
                "chunoge, message bhara milega:\n\n" +
                "\"$message\"\n\nSEND tumhe khud " +
                "dabana hai — Android chupke se " +
                "message bhejne nahi deta, " +
                "message abhi gaya nahi hai."
        AlertDialog.Builder(activity,
            AppTheme.dialogTheme(activity))
            .setTitle("WhatsApp par $name")
            .setMessage(body)
            .setPositiveButton("WhatsApp kholo") { _, _ ->
                if (number != null)
                    openWhatsappChat(activity,
                        number, message)
                else openWhatsappShare(activity,
                    message)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openWhatsappChat(activity: Activity,
                                 number: String,
                                 message: String) {
        val text = URLEncoder.encode(message, "UTF-8")
            .replace("+", "%20")
        val uri = Uri.parse(
            "https://wa.me/$number?text=$text")
        val pkg = installedPackage(
            activity, SocialApp.WHATSAPP)
        try {
            val intent = Intent(Intent.ACTION_VIEW, uri)
            if (pkg != null) intent.setPackage(pkg)
            activity.startActivity(intent)
        } catch (_: Exception) {
            // Chat na khule to chooser hi sahi rasta.
            openWhatsappShare(activity, message)
        }
    }

    private fun openWhatsappShare(activity: Activity,
                                  message: String) {
        val pkg = installedPackage(
            activity, SocialApp.WHATSAPP)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, message)
        }
        try {
            if (pkg != null) {
                send.setPackage(pkg)
                activity.startActivity(send)
            } else {
                activity.startActivity(
                    Intent.createChooser(send,
                        "Message kise bhejna hai?"))
                Toast.makeText(activity,
                    "WhatsApp app phone par nahi " +
                        "hai — share chooser khol " +
                        "diya hai.",
                    Toast.LENGTH_LONG).show()
            }
        } catch (_: Exception) {
            Toast.makeText(activity,
                "WhatsApp khul nahi paya.",
                Toast.LENGTH_LONG).show()
        }
    }

    // ---- Notifications dialog (history + reply) ----

    fun showNotifications(activity: Activity) {
        val density = activity.resources
            .displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        fun rounded(fill: Int, r: Int, stroke: Int) =
            GradientDrawable().apply {
                setColor(fill)
                cornerRadius = dp(r).toFloat()
                setStroke(dp(1), stroke)
            }
        val history = NotifListener
            .socialHistory(activity)
        val host = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        host.addView(TextView(activity).apply {
            text = "WhatsApp, Instagram aur " +
                "Facebook ke notification yahan " +
                "naam ke saath dikhte hain. Reply " +
                "sirf wahi milega jahan " +
                "notification ka apna Reply " +
                "button abhi zinda hai."
            textSize = 12f
            setTextColor(AppTheme.muted(activity))
            setPadding(0, 0, 0, dp(10))
        })
        if (history.isEmpty()) {
            val access = NotifListener
                .hasAccess(activity)
            host.addView(TextView(activity).apply {
                text = if (access)
                    "Abhi koi notification history " +
                        "nahi hai. WhatsApp / " +
                        "Instagram / Facebook ka " +
                        "notification aate hi yahan " +
                        "dikhega."
                else
                    "Notification Access off hai, " +
                        "isliye in app ke " +
                        "notification yahan nahi " +
                        "aa sakte. Pehle MyDesk ko " +
                        "Notification Access do."
                textSize = 13.5f
                setTextColor(AppTheme.ink(activity))
            })
            if (!access) host.addView(
                Button(activity).apply {
                    text = "Notification Access kholo"
                    isAllCaps = false
                    setTextColor(AppTheme.ink(activity))
                    background = rounded(
                        AppTheme.card2(activity), 12,
                        AppTheme.stroke(activity))
                    layoutParams =
                        LinearLayout.LayoutParams(-1, -2)
                            .apply { topMargin = dp(12) }
                    setOnClickListener {
                        try {
                            activity.startActivity(
                                Intent(Settings
                                    .ACTION_NOTIFICATION_LISTENER_SETTINGS))
                        } catch (_: Exception) {}
                    }
                })
        }
        val timeFmt = SimpleDateFormat(
            "dd MMM, hh:mm a", Locale.getDefault())
        for (item in history) {
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(
                    AppTheme.card2(activity), 14,
                    AppTheme.stroke(activity))
                setPadding(dp(12), dp(10),
                    dp(12), dp(10))
                layoutParams =
                    LinearLayout.LayoutParams(-1, -2)
                        .apply { bottomMargin = dp(10) }
                isClickable = true
                setOnClickListener {
                    SocialApp.fromPackage(item.pkg)
                        ?.let { open(activity, it) }
                }
            }
            val who = item.sender.ifBlank { item.title }
            card.addView(TextView(activity).apply {
                text = "${item.app}" +
                    (if (who.isNotBlank())
                        " • $who" else "") +
                    "  ·  " +
                    timeFmt.format(Date(item.at))
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(AppTheme.ink(activity))
            })
            if (item.title.isNotBlank() &&
                item.title != who)
                card.addView(TextView(activity).apply {
                    text = item.title
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(
                        AppTheme.ink(activity))
                    setPadding(0, dp(3), 0, 0)
                })
            if (item.text.isNotBlank())
                card.addView(TextView(activity).apply {
                    text = item.text
                    textSize = 13f
                    setTextColor(
                        AppTheme.muted(activity))
                    setPadding(0, dp(3), 0, 0)
                })
            if (NotifListener.canReplyNow(
                    item.key, item.pkg)) {
                card.addView(Button(activity).apply {
                    text = "Reply"
                    isAllCaps = false
                    setTextColor(
                        AppTheme.onPrimary(activity))
                    background = rounded(
                        AppTheme.teal(activity), 12,
                        AppTheme.stroke(activity))
                    layoutParams =
                        LinearLayout.LayoutParams(-2, -2)
                            .apply { topMargin = dp(8) }
                    setOnClickListener {
                        replyDialog(activity, item)
                    }
                })
            }
            host.addView(card)
        }
        AlertDialog.Builder(activity,
            AppTheme.dialogTheme(activity))
            .setTitle("Notifications")
            .setView(ScrollView(activity).apply {
                addView(host)
            })
            .setPositiveButton("Band karo", null)
            .show()
    }

    private fun replyDialog(
        activity: Activity,
        item: NotifListener.SocialNotif) {
        val density = activity.resources
            .displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val input = EditText(activity).apply {
            hint = "Reply likho"
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setTextColor(AppTheme.ink(activity))
            setHintTextColor(AppTheme.muted(activity))
        }
        val host = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(TextView(activity).apply {
                text = "${item.app} • " +
                    item.sender.ifBlank { item.title }
                textSize = 12.5f
                setTextColor(AppTheme.muted(activity))
                setPadding(0, 0, 0, dp(8))
            })
            addView(input)
        }
        AlertDialog.Builder(activity,
            AppTheme.dialogTheme(activity))
            .setTitle("Reply")
            .setView(host)
            .setPositiveButton("Reply bhejo") { _, _ ->
                val text = input.text.toString().trim()
                if (text.isEmpty()) {
                    Toast.makeText(activity,
                        "Reply khaali hai.",
                        Toast.LENGTH_SHORT).show()
                } else {
                    val error = NotifListener.reply(
                        activity, item.key, text,
                        item.pkg, item.title, item.text)
                    Toast.makeText(activity,
                        if (error.isEmpty())
                            "Reply bhej diya ✓"
                        else error,
                        Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
