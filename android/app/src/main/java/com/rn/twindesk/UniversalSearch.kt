package com.rn.twindesk

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * Universal Search (v1.0.9): ek search, teeno device —
 * phone apni storage khud search karta hai, connected
 * Mac/PC se unki file list maangta hai. Har result ke
 * saath device + folder location dikhta hai.
 *
 * Desktop contract (Mac/PC dono, existing encrypted
 * command channel par):
 *  - Phone -> desktop:  "file_search_request"
 *      {requestId, query, limit}
 *  - Desktop -> phone:  "file_search_results"
 *      {requestId, query, device:"mac"|"pc",
 *       deviceName, error?,
 *       results:[{name, path, folder, dir, size}]}
 *    ("files" array aur folder ki jagah parent/dirPath
 *     bhi chalega — parser tolerant hai.)
 *  - Desktop -> phone search (desktop par Universal
 *    Search phone ki list maange): wahi
 *    "file_search_request" phone ko aata hai, phone
 *    "file_search_results" device:"phone" ke saath
 *    jawab deta hai.
 *
 * Result se Save/Copy (tap -> Save to Mac/PC/Phone,
 * sirf connected device):
 *  - Phone file -> Mac: existing encrypted upload +
 *    "file_ready". Phone file -> PC: existing
 *    /api/save-to-pc. Phone file -> Phone: Downloads
 *    mein copy.
 *  - Desktop file -> dusra device: phone desktop ko
 *    "file_search_send" {copyId, path, name, to}
 *    bhejta hai; desktop file apne hub par rakh kar
 *    "file_ready" {name, copyId} bhejta hai; phone
 *    download karke (progress ke saath) Phone
 *    Downloads mein rakhta hai ya dusre desktop ko
 *    relay karta hai (Mac->PC / PC->Mac phone hokar).
 *  - Desktop file -> wahi desktop: "file_search_copy"
 *    {copyId, path, name}; desktop apne Downloads
 *    mein copy karke "file_search_copy_result"
 *    {copyId, ok, error, path} bhejta hai.
 *  - Desktop file na bhej sake to
 *    "file_search_send_result" {copyId, ok:false,
 *    error} — phone par saaf failure dikhta hai.
 *  - Desktop -> phone Find: "file_reveal"
 *    {id, name, path, dir}; phone folder khol/
 *    highlight karke "file_reveal_result"
 *    {id, ok, message} se confirm karta hai.
 */
object UniversalSearch {

    private const val TAG = "MyDeskSearch"

    data class Hit(
        val device: String,       // phone | mac | pc
        val deviceName: String,
        val name: String,
        val path: String,
        val folder: String,
        val isDir: Boolean,
        val size: Long
    )

    @Volatile var requestId: String = ""
        private set
    @Volatile var query: String = ""
        private set

    private val hitsLock = Object()
    private val hits = mutableListOf<Hit>()
    private val statusByDevice =
        java.util.concurrent.ConcurrentHashMap<String, String>()

    @Volatile var copyStatus: String = ""
        private set
    @Volatile var copyProgress: Int = -1  // -1 = nahi dikhana
        private set
    @Volatile var copyBusy: Boolean = false
        private set

    /** Find/reveal ka haal (search screen par dikhta
     *  hai); success sirf desktop confirm ke baad. */
    @Volatile var revealStatus: String = ""
        private set

    fun setRevealStatus(text: String) {
        revealStatus = text
        notifyChanged()
        AppState.setLiveStatus(text)
        AppState.notifyChanged()
    }

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(l: () -> Unit) {
        if (!listeners.contains(l)) listeners.add(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    private fun notifyChanged() {
        listeners.forEach { try { it() } catch (_: Exception) {} }
    }

    fun begin(id: String, q: String) {
        requestId = id
        query = q
        synchronized(hitsLock) { hits.clear() }
        statusByDevice.clear()
        notifyChanged()
    }

    fun setStatus(device: String, text: String) {
        statusByDevice[device] = text
        notifyChanged()
    }

    fun status(device: String): String =
        statusByDevice[device] ?: ""

    fun allHits(): List<Hit> = synchronized(hitsLock) {
        // Device order: Phone, Mac, PC — har device ke
        // andar naam se.
        val order = mapOf("phone" to 0, "mac" to 1, "pc" to 2)
        hits.sortedWith(
            compareBy<Hit> { order[it.device] ?: 3 }
                .thenBy { it.name.lowercase() })
    }

    fun addHits(device: String, list: List<Hit>) {
        synchronized(hitsLock) {
            hits.removeAll { it.device == device }
            hits.addAll(list)
        }
        notifyChanged()
    }

    fun deviceLabel(device: String): String = when (device) {
        "phone" -> "Phone"
        "mac" -> AppState.macName.ifBlank { "Mac" }
        "pc" -> AppState.pcName.ifBlank { "Windows PC" }
        else -> device
    }

    fun isConnected(device: String): Boolean = when (device) {
        "phone" -> true
        "mac" -> AppState.connected
        "pc" -> AppState.pcConnected
        else -> false
    }

    // ------------------------------------------------ desktop replies

    /** Desktop se aaya file_search_results. */
    fun onResults(source: String, data: JSONObject) {
        val rid = data.optString("requestId")
        if (rid.isNotBlank() && requestId.isNotBlank() &&
            rid != requestId
        ) {
            Log.i(TAG, "Stale search results ignored ($source)")
            return
        }
        // Live typing stale guard: requestId na aaye to
        // reply ki query current query se milni chahiye,
        // warna purani query ka result naye par nahi.
        val replyQuery = data.optString("query").trim()
        if (rid.isBlank() && replyQuery.isNotBlank() &&
            query.isNotBlank() &&
            !replyQuery.equals(query, ignoreCase = true)
        ) {
            Log.i(TAG, "Stale search results ignored " +
                "($source, query mismatch)")
            return
        }
        val device = data.optString("device")
            .ifBlank { source }
        val deviceName = data.optString("deviceName")
            .ifBlank { deviceLabel(device) }
        val error = data.optString("error")
        val array = data.optJSONArray("results")
            ?: data.optJSONArray("files")
            ?: JSONArray()
        val list = mutableListOf<Hit>()
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val name = o.optString("name")
                .ifBlank {
                    o.optString("path")
                        .substringAfterLast('/')
                        .substringAfterLast('\\')
                }
            if (name.isBlank()) continue
            val path = o.optString("path").ifBlank { name }
            val folder = o.optString("folder")
                .ifBlank { o.optString("parent") }
                .ifBlank { o.optString("dirPath") }
                .ifBlank {
                    path.substringBeforeLast('/', "")
                        .substringBeforeLast('\\', "")
                }
            list.add(
                Hit(
                    device = device,
                    deviceName = deviceName,
                    name = name,
                    path = path,
                    folder = folder,
                    isDir = o.optBoolean("dir", false) ||
                        o.optBoolean("isDir", false) ||
                        o.optBoolean("directory", false),
                    size = o.optLong("size", -1L)
                ))
        }
        addHits(device, list)
        setStatus(
            device, when {
                error.isNotBlank() ->
                    "${deviceLabel(device)}: $error"
                list.isEmpty() ->
                    "${deviceLabel(device)}: no matches"
                else ->
                    "${deviceLabel(device)}: ${list.size} " +
                        if (list.size == 1) "result" else "results"
            })
    }

    /** Desktop ne phone ki list maangi — search karke jawab do. */
    fun handleDesktopSearchRequest(
        ctx: Context, source: String, data: JSONObject
    ) {
        val q = data.optString("query").trim()
        val rid = data.optString("requestId")
        val limit = data.optInt("limit", 100).coerceIn(1, 200)
        thread(name = "mydesk-search-reply") {
            val (list, note) = try {
                searchPhone(ctx, q, limit)
            } catch (e: Exception) {
                Log.e(TAG, "Phone search failed", e)
                emptyList<Hit>() to
                    ("Phone search failed: " +
                        (e.message ?: "unknown error"))
            }
            val results = JSONArray()
            list.forEach { h ->
                results.put(
                    JSONObject()
                        .put("name", h.name)
                        .put("path", h.path)
                        .put("folder", h.folder)
                        .put("dir", h.isDir)
                        .put("size", h.size))
            }
            val reply = JSONObject()
                .put("requestId", rid)
                .put("query", q)
                .put("device", "phone")
                .put("deviceName", Hub.phoneName(ctx))
                .put("results", results)
            if (note != null) reply.put("error", note)
            val r = sendToDesktop(ctx, source,
                "file_search_results", reply)
            if (r is Hub.Result.Err)
                Log.w(TAG, "Search reply to $source failed: " +
                    r.message)
        }
    }

    fun sendToDesktop(
        ctx: Context, device: String,
        action: String, data: JSONObject
    ): Hub.Result = when (device) {
        "mac" -> Hub.sendCommandDetailed(
            ctx, "desktop", action, data)
        "pc" -> Hub.sendCommandTo(
            Hub.pcIp(ctx), Hub.pcPort(ctx), Hub.pcPin(ctx),
            action, data)
        else -> Hub.Result.Err("Unknown device: $device")
    }

    // ------------------------------------------------ phone search

    private fun hasAllFilesAccess(): Boolean =
        Build.VERSION.SDK_INT < 30 ||
            Environment.isExternalStorageManager()

    /**
     * Phone storage search. All Files Access ho to
     * poori storage; na ho to aam folder + MediaStore,
     * aur note mein saaf wajah. Naam par match
     * (case-insensitive, saare shabd naam mein hon).
     */
    fun searchPhone(
        ctx: Context, q: String, limit: Int = 100
    ): Pair<List<Hit>, String?> {
        val query = q.trim().lowercase()
        if (query.isBlank()) return emptyList<Hit>() to null
        val tokens = query.split(Regex("\\s+"))
            .filter { it.isNotBlank() }
        fun matches(name: String): Boolean {
            val n = name.lowercase()
            return tokens.all { n.contains(it) }
        }
        val root = Environment.getExternalStorageDirectory()
        val full = hasAllFilesAccess()
        val found = mutableListOf<Hit>()
        val seenPaths = HashSet<String>()
        fun addHit(h: Hit) {
            if (seenPaths.add(h.path.lowercase()))
                found.add(h)
        }
        // 1) MediaStore pehle (v1.0.10): indexed hai,
        //    poori storage ghumne se pehle hi aam
        //    photo/video/document mil jaate hain —
        //    All Files Access ho tab bhi. Pehle ye
        //    sirf bina-access par chalta tha aur BFS
        //    DCIM ke hazaaron file mein atka rehta tha,
        //    Mac par phone result aata hi nahi tha.
        try {
            val uri = MediaStore.Files
                .getContentUri("external")
            val projection = arrayOf(
                MediaStore.Files.FileColumns.DISPLAY_NAME,
                MediaStore.Files.FileColumns.RELATIVE_PATH,
                MediaStore.Files.FileColumns.SIZE
            )
            ctx.contentResolver.query(
                uri, projection,
                "${MediaStore.Files.FileColumns.DISPLAY_NAME}" +
                    " LIKE ?",
                arrayOf("%${tokens.first()}%"),
                null
            )?.use { cursor ->
                while (cursor.moveToNext() &&
                    found.size < limit * 2
                ) {
                    val name = cursor.getString(0) ?: continue
                    if (!matches(name)) continue
                    val folder = (cursor.getString(1) ?: "")
                        .trim('/')
                    val path = if (folder.isBlank()) name
                    else "$folder/$name"
                    addHit(Hit(
                        "phone", Hub.phoneName(ctx),
                        name, path, folder, false,
                        cursor.getLong(2)))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "MediaStore search failed", e)
        }
        // 2) Filesystem BFS: aam folder pehle
        //    (Download/DCIM/Documents...), phir baaki
        //    storage. Rel path queue ke saath chalta
        //    hai — har file par canonicalPath (disk
        //    stat) nahi.
        val common = listOf(
            "Download", "Downloads", "DCIM", "Pictures",
            "Documents", "Movies", "Music", "WhatsApp")
        val starts: List<Pair<File, String>> =
            common.map { File(root, it) to it }
                .filter { it.first.isDirectory } +
            if (full) listOf(root to "") else emptyList()
        val deadline = System.currentTimeMillis() + 8_000L
        var visited = 0
        val queue = ArrayDeque<Triple<File, String, Int>>()
        starts.forEach { queue.add(Triple(it.first, it.second, 0)) }
        val queuedDirs = HashSet<String>()
        while (queue.isNotEmpty() && found.size < limit * 2) {
            if (System.currentTimeMillis() > deadline) break
            if (visited > 30_000) break
            val (dir, dirRel, depth) = queue.removeFirst()
            if (!queuedDirs.add(dirRel.lowercase())) continue
            val children = try {
                dir.listFiles()
            } catch (_: Exception) {
                null
            } ?: continue
            for (f in children) {
                visited++
                if (f.name.startsWith(".")) continue
                val rel = if (dirRel.isEmpty()) f.name
                    else "$dirRel/${f.name}"
                if (rel == "Android/data" ||
                    rel == "Android/obb" ||
                    rel.startsWith("Android/data/") ||
                    rel.startsWith("Android/obb/")
                ) continue
                val isDir = f.isDirectory
                if (matches(f.name)) {
                    addHit(Hit(
                        device = "phone",
                        deviceName = Hub.phoneName(ctx),
                        name = f.name,
                        path = rel,
                        folder = dirRel,
                        isDir = isDir,
                        size = if (isDir) -1L
                        else try {
                            f.length()
                        } catch (_: Exception) {
                            -1L
                        }))
                    if (found.size >= limit * 2) break
                }
                if (isDir && depth < 7)
                    queue.add(Triple(f, rel, depth + 1))
            }
        }
        val sorted = found
            .sortedWith(
                compareByDescending<Hit> {
                    it.name.lowercase().startsWith(query)
                }.thenBy { it.name.lowercase() })
            .take(limit)
        val note = if (!full)
            "All Files Access is off on the phone, so " +
                "only common folders were searched. " +
                "Allow it in Settings for full storage search."
        else null
        return sorted to note
    }

    fun phoneFile(relPath: String): File? {
        val root = Environment.getExternalStorageDirectory()
            .canonicalFile
        val clean = relPath.replace('\\', '/').trim('/')
        if (clean.isBlank()) return null
        val f = File(root, clean).canonicalFile
        return if (f.path == root.path ||
            f.path.startsWith(root.path + File.separator)
        ) f else null
    }

    // ------------------------------------------------ save / copy

    private fun setCopy(text: String, progress: Int = -1,
                        busy: Boolean = true) {
        copyStatus = text
        copyProgress = progress
        copyBusy = busy
        notifyChanged()
        AppState.setLiveStatus(text, hold = busy)
        AppState.notifyChanged()
    }

    private fun copyDone(text: String) = setCopy(text, 100, false)

    /** File wala done (rn, 28 Dec 2026): status box
     *  mein "<name> (received from/sent to ...)" aur
     *  tap par wahi local file khulti hai. */
    private fun copyDoneFile(text: String, name: String,
                             uri: String,
                             location: String) {
        setCopy(text, 100, false)
        AppState.setLiveFileStatus(text, name, uri,
            location)
        AppState.notifyChanged()
    }
    private fun copyFailed(text: String) = setCopy(text, -1, false)

    @Volatile private var pendingCopyId: String = ""
    @Volatile private var pendingSource: String = ""
    @Volatile private var pendingDest: String = ""
    @Volatile private var pendingName: String = ""

    private fun clearPending() {
        pendingCopyId = ""
        pendingSource = ""
        pendingDest = ""
        pendingName = ""
    }

    /**
     * Result ko [dest] device mein save/copy karo.
     * Sirf connected device (phone hamesha). Progress,
     * success, failure copyStatus/copyProgress mein.
     */
    fun saveCopy(ctx: Context, hit: Hit, dest: String) {
        if (copyBusy) {
            copyFailed("Another copy is already running. " +
                "Wait for it to finish.")
            return
        }
        if (!isConnected(dest)) {
            copyFailed(
                "${deviceLabel(dest)} is not connected. " +
                    "Connect it first, then save again.")
            return
        }
        if (hit.device != "phone" && !isConnected(hit.device)) {
            copyFailed(
                "${deviceLabel(hit.device)} is not connected " +
                    "any more, so the file cannot be copied.")
            return
        }
        val appCtx = ctx.applicationContext
        thread(name = "mydesk-search-copy") {
            try {
                when {
                    hit.device == "phone" ->
                        copyFromPhone(appCtx, hit, dest)
                    hit.device == dest ->
                        copyWithinDesktop(appCtx, hit, dest)
                    else -> requestDesktopSend(appCtx, hit, dest)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Search copy failed", e)
                clearPending()
                copyFailed("Copy failed: " +
                    (e.message ?: "unknown error"))
            }
        }
    }

    // ------------------------------------------------ find / reveal
    // Protocol (desktop side bhi yahi naam handle
    // karegi, existing encrypted command channel):
    //  - Phone -> desktop: "file_search_reveal"
    //      {requestId, path, name, folder, device}
    //  - Desktop -> phone: "file_search_reveal_result"
    //      {requestId, ok, error?, path?}
    // Desktop file ko uske asal folder mein reveal/
    // highlight karke hi ok:true bheje; phone success
    // sirf us confirm par dikhata hai, pehle nahi.
    @Volatile private var pendingRevealId: String = ""
    @Volatile private var pendingRevealDevice: String = ""
    @Volatile private var pendingRevealName: String = ""

    fun revealOnDesktop(ctx: Context, hit: Hit) {
        if (hit.device != "mac" && hit.device != "pc") {
            setRevealStatus(
                "\"${hit.name}\" is on this phone.")
            return
        }
        if (!isConnected(hit.device)) {
            setRevealStatus(
                "${deviceLabel(hit.device)} is not " +
                    "connected, so \"${hit.name}\" " +
                    "cannot be shown there. Connect " +
                    "it first, then tap Find again.")
            return
        }
        val requestId = newId()
        pendingRevealId = requestId
        pendingRevealDevice = hit.device
        pendingRevealName = hit.name
        setRevealStatus(
            "Asking ${deviceLabel(hit.device)} to " +
                "show \"${hit.name}\" in its folder…")
        val appCtx = ctx.applicationContext
        thread(name = "mydesk-search-reveal") {
            val r = sendToDesktop(
                appCtx, hit.device, "file_search_reveal",
                JSONObject()
                    .put("requestId", requestId)
                    .put("path", hit.path)
                    .put("name", hit.name)
                    .put("folder", hit.folder)
                    .put("device", hit.device))
            if (r is Hub.Result.Err) {
                if (pendingRevealId == requestId) {
                    pendingRevealId = ""
                    setRevealStatus(
                        "Find could not start on " +
                            "${deviceLabel(hit.device)}: " +
                            r.message)
                }
                return@thread
            }
            // Confirm na aaye to saaf failure, jhootha
            // success kabhi nahi.
            Thread.sleep(20_000L)
            if (pendingRevealId == requestId) {
                pendingRevealId = ""
                setRevealStatus(
                    "${deviceLabel(hit.device)} did " +
                        "not confirm showing " +
                        "\"${hit.name}\". MyDesk Plus " +
                        "there may be an older " +
                        "version — update it and " +
                        "tap Find again.")
            }
        }
    }

    /**
     * Desktop (Mac/PC) par Universal Search Find:
     * desktop "file_reveal" {id, name, path, dir}
     * bhejta hai, phone par file ka folder khulna/
     * highlight hona chahiye. Asal khulna existing
     * Find local logic (RemoteToolsActivity
     * findOnPhone: Files app folder, warna app ka
     * storage view highlight) karta hai; confirm
     * "file_reveal_result" {id, ok, message} wahi
     * bhejta hai jo desktop expect karta hai.
     * File na mile / screen na khule to ok:false,
     * jhootha success kabhi nahi.
     */
    fun handleDesktopFileReveal(
        ctx: Context, source: String, data: JSONObject
    ) {
        val id = data.optString("id")
        val path = data.optString("path")
        val name = data.optString("name").ifBlank {
            path.substringAfterLast('/')
        }
        // dir flag desktop bhejta hai, par asal type
        // phone ki file hi batayegi.
        val file = phoneFile(path)
        if (file == null || !file.exists()) {
            val message = "\"$name\" was not found " +
                "on this phone any more."
            setRevealStatus(message)
            sendFileRevealResult(
                ctx, source, id, false, message)
            return
        }
        setRevealStatus(
            "${deviceLabel(source)} asked to show " +
                "\"$name\" on this phone…")
        try {
            val intent = Intent(
                ctx, RemoteToolsActivity::class.java)
                .putExtra("mode", "search")
                .putExtra("revealId", id)
                .putExtra("revealSource", source)
                .putExtra("revealName", name)
                .putExtra("revealPath", path)
                .putExtra("revealDir", file.isDirectory)
            if (ctx !is Activity) intent.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            // Success confirm yahan nahi: activity asal
            // folder kholne ke baad hi bhejegi.
        } catch (e: Exception) {
            val message = "Phone could not open " +
                "the folder of \"$name\": " +
                (e.message ?: "unknown error")
            setRevealStatus(message)
            sendFileRevealResult(
                ctx, source, id, false, message)
        }
    }

    /** Desktop ko Find confirm: {id, ok, message}. */
    fun sendFileRevealResult(
        ctx: Context, source: String, id: String,
        ok: Boolean, message: String
    ) {
        // Bina id desktop confirm match nahi karta.
        if (id.isBlank()) return
        val appCtx = ctx.applicationContext
        thread(name = "mydesk-file-reveal-result") {
            val r = sendToDesktop(
                appCtx, source, "file_reveal_result",
                JSONObject()
                    .put("id", id)
                    .put("ok", ok)
                    .put("message", message))
            if (r is Hub.Result.Err)
                Log.w(TAG, "file_reveal_result to " +
                    "$source failed: " + r.message)
        }
    }

    /** Desktop ka file_search_reveal_result confirm. */
    fun onRevealReply(source: String, data: JSONObject) {
        val requestId = data.optString("requestId")
        if (requestId.isBlank() ||
            requestId != pendingRevealId ||
            source != pendingRevealDevice) return
        val name = pendingRevealName
        pendingRevealId = ""
        pendingRevealDevice = ""
        pendingRevealName = ""
        if (data.optBoolean("ok", false)) {
            setRevealStatus(
                "Shown on ${deviceLabel(source)}: " +
                    "$name ✓")
        } else {
            val error = data.optString("error")
            setRevealStatus(
                "\"$name\" could not be shown on " +
                    "${deviceLabel(source)}: " +
                    error.ifBlank {
                        "${deviceLabel(source)} said no."
                    })
        }
    }

    private fun copyFromPhone(ctx: Context, hit: Hit, dest: String) {
        val src = phoneFile(hit.path)
        if (src == null || !src.exists()) {
            copyFailed(
                "\"${hit.name}\" was not found on the phone " +
                    "any more. Search again.")
            return
        }
        // Folder ho to zip bankar jayega (naam .zip).
        var sendFile = src
        var sendName = hit.name
        var tempZip: File? = null
        if (src.isDirectory) {
            setCopy("Packing folder ${hit.name}…", 0)
            tempZip = File(ctx.cacheDir,
                hit.name + ".mydesk-folder.zip")
            try {
                java.util.zip.ZipOutputStream(
                    java.io.BufferedOutputStream(
                        FileOutputStream(tempZip))).use { zip ->
                    fun add(f: File, rel: String) {
                        if (f.isDirectory) {
                            val kids = f.listFiles().orEmpty()
                            if (kids.isEmpty()) {
                                zip.putNextEntry(
                                    java.util.zip.ZipEntry("$rel/"))
                                zip.closeEntry()
                            }
                            kids.forEach { add(it, "$rel/${it.name}") }
                        } else {
                            zip.putNextEntry(
                                java.util.zip.ZipEntry(rel))
                            FileInputStream(f).use { it.copyTo(zip) }
                            zip.closeEntry()
                        }
                    }
                    add(src, src.name)
                }
            } catch (e: Exception) {
                copyFailed("Folder ${hit.name} could not be " +
                    "packed: ${e.message ?: "unknown error"}")
                return
            }
            sendFile = tempZip
            sendName = tempZip.name
        }
        try {
            when (dest) {
                "phone" -> {
                    setCopy("Copying ${hit.name} to Phone " +
                        "Downloads…", 0)
                    val saved = saveToPhoneDownloads(
                        ctx, sendName, sendFile.length()) { out ->
                        FileInputStream(sendFile).use { inp ->
                            copyWithProgress(inp, out,
                                sendFile.length()) { pct ->
                                setCopy(
                                    "Copying ${hit.name} to " +
                                        "Phone Downloads… $pct%",
                                    pct)
                            }
                        }
                    }
                    if (saved != null) copyDone(
                        "Saved to Phone Downloads: $saved ✓")
                    else copyFailed(
                        "\"${hit.name}\" could not be copied " +
                            "to Phone Downloads.")
                }
                "mac" -> {
                    setCopy("Sending ${hit.name} to " +
                        "${deviceLabel("mac")}…", 0)
                    val r = Hub.uploadDetailed(
                        ctx, sendName, sendFile.length(),
                        { FileInputStream(sendFile) }) { done, total ->
                        val pct = if (total > 0)
                            (done * 100 / total).toInt() else 0
                        setCopy("Sending ${hit.name} to " +
                            "${deviceLabel("mac")}… $pct%", pct)
                    }
                    if (r is Hub.Result.Ok) {
                        val cmd = Hub.sendCommandDetailed(
                            ctx, "desktop", "file_ready",
                            JSONObject().put("name", sendName))
                        if (cmd is Hub.Result.Ok)
                            copyDoneFile(
                                "${hit.name} (sent to " +
                                    "${deviceLabel("mac")})",
                                hit.name,
                                "file://" + src.path,
                                src.parent.orEmpty()
                                    .ifBlank { "this phone" })
                        else copyFailed(
                            "File reached the Mac but the " +
                                "save message failed: " +
                                (cmd as Hub.Result.Err)
                                    .message)
                    } else copyFailed(
                        "\"${hit.name}\" could not be sent " +
                            "to the Mac: " +
                            (r as Hub.Result.Err).message)
                }
                "pc" -> {
                    setCopy("Sending ${hit.name} to " +
                        "${deviceLabel("pc")}…", 0)
                    val r = Hub.saveToPcFile(
                        ctx, sendName, sendFile.length(),
                        { FileInputStream(sendFile) }) { done, total ->
                        val pct = if (total > 0)
                            (done * 100 / total).toInt() else 0
                        setCopy("Sending ${hit.name} to " +
                            "${deviceLabel("pc")}… $pct%", pct)
                    }
                    if (r is Hub.Result.Ok) copyDoneFile(
                        "${hit.name} (sent to " +
                            "${deviceLabel("pc")})",
                        hit.name, "file://" + src.path,
                        src.parent.orEmpty()
                            .ifBlank { "this phone" })
                    else copyFailed(
                        "\"${hit.name}\" could not be sent " +
                            "to the PC: " +
                            (r as Hub.Result.Err).message)
                }
            }
        } finally {
            try { tempZip?.delete() } catch (_: Exception) {}
        }
    }

    private fun copyWithinDesktop(
        ctx: Context, hit: Hit, dest: String
    ) {
        val copyId = newId()
        pendingCopyId = copyId
        pendingSource = hit.device
        pendingDest = dest
        pendingName = hit.name
        setCopy("Asking ${deviceLabel(dest)} to copy " +
            "${hit.name} to its Downloads…", 0)
        val r = sendToDesktop(ctx, dest, "file_search_copy",
            JSONObject()
                .put("copyId", copyId)
                .put("path", hit.path)
                .put("name", hit.name)
                .put("to", dest))
        if (r is Hub.Result.Err) {
            clearPending()
            copyFailed("Copy could not start: " + r.message)
            return
        }
        watchPending(copyId, 60_000L,
            "${deviceLabel(dest)} did not answer the copy " +
                "request. MyDesk Plus there may be an older " +
                "version — update it and try again.")
    }

    private fun requestDesktopSend(
        ctx: Context, hit: Hit, dest: String
    ) {
        val copyId = newId()
        pendingCopyId = copyId
        pendingSource = hit.device
        pendingDest = dest
        pendingName = hit.name
        setCopy("Asking ${deviceLabel(hit.device)} to send " +
            "${hit.name}…", 0)
        val r = sendToDesktop(ctx, hit.device,
            "file_search_send",
            JSONObject()
                .put("copyId", copyId)
                .put("path", hit.path)
                .put("name", hit.name)
                .put("from", hit.device)
                .put("to", dest))
        if (r is Hub.Result.Err) {
            clearPending()
            copyFailed("Copy could not start: " + r.message)
            return
        }
        watchPending(copyId, 180_000L,
            "${deviceLabel(hit.device)} did not send " +
                "${hit.name}. MyDesk Plus there may be an " +
                "older version — update it and try again.")
    }

    private fun watchPending(
        copyId: String, timeoutMs: Long, message: String
    ) {
        thread(name = "mydesk-search-copy-watch") {
            Thread.sleep(timeoutMs)
            if (pendingCopyId == copyId && copyBusy) {
                clearPending()
                copyFailed(message)
            }
        }
    }

    /** Desktop ka file_search_copy_result / send_result. */
    fun onCopyReply(source: String, data: JSONObject) {
        val copyId = data.optString("copyId")
        if (copyId.isBlank() || copyId != pendingCopyId) return
        val ok = data.optBoolean("ok", false)
        val error = data.optString("error")
        if (!ok) {
            val name = pendingName
            clearPending()
            copyFailed(
                "\"$name\" could not be copied: " +
                    error.ifBlank {
                        "${deviceLabel(source)} said no." })
            return
        }
        if (pendingSource == pendingDest) {
            val name = pendingName
            val dest = pendingDest
            clearPending()
            copyDone("Saved to ${deviceLabel(dest)} " +
                "Downloads: $name ✓")
        } else {
            // file_search_send_result ok = file aa rahi
            // hai, file_ready ka intezaar karo.
            setCopy("${deviceLabel(source)} is sending " +
                "$pendingName…", copyProgress.coerceAtLeast(0))
        }
    }

    /**
     * Desktop ne file hub par rakh di ("file_ready").
     * Pending search-copy se match ho to phone yahin
     * download/relay karta hai aur true deta hai;
     * warna false — purana generic download chalega.
     */
    fun onFileReady(
        ctx: Context, source: String, data: JSONObject
    ): Boolean {
        val copyId = data.optString("copyId")
        val name = data.optString("name")
            .ifBlank { data.optString("fileName") }
        val matches = pendingCopyId.isNotBlank() &&
            source == pendingSource &&
            (copyId == pendingCopyId ||
                (copyId.isBlank() && name == pendingName))
        if (!matches) return false
        val dest = pendingDest
        val displayName = pendingName.ifBlank { name }
        val appCtx = ctx.applicationContext
        thread(name = "mydesk-search-relay") {
            setCopy("Receiving $displayName from " +
                "${deviceLabel(source)}…", 0)
            val (temp, error) = if (source == "pc")
                Hub.downloadFromPcToTempFile(
                    appCtx, name) { done, total ->
                    val pct = if (total > 0)
                        (done * 100 / total).toInt() else 0
                    setCopy("Receiving $displayName from " +
                        "${deviceLabel(source)}… $pct%", pct)
                }
            else Hub.downloadToTempFile(
                appCtx, name) { done, total ->
                val pct = if (total > 0)
                    (done * 100 / total).toInt() else 0
                setCopy("Receiving $displayName from " +
                    "${deviceLabel(source)}… $pct%", pct)
            }
            if (temp == null) {
                clearPending()
                copyFailed("\"$displayName\" could not be " +
                    "received from ${deviceLabel(source)}: " +
                    (error ?: "unknown error"))
                return@thread
            }
            try {
                when (dest) {
                    "phone" -> {
                        val saved = saveToPhoneDownloads(
                            appCtx, displayName,
                            temp.length()) { out ->
                            FileInputStream(temp).use { inp ->
                                copyWithProgress(inp, out,
                                    temp.length()) { pct ->
                                    setCopy(
                                        "Saving $displayName " +
                                            "to Phone " +
                                            "Downloads… $pct%",
                                        pct)
                                }
                            }
                        }
                        clearPending()
                        if (saved != null) copyDoneFile(
                            "$saved (received from " +
                                "${deviceLabel(source)})",
                            saved,
                            "file:///storage/emulated/0/" +
                                "Download/" + saved,
                            "Downloads")
                        else copyFailed(
                            "\"$displayName\" could not be " +
                                "saved to Phone Downloads.")
                    }
                    "mac", "pc" -> {
                        setCopy("Sending $displayName to " +
                            "${deviceLabel(dest)}…", 0)
                        val r = if (dest == "mac")
                            Hub.uploadDetailed(
                                appCtx, displayName,
                                temp.length(),
                                { FileInputStream(temp) })
                            { done, total ->
                                val pct = if (total > 0)
                                    (done * 100 / total).toInt()
                                else 0
                                setCopy(
                                    "Sending $displayName to " +
                                        "${deviceLabel(dest)}… " +
                                        "$pct%", pct)
                            }
                        else Hub.saveToPcFile(
                            appCtx, displayName, temp.length(),
                            { FileInputStream(temp) })
                        { done, total ->
                            val pct = if (total > 0)
                                (done * 100 / total).toInt()
                            else 0
                            setCopy(
                                "Sending $displayName to " +
                                    "${deviceLabel(dest)}… " +
                                    "$pct%", pct)
                        }
                        if (r is Hub.Result.Ok && dest == "mac") {
                            Hub.sendCommandDetailed(
                                appCtx, "desktop", "file_ready",
                                JSONObject()
                                    .put("name", displayName))
                        }
                        clearPending()
                        if (r is Hub.Result.Ok) copyDone(
                            "Saved to ${deviceLabel(dest)} " +
                                "Downloads: $displayName ✓")
                        else copyFailed(
                            "\"$displayName\" could not be " +
                                "sent to " +
                                "${deviceLabel(dest)}: " +
                                (r as Hub.Result.Err).message)
                    }
                    else -> {
                        clearPending()
                        copyFailed("Unknown destination: $dest")
                    }
                }
            } finally {
                try { temp.delete() } catch (_: Exception) {}
            }
        }
        return true
    }

    private fun copyWithProgress(
        inp: java.io.InputStream,
        out: java.io.OutputStream,
        total: Long,
        onPct: (Int) -> Unit
    ) {
        val buffer = ByteArray(64 * 1024)
        var done = 0L
        var lastPct = -1
        while (true) {
            val n = inp.read(buffer)
            if (n <= 0) break
            out.write(buffer, 0, n)
            done += n
            val pct = if (total > 0)
                (done * 100 / total).toInt() else 0
            if (pct != lastPct) {
                lastPct = pct
                onPct(pct)
            }
        }
        out.flush()
    }

    /** Downloads mein save; asal saved naam ya null. */
    private fun saveToPhoneDownloads(
        ctx: Context, name: String, size: Long,
        write: (java.io.OutputStream) -> Unit
    ): String? {
        val clean = name.substringAfterLast('/')
            .substringAfterLast('\\')
            .ifBlank { "MyDesk-file" }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, clean)
                    put(MediaStore.Downloads.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = ctx.contentResolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    values) ?: return null
                try {
                    ctx.contentResolver.openOutputStream(uri)
                        ?.use { write(it) }
                        ?: return null
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    ctx.contentResolver.update(uri, values,
                        null, null)
                    clean
                } catch (e: Exception) {
                    try {
                        ctx.contentResolver.delete(uri, null, null)
                    } catch (_: Exception) {}
                    throw e
                }
            } else {
                @Suppress("DEPRECATION")
                val dir = Environment
                    .getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS)
                dir.mkdirs()
                var target = File(dir, clean)
                var i = 1
                while (target.exists()) {
                    val dot = clean.lastIndexOf('.')
                    target = if (dot > 0) File(dir,
                        clean.substring(0, dot) + " ($i)" +
                            clean.substring(dot))
                    else File(dir, "$clean ($i)")
                    i++
                }
                FileOutputStream(target).use { write(it) }
                target.name
            }
        } catch (e: Exception) {
            Log.e(TAG, "Save to Downloads failed", e)
            null
        }
    }

    fun newId(): String =
        java.util.UUID.randomUUID().toString()
}
