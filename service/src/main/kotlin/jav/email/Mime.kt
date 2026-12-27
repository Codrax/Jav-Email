package jav.email

import java.nio.charset.Charset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale

/**
 * Reading and writing email (RFC 5322 + MIME): headers with encoded words, multipart bodies, base64 /
 * quoted-printable, charsets, HTML turned into plain text. Enough to read any normal email out loud; attachments are
 * only named.
 */
object Mime {
    class Part(val headers: Map<String, String>, val body: ByteArray)
    class Message(val headers: Map<String, String>, val text: String, val attachments: List<Attachment>)
    /** An attached file: its name (or its type when it has none), MIME type and the decoded bytes. */
    class Attachment(val name: String, val type: String, val data: ByteArray)

    /** Header block → lower-case name → value (unfolded, encoded words decoded). The first of each name wins. */
    fun headers(raw: String): Map<String, String> {
        val out = linkedMapOf<String, String>()
        val lines = raw.replace("\r\n", "\n").split('\n')
        var cur: StringBuilder? = null; var name = ""
        fun flush() { cur?.let { if (name !in out) out[name] = decodeWords(it.toString().trim()) } }
        for (l in lines) {
            if (l.isEmpty()) break
            if ((l[0] == ' ' || l[0] == '\t') && cur != null) { cur.append(' ').append(l.trim()); continue }
            flush()
            val i = l.indexOf(':'); if (i <= 0) { cur = null; continue }
            name = l.substring(0, i).trim().lowercase(); cur = StringBuilder(l.substring(i + 1))
        }
        flush()
        return out
    }

    private val WORD = Regex("""=\?([^?]+)\?([bBqQ])\?([^?]*)\?=""")

    /** =?UTF-8?B?…?= and =?ISO-8859-1?Q?…?= words; spaces between two encoded words are dropped (RFC 2047). */
    fun decodeWords(s: String): String {
        if ("=?" !in s) return s
        val joined = s.replace(Regex("""(\?=)\s+(=\?)"""), "$1$2")
        return WORD.replace(joined) { m ->
            val cs = charset(m.groupValues[1].substringBefore('*'))
            val data = m.groupValues[3]
            runCatching {
                if (m.groupValues[2].equals("b", true)) String(Base64.getMimeDecoder().decode(data), cs)
                else String(qp(data.replace('_', ' ').toByteArray(Charsets.US_ASCII)), cs)
            }.getOrDefault(m.value)
        }
    }

    fun charset(name: String?): Charset = runCatching { Charset.forName(name?.trim('"', ' ')?.ifEmpty { null } ?: "UTF-8") }.getOrDefault(Charsets.UTF_8)

    fun qp(b: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream(); var i = 0
        while (i < b.size) {
            val c = b[i].toInt()
            if (c == '='.code) {
                if (i + 1 < b.size && (b[i + 1].toInt() == '\n'.code)) { i += 2; continue }
                if (i + 2 < b.size && b[i + 1].toInt() == '\r'.code && b[i + 2].toInt() == '\n'.code) { i += 3; continue }
                val h = if (i + 2 < b.size) String(byteArrayOf(b[i + 1], b[i + 2]), Charsets.US_ASCII).toIntOrNull(16) else null
                if (h != null) { out.write(h); i += 3; continue }
            }
            out.write(c); i++
        }
        return out.toByteArray()
    }

    /** "text/plain; charset=utf-8; name=\"a b\"" → ("text/plain", {charset: utf-8, name: a b}). RFC 2231 name*= too. */
    fun params(v: String?): Pair<String, Map<String, String>> {
        if (v == null) return "text/plain" to emptyMap()
        val parts = Regex(""";(?=(?:[^"]*"[^"]*")*[^"]*$)""").split(v)
        val m = mutableMapOf<String, String>()
        for (p in parts.drop(1)) {
            val i = p.indexOf('='); if (i < 0) continue
            var k = p.substring(0, i).trim().lowercase(); var value = p.substring(i + 1).trim().trim('"')
            if (k.endsWith("*") || Regex("""\*\d+\*?$""").containsMatchIn(k)) {
                val star = k.endsWith("*"); k = k.substringBefore('*')
                if (star && value.contains("''")) value = runCatching {
                    java.net.URLDecoder.decode(value.substringAfter("''").replace("+", "%2B"), charset(value.substringBefore("''")))
                }.getOrDefault(value)
                m[k] = (m[k] ?: "") + value
            } else m[k] = decodeWords(value)
        }
        return parts[0].trim().lowercase() to m
    }

    private fun split(raw: ByteArray): Part {
        // Header block ends at the first empty line.
        var i = 0; var end = -1; var bodyAt = raw.size
        while (i < raw.size) {
            if (raw[i] == '\n'.code.toByte()) {
                if (i + 1 < raw.size && raw[i + 1] == '\n'.code.toByte()) { end = i; bodyAt = i + 2; break }
                if (i + 2 < raw.size && raw[i + 1] == '\r'.code.toByte() && raw[i + 2] == '\n'.code.toByte()) { end = i; bodyAt = i + 3; break }
            }
            i++
        }
        val head = String(raw, 0, if (end < 0) raw.size else end, Charsets.ISO_8859_1)
        // Raw 8-bit headers are usually UTF-8.
        val h = headers(String(head.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8))
        return Part(h, if (bodyAt >= raw.size) ByteArray(0) else raw.copyOfRange(bodyAt, raw.size))
    }

    private fun decoded(p: Part): ByteArray = when (p.headers["content-transfer-encoding"]?.trim()?.lowercase()) {
        "base64" -> runCatching { Base64.getMimeDecoder().decode(String(p.body, Charsets.US_ASCII).replace(Regex("[^A-Za-z0-9+/=]"), "")) }.getOrDefault(p.body)
        "quoted-printable" -> qp(p.body)
        else -> p.body
    }

    /** The whole message: its headers, the best text (plain, else HTML turned into text) and attachment names. */
    fun parse(raw: ByteArray): Message {
        val top = split(raw)
        var plain: String? = null; var html: String? = null
        val attachments = mutableListOf<Attachment>()
        fun walk(p: Part, depth: Int) {
            val (type, ps) = params(p.headers["content-type"])
            val disp = params(p.headers["content-disposition"])
            val name = disp.second["filename"] ?: ps["name"]
            when {
                type.startsWith("multipart/") && depth < 12 -> {
                    val b = ps["boundary"] ?: return
                    parts(p.body, b).forEach { walk(split(it), depth + 1) }
                }
                type == "message/rfc822" && depth < 12 -> walk(split(decoded(p)), depth + 1)
                disp.first == "attachment" || (name != null && !type.startsWith("text/")) -> attachments += Attachment(name?.let(::decodeWords) ?: "attachment ${attachments.size + 1}", type, decoded(p))
                type == "text/plain" && plain == null -> plain = String(decoded(p), charset(ps["charset"]))
                type == "text/html" && html == null -> html = String(decoded(p), charset(ps["charset"]))
            }
        }
        walk(top, 0)
        val text = plain?.takeIf { it.isNotBlank() } ?: html?.let(::htmlText) ?: ""
        return Message(top.headers, tidy(text), attachments)
    }

    private fun parts(body: ByteArray, boundary: String): List<ByteArray> {
        val s = String(body, Charsets.ISO_8859_1)
        val marker = "--$boundary"
        val out = mutableListOf<ByteArray>()
        var at = s.indexOf(marker); if (at < 0) return out
        while (true) {
            var start = at + marker.length
            if (s.startsWith("--", start)) break
            start = s.indexOf('\n', start).let { if (it < 0) return out else it + 1 }
            val next = s.indexOf("\n$marker", start).let { if (it < 0) s.length else it }
            var end = next; if (end > start && s[end - 1] == '\r') end--
            out += s.substring(start, end).toByteArray(Charsets.ISO_8859_1)
            if (next >= s.length) break
            at = next + 1
        }
        return out
    }

    /** HTML mail as text: no styles or scripts, block tags become line breaks, links keep their words. */
    fun htmlText(html: String): String {
        var t = html.replace(Regex("(?is)<(script|style|head)[^>]*>.*?</\\1>"), " ")
        t = t.replace(Regex("(?i)<br\\s*/?>"), "\n").replace(Regex("(?i)</(p|div|tr|li|h[1-6]|table|blockquote)>"), "\n")
            .replace(Regex("(?i)<li[^>]*>"), "• ")
        t = t.replace(Regex("<[^>]+>"), "")
        return entities(t)
    }

    fun entities(s: String): String = s.replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
        .replace(Regex("&#(\\d+);")) { runCatching { String(Character.toChars(it.groupValues[1].toInt())) }.getOrDefault("") }
        .replace(Regex("&#x([0-9a-fA-F]+);")) { runCatching { String(Character.toChars(it.groupValues[1].toInt(16))) }.getOrDefault("") }

    private fun tidy(t: String) = t.replace("\r\n", "\n").lines().map { it.trimEnd() }.joinToString("\n")
        .replace(Regex("\n{3,}"), "\n\n").trim()

    /** "Ana Pop <ana@x.org>" → ("Ana Pop", "ana@x.org"); a list splits on commas outside quotes. */
    fun addresses(v: String?): List<Pair<String, String>> = (v ?: "").split(Regex(""",(?=(?:[^"]*"[^"]*")*[^"]*$)""")).mapNotNull { a ->
        val s = a.trim().ifEmpty { return@mapNotNull null }
        val m = Regex("""^(.*?)<([^>]+)>""").find(s)
        if (m != null) m.groupValues[1].trim().trim('"').trim() to m.groupValues[2].trim()
        else "" to s.trim('<', '>', ' ')
    }

    fun who(v: String?): String = addresses(v).joinToString { (n, a) -> if (n.isNotEmpty()) "$n <$a>" else a }

    // --- writing ---

    private fun word(s: String) = if (s.all { it.code in 32..126 }) s else "=?UTF-8?B?" + Base64.getEncoder().encodeToString(s.toByteArray()) + "?="
    private fun addr(name: String, a: String) = if (name.isBlank()) a else "${if (name.all { it.code in 32..126 } && Regex("[,;<>\"@]").containsMatchIn(name)) "\"${name.replace("\"", "")}\"" else word(name)} <$a>"

    fun qpEncode(text: String): String {
        val sb = StringBuilder()
        for (line in text.replace("\r\n", "\n").split('\n')) {
            var col = 0
            val bytes = line.toByteArray(Charsets.UTF_8)
            for ((i, b) in bytes.withIndex()) {
                val c = b.toInt() and 0xff
                val last = i == bytes.size - 1
                val piece = if ((c in 33..126 && c != '='.code) || (c == 32 && !last)) c.toChar().toString() else "=%02X".format(c)
                if (col + piece.length > 75) { sb.append("=\r\n"); col = 0 }
                sb.append(piece); col += piece.length
            }
            sb.append("\r\n")
        }
        return sb.toString()
    }

    /** A plain-text email ready for SMTP (CRLF, dot-stuffing is the sender's job). */
    fun build(fromName: String, from: String, to: List<String>, cc: List<String>, subject: String, text: String,
              inReplyTo: String? = null, references: String? = null, domain: String = from.substringAfter('@'),
              files: List<Pair<String, ByteArray>> = emptyList()): ByteArray {
        val id = "<${java.util.UUID.randomUUID()}@$domain>"
        val h = buildString {
            append("From: ").append(addr(fromName, from)).append("\r\n")
            append("To: ").append(to.joinToString(", ")).append("\r\n")
            if (cc.isNotEmpty()) append("Cc: ").append(cc.joinToString(", ")).append("\r\n")
            append("Subject: ").append(word(subject)).append("\r\n")
            append("Date: ").append(ZonedDateTime.now().format(DateTimeFormatter.RFC_1123_DATE_TIME.withLocale(Locale.ENGLISH))).append("\r\n")
            append("Message-ID: ").append(id).append("\r\n")
            inReplyTo?.let { append("In-Reply-To: ").append(it).append("\r\n") }
            references?.let { append("References: ").append(it).append("\r\n") }
            append("MIME-Version: 1.0\r\n")
            append("User-Agent: Jav Assistant\r\n")
        }
        val plain = "Content-Type: text/plain; charset=UTF-8\r\nContent-Transfer-Encoding: quoted-printable\r\n\r\n" + qpEncode(text)
        if (files.isEmpty()) return (h + plain).toByteArray(Charsets.US_ASCII)
        // Attachments (owner: "attach 'file' to the email I am sending"): multipart/mixed, each file base64.
        val b = "jav-" + java.util.UUID.randomUUID().toString().replace("-", "")
        val body = StringBuilder(h).append("Content-Type: multipart/mixed; boundary=\"$b\"\r\n\r\n")
        body.append("--$b\r\n").append(plain).append("\r\n")
        for ((name, data) in files) {
            val type = java.net.URLConnection.guessContentTypeFromName(name) ?: "application/octet-stream"
            val n = word(name).replace("\"", "")
            body.append("--$b\r\nContent-Type: $type; name=\"$n\"\r\nContent-Disposition: attachment; filename=\"$n\"\r\n")
                .append("Content-Transfer-Encoding: base64\r\n\r\n")
                .append(Base64.getMimeEncoder(76, "\r\n".toByteArray()).encodeToString(data)).append("\r\n")
        }
        body.append("--$b--\r\n")
        return body.toString().toByteArray(Charsets.US_ASCII)
    }

    /** "Thu, 24 Dec 2026 14:03:00 +0200" (comments and one-digit days allowed) → time, else null. */
    fun date(v: String?): ZonedDateTime? {
        val s = v?.replace(Regex("\\(.*?\\)"), "")?.trim()?.replace(Regex("\\s+"), " ") ?: return null
        return runCatching { ZonedDateTime.parse(s, DateTimeFormatter.RFC_1123_DATE_TIME) }.getOrNull()
            ?: runCatching { ZonedDateTime.parse(s.substringAfter(", "), DateTimeFormatter.ofPattern("d MMM yyyy HH:mm[:ss] Z", Locale.ENGLISH)) }.getOrNull()
    }

    /** IMAP INTERNALDATE "17-Jul-1996 02:44:25 -0700". */
    fun internalDate(v: String?): ZonedDateTime? = v?.trim()?.let {
        runCatching { ZonedDateTime.parse(it, DateTimeFormatter.ofPattern("d-MMM-yyyy HH:mm:ss Z", Locale.ENGLISH)) }.getOrNull()
    }
}
