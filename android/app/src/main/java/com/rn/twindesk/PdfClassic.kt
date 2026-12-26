package com.rn.twindesk

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.Inflater

/** Offline classic-xref PDF editing for MyDesk tools.
 * Password removal only works with the known password. */
object PdfClassic {
    private val LATIN = Charsets.ISO_8859_1
    private data class Obj(var dict: String, var stream: ByteArray?)
    private data class Parsed(val objects: MutableMap<Int, Obj>, val trailer: String)

    private fun parse(data: ByteArray): Parsed {
        val text = String(data, LATIN)
        if (text.contains("/ObjStm") || text.contains("/XRefStm"))
            throw IllegalArgumentException(
                "This PDF uses compressed object streams; this tool cannot edit it safely")
        val objects = mutableMapOf<Int, Obj>()
        val re = Regex("""(\d+)\s+(\d+)\s+obj\b(.*?)\bendobj\b""", RegexOption.DOT_MATCHES_ALL)
        for (m in re.findAll(text)) {
            val num = m.groupValues[1].toInt()
            val body = m.groupValues[3].trim()
            val sm = Regex("""stream\r?\n(.*?)\r?\nendstream""", RegexOption.DOT_MATCHES_ALL)
                .find(body)
            if (sm != null) {
                var stream = sm.groupValues[1].toByteArray(LATIN)
                val lm = Regex("""/Length\s+(\d+)""").find(body)
                val len = lm?.groupValues?.get(1)?.toIntOrNull()
                if (len != null && len <= stream.size) stream = stream.copyOf(len)
                objects[num] = Obj(body.substring(0, sm.range.first).trim(), stream)
            } else objects[num] = Obj(body, null)
        }
        if (objects.isEmpty()) throw IllegalArgumentException("No objects found — is this a valid PDF?")
        val trailer = Regex("""trailer\s*<<(.*?)>>""", RegexOption.DOT_MATCHES_ALL)
            .find(text)?.groupValues?.get(1) ?: ""
        return Parsed(objects, trailer)
    }

    private fun root(p: Parsed): Int {
        Regex("""/Root\s+(\d+)\s+\d+\s+R""").find(p.trailer)
            ?.let { return it.groupValues[1].toInt() }
        for ((num, obj) in p.objects)
            if (obj.dict.contains("/Type") && obj.dict.contains("/Catalog")) return num
        throw IllegalArgumentException("PDF catalog not found")
    }

    private fun build(objects: Map<Int, Obj>, root: Int, trailerExtra: String = ""): ByteArray {
        val out = ByteArrayOutputStream()
        fun w(s: String) = out.write(s.toByteArray(LATIN))
        w("%PDF-1.4\n%âãÏÓ\n")
        val offsets = mutableMapOf<Int, Int>()
        for (num in objects.keys.sorted()) {
            offsets[num] = out.size()
            val obj = objects[num]!!
            w("$num 0 obj\n")
            if (obj.stream == null) w(obj.dict) else {
                var d = Regex("""/Length\s+\d+""").replaceFirst(
                    obj.dict, "/Length ${obj.stream!!.size}")
                if (!d.contains("/Length"))
                    d = d.trimEnd('>', ' ', '\n', '\r') + " /Length ${obj.stream!!.size} >>"
                w(d); w("\nstream\n"); out.write(obj.stream); w("\nendstream")
            }
            w("\nendobj\n")
        }
        val xref = out.size(); val size = (objects.keys.maxOrNull() ?: 0) + 1
        w("xref\n0 $size\n0000000000 65535 f \n")
        for (num in 1 until size) {
            val off = offsets[num]
            w(if (off != null) "%010d 00000 n \n".format(off) else "0000000000 65535 f \n")
        }
        w("trailer\n<< /Size $size /Root $root 0 R $trailerExtra>>\nstartxref\n$xref\n%%EOF\n")
        return out.toByteArray()
    }

    private fun pageRefs(p: Parsed, root: Int): Triple<Int, List<Int>, Map<Int, Int>> {
        val m = Regex("""/Pages\s+(\d+)\s+\d+\s+R""").find(p.objects[root]!!.dict)
            ?: throw IllegalArgumentException("PDF page tree not found")
        val pagesRoot = m.groupValues[1].toInt()
        val ordered = mutableListOf<Int>(); val parents = mutableMapOf<Int, Int>()
        fun walk(num: Int, seen: Set<Int>) {
            if (num in seen) return
            val obj = p.objects[num] ?: return
            val km = Regex("""/Kids\s*\[(.*?)]""", RegexOption.DOT_MATCHES_ALL).find(obj.dict)
            if (km != null) {
                for (ref in Regex("""(\d+)\s+\d+\s+R""").findAll(km.groupValues[1])) {
                    val child = ref.groupValues[1].toInt()
                    parents[child] = num; walk(child, seen + num)
                }
            } else if (obj.dict.contains("/Type") && obj.dict.contains("/Page")) ordered.add(num)
        }
        walk(pagesRoot, emptySet())
        if (ordered.isEmpty()) throw IllegalArgumentException("No pages found in this PDF")
        return Triple(pagesRoot, ordered, parents)
    }

    private fun kidsOf(d: String): MutableList<Int> {
        val m = Regex("""/Kids\s*\[(.*?)]""", RegexOption.DOT_MATCHES_ALL).find(d)
            ?: return mutableListOf()
        return Regex("""(\d+)\s+\d+\s+R""").findAll(m.groupValues[1])
            .map { it.groupValues[1].toInt() }.toMutableList()
    }
    private fun setKids(d: String, kids: List<Int>): String {
        val body = kids.joinToString(" ", "[", "]") { "$it 0 R" }
        return if (Regex("""/Kids\s*\[.*?]""", RegexOption.DOT_MATCHES_ALL).containsMatchIn(d))
            Regex("""/Kids\s*\[.*?]""", RegexOption.DOT_MATCHES_ALL).replaceFirst(d, "/Kids $body")
        else d.trimEnd('>', ' ') + " /Kids $body >>"
    }
    private fun countOf(d: String) =
        Regex("""/Count\s+(\d+)""").find(d)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    private fun setCount(d: String, v: Int): String =
        if (Regex("""/Count\s+-?\d+""").containsMatchIn(d))
            Regex("""/Count\s+-?\d+""").replaceFirst(d, "/Count $v")
        else d.trimEnd('>', ' ') + " /Count $v >>"
    private fun adjustCounts(p: Parsed, pagesRoot: Int, parents: Map<Int, Int>,
                             start: Int, delta: Int) {
        val seen = mutableSetOf<Int>(); var cur: Int? = start
        while (cur != null && cur !in seen) {
            seen.add(cur)
            val o = p.objects[cur]!!
            o.dict = setCount(o.dict, maxOf(0, countOf(o.dict) + delta))
            if (cur == pagesRoot) break
            cur = parents[cur]
        }
        if (pagesRoot !in seen) {
            val o = p.objects[pagesRoot]!!
            o.dict = setCount(o.dict, maxOf(0, countOf(o.dict) + delta))
        }
    }
    private fun requireNoPassword(p: Parsed) {
        if (p.trailer.contains("/Encrypt"))
            throw IllegalArgumentException("This PDF has a password — remove it first")
    }

    fun addPage(data: ByteArray, afterPage: Int): ByteArray {
        val p = parse(data); requireNoPassword(p)
        val root = root(p); val (pagesRoot, pages, parents) = pageRefs(p, root)
        if (afterPage < 0 || afterPage > pages.size)
            throw IllegalArgumentException("Page number must be between 1 and ${pages.size}")
        val anchor = if (afterPage > 0) pages[afterPage - 1] else pages.last()
        val parent = parents[anchor] ?: pagesRoot
        val newNum = (p.objects.keys.maxOrNull() ?: 0) + 1
        val mb = Regex("""/MediaBox\s*\[[^]]+]""").find(p.objects[anchor]!!.dict)?.value
            ?: "/MediaBox [0 0 595 842]"
        p.objects[newNum] = Obj("<< /Type /Page /Parent $parent 0 R $mb /Resources << >> >>", null)
        val kids = kidsOf(p.objects[parent]!!.dict)
        val idx = if (afterPage > 0 && anchor in kids) kids.indexOf(anchor) + 1 else kids.size
        kids.add(idx, newNum)
        p.objects[parent]!!.dict = setKids(p.objects[parent]!!.dict, kids)
        adjustCounts(p, pagesRoot, parents, parent, 1)
        return build(p.objects, root)
    }

    fun removePages(data: ByteArray, spec: String): ByteArray {
        val p = parse(data); requireNoPassword(p)
        val root = root(p); val (pagesRoot, pages, parents) = pageRefs(p, root)
        val nums = mutableSetOf<Int>()
        for (part in spec.trim().split(Regex("[,\\s]+"))) {
            if (part.isEmpty()) continue
            if ('-' in part) {
                val a = part.substringBefore('-').toInt(); val b = part.substringAfter('-').toInt()
                for (n in a..b) nums.add(n)
            } else nums.add(part.toInt())
        }
        if (nums.isEmpty()) throw IllegalArgumentException("Enter the page number to remove")
        if (nums.min() < 1 || nums.max() > pages.size)
            throw IllegalArgumentException("Page number must be between 1 and ${pages.size}")
        if (nums.size >= pages.size)
            throw IllegalArgumentException("At least one page must remain in the PDF")
        val refs = nums.map { pages[it - 1] }.toSet()
        for ((parent, group) in refs.groupBy { parents[it] ?: pagesRoot }) {
            val kids = kidsOf(p.objects[parent]!!.dict).filter { it !in group }
            p.objects[parent]!!.dict = setKids(p.objects[parent]!!.dict, kids)
            adjustCounts(p, pagesRoot, parents, parent, -group.size)
        }
        refs.forEach { p.objects.remove(it) }
        return build(p.objects, root)
    }

    fun compressStreams(data: ByteArray): ByteArray {
        val p = parse(data); requireNoPassword(p); val root = root(p)
        for ((_, obj) in p.objects) {
            val stream = obj.stream ?: continue
            if (obj.dict.contains("/FlateDecode")) {
                try {
                    val raw = inflate(stream); val comp = deflate(raw)
                    if (comp.size < stream.size) obj.stream = comp
                } catch (_: Exception) {}
            } else if (!obj.dict.contains("/Filter") && stream.size > 200) {
                val comp = deflate(stream)
                if (comp.size < stream.size) {
                    obj.dict = obj.dict.trimEnd('>', ' ') + " /Filter /FlateDecode >>"
                    obj.stream = comp
                }
            }
        }
        return build(p.objects, root)
    }
    private fun deflate(data: ByteArray): ByteArray {
        val d = Deflater(9); d.setInput(data); d.finish()
        val out = ByteArrayOutputStream(); val buf = ByteArray(8192)
        while (!d.finished()) out.write(buf, 0, d.deflate(buf))
        d.end(); return out.toByteArray()
    }
    private fun inflate(data: ByteArray): ByteArray {
        val i = Inflater(); i.setInput(data)
        val out = ByteArrayOutputStream(); val buf = ByteArray(8192)
        while (!i.finished()) {
            val n = i.inflate(buf); if (n == 0) break; out.write(buf, 0, n)
        }
        i.end(); return out.toByteArray()
    }

    // Standard security handler R3, RC4-128 (known password only).
    private val PAD = byteArrayOf(
        0x28,0xBF.toByte(),0x4E,0x5E,0x4E,0x75,0x8A.toByte(),0x41,0x64,0x00,0x4E,0x56,
        0xFF.toByte(),0xFA.toByte(),0x01,0x08,0x2E,0x2E,0x00,0xB6.toByte(),0xD0.toByte(),
        0x68,0x3E,0x80.toByte(),0x2F,0x0C,0xA9.toByte(),0xFE.toByte(),0x64,0x53,0x69,0x7A)
    private fun md5(vararg parts: ByteArray): ByteArray {
        val m = MessageDigest.getInstance("MD5"); parts.forEach { m.update(it) }; return m.digest()
    }
    private fun padPwd(pwd: String): ByteArray {
        val b = pwd.toByteArray(LATIN).copyOf(minOf(32, pwd.length))
        return b + PAD.copyOf(32 - b.size)
    }
    private fun rc4(key: ByteArray, data: ByteArray): ByteArray {
        val s = IntArray(256) { it }; var j = 0
        for (i in 0 until 256) {
            j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) % 256
            val t = s[i]; s[i] = s[j]; s[j] = t
        }
        val out = ByteArray(data.size); var i = 0; j = 0
        for (n in data.indices) {
            i = (i + 1) % 256; j = (j + s[i]) % 256
            val t = s[i]; s[i] = s[j]; s[j] = t
            out[n] = (data[n].toInt() xor s[(s[i] + s[j]) % 256]).toByte()
        }
        return out
    }
    private fun encKey(padded: ByteArray, o: ByteArray, perms: Int, id: ByteArray,
                       r: Int, keyLen: Int): ByteArray {
        val permBytes = byteArrayOf(perms.toByte(), (perms shr 8).toByte(),
            (perms shr 16).toByte(), (perms shr 24).toByte())
        var key = md5(padded, o, permBytes, id)
        if (r >= 3) repeat(50) { key = md5(key.copyOf(keyLen)) }
        return key.copyOf(keyLen)
    }
    private fun ownerValue(owner: String, user: String, r: Int, keyLen: Int): ByteArray {
        var digest = md5(padPwd(owner))
        if (r >= 3) repeat(50) { digest = md5(digest) }
        val key = digest.copyOf(keyLen); var data = padPwd(user)
        if (r >= 3) for (i in 0 until 20)
            data = rc4(ByteArray(key.size) { (key[it].toInt() xor i).toByte() }, data)
        else data = rc4(key, data)
        return data
    }
    private fun userValue(key: ByteArray, id: ByteArray, r: Int): ByteArray {
        if (r < 3) return rc4(key, PAD)
        var data = md5(PAD, id)
        for (i in 0 until 20)
            data = rc4(ByteArray(key.size) { (key[it].toInt() xor i).toByte() }, data)
        return data + PAD.copyOf(16)
    }
    private fun objKey(key: ByteArray, num: Int): ByteArray =
        md5(key, byteArrayOf(num.toByte(), (num shr 8).toByte(), (num shr 16).toByte(), 0, 0))
            .copyOf(minOf(key.size + 5, 16))
    private fun cryptStrings(body: String, key: ByteArray, num: Int): String {
        val out = StringBuilder(); var i = 0
        while (i < body.length) {
            val c = body[i]
            if (c == '(') {
                var depth = 1; var j = i + 1; val raw = ByteArrayOutputStream()
                while (j < body.length && depth > 0) {
                    val ch = body[j]
                    if (ch == '\\' && j + 1 < body.length) {
                        val n = body[j + 1]
                        val esc = mapOf('n' to 10, 'r' to 13, 't' to 9, 'b' to 8,
                            'f' to 12, '(' to 40, ')' to 41, '\\' to 92)
                        if (esc.containsKey(n)) { raw.write(esc[n]!!); j += 2; continue }
                        if (n.isDigit()) {
                            var k = j + 1; var oct = ""
                            while (k < body.length && oct.length < 3 && body[k].isDigit())
                                oct += body[k++]
                            raw.write(oct.toInt(8) and 0xFF); j = k; continue
                        }
                        raw.write(n.code); j += 2; continue
                    }
                    if (ch == '(') depth++
                    if (ch == ')') { depth--; if (depth == 0) break }
                    raw.write(ch.code); j++
                }
                val enc = rc4(objKey(key, num), raw.toByteArray())
                out.append('<').append(enc.joinToString("") { "%02x".format(it) }).append('>')
                i = j + 1
            } else if (c == '<' && i + 1 < body.length && body[i + 1] != '<') {
                val j = body.indexOf('>', i)
                if (j < 0) { out.append(body.substring(i)); break }
                var hex = body.substring(i + 1, j).replace(Regex("\\s"), "")
                if (hex.length % 2 == 1) hex += "0"
                val raw = try {
                    ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
                } catch (_: Exception) { null }
                if (raw == null) out.append(body.substring(i, j + 1)) else {
                    val enc = rc4(objKey(key, num), raw)
                    out.append('<').append(enc.joinToString("") { "%02x".format(it) }).append('>')
                }
                i = j + 1
            } else { out.append(c); i++ }
        }
        return out.toString()
    }
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    fun addPassword(data: ByteArray, password: String): ByteArray {
        if (password.isEmpty()) throw IllegalArgumentException("Password cannot be empty")
        val p = parse(data)
        if (p.trailer.contains("/Encrypt"))
            throw IllegalArgumentException("This PDF already has a password")
        val root = root(p); val id = md5(data.copyOf(minOf(1024, data.size)))
        val perms = -4
        val o = ownerValue(password, password, 3, 16)
        val key = encKey(padPwd(password), o, perms, id, 3, 16)
        val u = userValue(key, id, 3)
        for ((num, obj) in p.objects) {
            obj.dict = cryptStrings(obj.dict, key, num)
            obj.stream?.let { obj.stream = rc4(objKey(key, num), it) }
        }
        val encNum = (p.objects.keys.maxOrNull() ?: 0) + 1
        p.objects[encNum] = Obj("<< /Filter /Standard /V 2 /R 3 /Length 128 " +
            "/O <${o.hex()}> /U <${u.hex()}> /P $perms >>", null)
        return build(p.objects, root,
            "/Encrypt $encNum 0 R /ID [<${id.hex()}><${id.hex()}>] ")
    }

    fun removePassword(data: ByteArray, password: String): ByteArray {
        val p = parse(data)
        val encRef = Regex("""/Encrypt\s+(\d+)\s+\d+\s+R""").find(p.trailer)
            ?: throw IllegalArgumentException("This PDF has no password")
        val encNum = encRef.groupValues[1].toInt()
        val d = p.objects[encNum]?.dict ?: ""
        fun getHex(name: String): ByteArray? {
            Regex("""/$name\s*<([0-9A-Fa-f\s]+)>""").find(d)?.let {
                val hex = it.groupValues[1].replace(Regex("\\s"), "")
                return ByteArray(hex.length / 2) {
                    n -> hex.substring(n * 2, n * 2 + 2).toInt(16).toByte() }
            }
            return Regex("""/$name\s*\((.*?)\)""", RegexOption.DOT_MATCHES_ALL)
                .find(d)?.groupValues?.get(1)?.toByteArray(LATIN)
        }
        fun getInt(name: String, def: Int) =
            Regex("""/$name\s+(-?\d+)""").find(d)?.groupValues?.get(1)?.toIntOrNull() ?: def
        val o = getHex("O") ?: throw IllegalArgumentException("Password data not found")
        val u = getHex("U") ?: throw IllegalArgumentException("Password data not found")
        val perms = getInt("P", -4); val r = getInt("R", 4); val v = getInt("V", 2)
        if (v >= 5 || r >= 5)
            throw IllegalArgumentException(
                "This PDF uses AES-256 password (R5/R6); this tool cannot remove it")
        if (d.contains("/AESV2"))
            throw IllegalArgumentException(
                "This PDF uses AES password; this tool cannot remove it on phone")
        val keyLen = maxOf(5, getInt("Length", 40) / 8)
        val id = Regex("""/ID\s*\[\s*<([0-9A-Fa-f]+)>""").find(p.trailer)?.let {
            val hex = it.groupValues[1]
            ByteArray(hex.length / 2) { n -> hex.substring(n * 2, n * 2 + 2).toInt(16).toByte() }
        } ?: ByteArray(0)
        var key = encKey(padPwd(password), o, perms, id, r, keyLen)
        var ok = if (r >= 3) userValue(key, id, r).copyOf(16).contentEquals(u.copyOf(16))
                 else userValue(key, id, r).contentEquals(u)
        if (!ok) { // owner password: recover padded user password from /O
            var digest = md5(padPwd(password))
            if (r >= 3) repeat(50) { digest = md5(digest) }
            val okey = digest.copyOf(keyLen); var userPad = o
            if (r >= 3) for (i in 19 downTo 0)
                userPad = rc4(ByteArray(okey.size) { (okey[it].toInt() xor i).toByte() }, userPad)
            else userPad = rc4(okey, userPad)
            key = encKey(userPad, o, perms, id, r, keyLen)
            ok = if (r >= 3) userValue(key, id, r).copyOf(16).contentEquals(u.copyOf(16))
                 else userValue(key, id, r).contentEquals(u)
            if (!ok) throw IllegalArgumentException("Wrong password — PDF was not changed")
        }
        val root = root(p)
        for ((num, obj) in p.objects) {
            if (num == encNum) continue
            obj.dict = cryptStrings(obj.dict, key, num)
            obj.stream?.let { obj.stream = rc4(objKey(key, num), it) }
        }
        p.objects.remove(encNum)
        return build(p.objects, root)
    }
}
