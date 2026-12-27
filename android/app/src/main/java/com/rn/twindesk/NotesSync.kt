package com.rn.twindesk

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * Notes sync (v1.0.9): note phone par likho, connected
 * Mac/PC par bhi dikhe — aur wahan likha note phone
 * par. Sirf local network (existing encrypted MyDesk
 * command channel), koi cloud nahi: note phone ke
 * apne storage mein rehta hai aur sirf connected
 * Mac/PC ko jaata hai.
 *
 * Desktop contract (Mac/PC dono):
 *  - "note_upsert"  {note:{id,title,body,updatedAt}}
 *  - "note_delete"  {note:{id,updatedAt,deleted:true}}
 *  - "notes_request" {requestId} — dusri taraf
 *    "notes_list" {requestId, notes:[note,...]} bheje
 *  - "notes_list"   {notes:[...]} — merge hota hai
 * Merge: id se, naya updatedAt jeet-ta hai
 * (last-write-wins); delete tombstone rehta hai taaki
 * purani copy note ko wapas zinda na kare.
 * updatedAt epoch millis; seconds aaye to bhi chalega.
 */
object NotesSync {

    private const val TAG = "MyDeskNotes"
    private const val PREF_KEY = "notes_json"

    data class Note(
        val id: String,
        val title: String,
        val body: String,
        val updatedAt: Long,
        val deleted: Boolean = false
    )

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile var syncStatus: String = ""
        private set

    fun addListener(l: () -> Unit) {
        if (!listeners.contains(l)) listeners.add(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    private fun notifyChanged() {
        listeners.forEach { try { it() } catch (_: Exception) {} }
    }

    private fun setStatus(text: String) {
        syncStatus = text
        notifyChanged()
    }

    // ------------------------------------------------ store

    @Synchronized
    private fun loadAll(ctx: Context): MutableList<Note> {
        val raw = Hub.prefs(ctx).getString(PREF_KEY, "[]") ?: "[]"
        val out = mutableListOf<Note>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                parseNote(o)?.let { out.add(it) }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Notes load failed", e)
        }
        return out
    }

    @Synchronized
    private fun saveAll(ctx: Context, notes: List<Note>) {
        val arr = JSONArray()
        notes.forEach { arr.put(noteJson(it)) }
        Hub.prefs(ctx).edit().putString(PREF_KEY, arr.toString())
            .apply()
    }

    fun notes(ctx: Context): List<Note> =
        loadAll(ctx).filter { !it.deleted }
            .sortedByDescending { it.updatedAt }

    private fun noteJson(n: Note): JSONObject = JSONObject()
        .put("id", n.id)
        .put("title", n.title)
        .put("body", n.body)
        .put("updatedAt", n.updatedAt)
        .put("deleted", n.deleted)

    private fun parseNote(o: JSONObject): Note? {
        val id = o.optString("id").trim()
        if (id.isBlank()) return null
        var updated = o.optLong("updatedAt", 0L)
        if (updated == 0L) updated = o.optLong("updated_at", 0L)
        if (updated == 0L) updated = o.optLong("ts", 0L)
        // Seconds mein aaya ho to millis banao.
        if (updated in 1 until 10_000_000_000L) updated *= 1000L
        return Note(
            id = id,
            title = o.optString("title"),
            body = o.optString("body")
                .ifBlank { o.optString("text") },
            updatedAt = updated,
            deleted = o.optBoolean("deleted", false)
        )
    }

    /** Ek note merge karo; asal mein badla to true. */
    @Synchronized
    private fun merge(ctx: Context, incoming: Note): Boolean {
        val all = loadAll(ctx)
        val idx = all.indexOfFirst { it.id == incoming.id }
        if (idx < 0) {
            all.add(incoming)
            saveAll(ctx, all)
            return true
        }
        if (incoming.updatedAt > all[idx].updatedAt) {
            all[idx] = incoming
            saveAll(ctx, all)
            return true
        }
        return false
    }

    // ------------------------------------------------ local edit

    /** Note banao/badlo, phone par save + connected
     *  Mac/PC ko bhejo. Status syncStatus mein. */
    fun upsert(ctx: Context, id: String?,
               title: String, body: String): Note {
        val note = Note(
            id = id?.takeIf { it.isNotBlank() }
                ?: java.util.UUID.randomUUID().toString(),
            title = title.trim(),
            body = body,
            updatedAt = System.currentTimeMillis(),
            deleted = false
        )
        merge(ctx, note)
        notifyChanged()
        pushToDesktops(ctx, "note_upsert", note)
        return note
    }

    fun delete(ctx: Context, id: String) {
        val existing = loadAll(ctx).firstOrNull { it.id == id }
            ?: return
        val tomb = existing.copy(
            updatedAt = System.currentTimeMillis(),
            deleted = true)
        merge(ctx, tomb)
        notifyChanged()
        pushToDesktops(ctx, "note_delete", tomb)
    }

    private fun pushToDesktops(
        ctx: Context, action: String, note: Note
    ) {
        val targets = mutableListOf<String>()
        if (AppState.connected) targets.add("mac")
        if (AppState.pcConnected) targets.add("pc")
        if (targets.isEmpty()) {
            setStatus("Saved on this phone. Mac/PC is not " +
                "connected — the note will sync when you " +
                "connect and open Notes / tap Sync.")
            return
        }
        val appCtx = ctx.applicationContext
        thread(name = "mydesk-notes-push") {
            val sent = mutableListOf<String>()
            val failed = mutableListOf<String>()
            for (device in targets) {
                val r = UniversalSearch.sendToDesktop(
                    appCtx, device, action,
                    JSONObject().put("note", noteJson(note)))
                if (r is Hub.Result.Ok)
                    sent.add(UniversalSearch.deviceLabel(device))
                else failed.add(
                    UniversalSearch.deviceLabel(device))
            }
            setStatus(when {
                failed.isEmpty() ->
                    "Synced to ${sent.joinToString(" and ")} ✓"
                sent.isEmpty() ->
                    "Saved on this phone. Could not reach " +
                        "${failed.joinToString(" and ")} — " +
                        "tap Sync when connected."
                else ->
                    "Synced to ${sent.joinToString(" and ")}; " +
                        "could not reach " +
                        failed.joinToString(" and ") + "."
            })
        }
    }

    /** Connected Mac/PC se unke notes maango + apne
     *  saare notes unhe bhejo, taaki teeno ek jaise
     *  ho jayein. Connected na ho to saaf status. */
    fun syncNow(ctx: Context) {
        val targets = mutableListOf<String>()
        if (AppState.connected) targets.add("mac")
        if (AppState.pcConnected) targets.add("pc")
        if (targets.isEmpty()) {
            setStatus("Mac/PC is not connected. Notes are " +
                "saved on this phone and will sync over " +
                "your local network when you connect.")
            return
        }
        val appCtx = ctx.applicationContext
        setStatus("Syncing notes with " +
            targets.joinToString(" and ") {
                UniversalSearch.deviceLabel(it)
            } + "…")
        thread(name = "mydesk-notes-sync") {
            val mine = JSONArray()
            loadAll(appCtx).forEach { mine.put(noteJson(it)) }
            var okCount = 0
            for (device in targets) {
                val list = UniversalSearch.sendToDesktop(
                    appCtx, device, "notes_list",
                    JSONObject().put("notes", mine))
                val req = UniversalSearch.sendToDesktop(
                    appCtx, device, "notes_request",
                    JSONObject().put("requestId",
                        UniversalSearch.newId()))
                if (list is Hub.Result.Ok ||
                    req is Hub.Result.Ok
                ) okCount++
            }
            setStatus(
                if (okCount == targets.size)
                    "Notes sync sent to " +
                        targets.joinToString(" and ") {
                            UniversalSearch.deviceLabel(it)
                        } + " ✓"
                else "Notes could not sync — check the " +
                    "connection and tap Sync again.")
        }
    }

    // ------------------------------------------------ desktop se aaya

    /** note_upsert / note_delete / notes_list /
     *  notes_request — source "mac" ya "pc". */
    fun onDesktopCommand(
        ctx: Context, source: String,
        action: String, data: JSONObject
    ) {
        when (action) {
            "note_upsert", "note_delete" -> {
                val o = data.optJSONObject("note") ?: data
                val note = parseNote(o) ?: return
                val fixed = if (action == "note_delete" &&
                    !note.deleted
                ) note.copy(deleted = true) else note
                if (merge(ctx, fixed)) {
                    notifyChanged()
                    setStatus("Note updated from " +
                        UniversalSearch.deviceLabel(source))
                }
            }
            "notes_list" -> {
                val arr = data.optJSONArray("notes")
                    ?: return
                var changed = 0
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val note = parseNote(o) ?: continue
                    if (merge(ctx, note)) changed++
                }
                if (changed > 0) {
                    notifyChanged()
                    setStatus("$changed " +
                        (if (changed == 1) "note"
                        else "notes") +
                        " synced from " +
                        UniversalSearch.deviceLabel(source))
                }
            }
            "notes_request" -> {
                val appCtx = ctx.applicationContext
                val rid = data.optString("requestId")
                thread(name = "mydesk-notes-reply") {
                    val arr = JSONArray()
                    loadAll(appCtx).forEach {
                        arr.put(noteJson(it))
                    }
                    UniversalSearch.sendToDesktop(
                        appCtx, source, "notes_list",
                        JSONObject()
                            .put("requestId", rid)
                            .put("notes", arr))
                }
            }
        }
    }
}
