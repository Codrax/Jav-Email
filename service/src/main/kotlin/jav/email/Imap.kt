package jav.email

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** The server said NO / BAD, or the line broke. */
class ImapException(message: String) : IOException(message)

/**
 * A small IMAP4rev1 client (RFC 3501), enough for Jav: login with a password, folders, search, fetch, flags, move.
 * No library (owner: nothing installed): plain TLS sockets from the JDK. Port 993 = TLS from the start, anything else =
 * STARTTLS first (never in the clear).
 *
 * Responses are parsed into values: String (atom or quoted), ByteArray (a literal), List<Any?> (a parenthesized list),
 * null (NIL). Untagged responses are collected per command.
 */
class Imap private constructor(private var socket: Socket) : Closeable {
    private var input: InputStream = BufferedInputStream(socket.getInputStream())
    private var output: OutputStream = socket.getOutputStream()
    private var tagN = 0
    var capabilities: Set<String> = emptySet()
        private set

    companion object {
        fun connect(host: String, port: Int, timeoutMs: Int = 20_000, implicitTls: Boolean = port == 993,
                    tls: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory): Imap {
            val plain = Socket().apply { soTimeout = timeoutMs; connect(InetSocketAddress(host, port), timeoutMs) }
            val imap = if (implicitTls) Imap((tls.createSocket(plain, host, port, true) as SSLSocket).also { it.startHandshake() })
                else Imap(plain)
            imap.readLine()   // greeting: * OK …
            if (!implicitTls) {
                imap.command("STARTTLS")
                imap.socket = (tls.createSocket(plain, host, port, true) as SSLSocket).also { it.startHandshake() }
                imap.input = BufferedInputStream(imap.socket.getInputStream()); imap.output = imap.socket.getOutputStream()
            }
            imap.refreshCapabilities()
            return imap
        }

        /** An IMAP string: quoted when it's plain ASCII, else null (send it as a literal). */
        internal fun quoted(s: String): String? =
            if (s.all { it.code in 32..126 }) "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" else null

        /** Modified UTF-7 (RFC 3501 5.1.3) for folder names. */
        fun encodeFolder(name: String): String {
            val out = StringBuilder(); var i = 0
            while (i < name.length) {
                val c = name[i]
                if (c.code in 0x20..0x7e) { out.append(if (c == '&') "&-" else c.toString()); i++; continue }
                val start = i
                while (i < name.length && name[i].code !in 0x20..0x7e) i++
                val bytes = name.substring(start, i).toByteArray(Charsets.UTF_16BE)
                out.append('&').append(java.util.Base64.getEncoder().withoutPadding().encodeToString(bytes).replace('/', ',')).append('-')
            }
            return out.toString()
        }

        fun decodeFolder(name: String): String = Regex("&([^-]*)-").replace(name) { m ->
            if (m.groupValues[1].isEmpty()) "&"
            else runCatching { String(java.util.Base64.getDecoder().decode(m.groupValues[1].replace(',', '/').let { it + "=".repeat((4 - it.length % 4) % 4) }), Charsets.UTF_16BE) }
                .getOrDefault(m.value)
        }
    }

    private fun refreshCapabilities() {
        val r = command("CAPABILITY")
        capabilities = r.untagged.filter { it.getOrNull(0)?.toString()?.uppercase() == "CAPABILITY" }.flatMap { it.drop(1) }.map { it.toString().uppercase() }.toSet()
    }

    fun login(user: String, password: String) {
        // AUTHENTICATE PLAIN when offered (works with any characters in the password), else LOGIN.
        if ("AUTH=PLAIN" in capabilities) {
            val token = java.util.Base64.getEncoder().encodeToString("\u0000$user\u0000$password".toByteArray())
            val tag = nextTag()
            write("$tag AUTHENTICATE PLAIN\r\n")
            val cont = readLine()
            if (!cont.startsWith("+")) throw ImapException("login refused: ${cont.substringAfter(' ').take(200)}")
            write("$token\r\n")
            finish(tag, "AUTHENTICATE")
        } else command("LOGIN", Arg.Str(user), Arg.Str(password))
        refreshCapabilities()
    }

    sealed class Arg { class Raw(val s: String) : Arg(); class Str(val s: String) : Arg() }

    class Response(val untagged: List<List<Any?>>, val text: String)

    /** Sends one command and waits for its tagged answer. Strings that aren't plain ASCII go as literals. */
    fun command(name: String, vararg args: Arg): Response {
        val tag = nextTag()
        write("$tag $name")
        for (a in args) {
            write(" ")
            when (a) {
                is Arg.Raw -> write(a.s)
                is Arg.Str -> quoted(a.s)?.let { write(it) } ?: run {
                    val b = a.s.toByteArray()
                    if ("LITERAL+" in capabilities) { write("{${b.size}+}\r\n"); output.write(b) }
                    else {
                        write("{${b.size}}\r\n")
                        val cont = readLine()
                        if (!cont.startsWith("+")) throw ImapException("$name refused: ${cont.take(200)}")
                        output.write(b)
                    }
                }
            }
        }
        write("\r\n")
        return finish(tag, name)
    }

    /** APPEND a whole message to a folder (the Sent folder after sending). */
    fun append(folder: String, flags: String, message: ByteArray) {
        val tag = nextTag()
        write("$tag APPEND ${quoted(encodeFolder(folder))} ($flags) {${message.size}}\r\n")
        val cont = readLine()
        if (!cont.startsWith("+")) throw ImapException("APPEND refused: ${cont.take(200)}")
        output.write(message); write("\r\n")
        finish(tag, "APPEND")
    }

    private fun finish(tag: String, name: String): Response {
        val untagged = mutableListOf<List<Any?>>()
        while (true) {
            val first = readToken() as? String ?: throw ImapException("bad answer to $name")
            when (first) {
                "*" -> untagged += readUntagged()
                "+" -> { restOfLine() }   // a continuation we didn't ask for
                tag -> {
                    val status = (readToken() as? String)?.uppercase()
                    val text = restOfLine()
                    if (status != "OK") throw ImapException("$name failed: ${text.trim().take(300)}")
                    return Response(untagged, text)
                }
                else -> restOfLine()
            }
        }
    }

    /** "* …": status responses keep their text raw (it's free text); everything else is parsed. */
    private fun readUntagged(): List<Any?> {
        val second = readToken()
        val s = (second as? String)?.uppercase()
        if (s in setOf("OK", "NO", "BAD", "BYE", "PREAUTH")) {
            val text = restOfLine()
            if (s == "BYE") throw ImapException("server closed the connection: ${text.trim().take(200)}")
            return listOf(s, text)
        }
        val out = mutableListOf(second)
        while (true) { val t = readTokenOrEnd() ?: break; out += t.value }
        return out
    }

    fun close(quiet: Boolean) { runCatching { if (!quiet) command("LOGOUT") }; runCatching { socket.close() } }
    override fun close() = close(false)

    // --- the wire ---

    private fun nextTag() = "J${++tagN}"
    private fun write(s: String) { output.write(s.toByteArray()); if (s.endsWith("\r\n")) output.flush() }

    private var peeked = -2
    private fun peek(): Int { if (peeked == -2) peeked = input.read(); return peeked }
    private fun next(): Int { val c = peek(); peeked = -2; if (c < 0) throw ImapException("connection closed"); return c }

    private fun readLine(): String {
        val b = ByteArrayOutputStream()
        while (true) { val c = next(); if (c == '\n'.code) break; if (c != '\r'.code) b.write(c) }
        return b.toString(Charsets.UTF_8)
    }
    private fun restOfLine(): String { if (peek() == ' '.code) next(); return readLine() }

    private class Tok(val value: Any?)
    private object End

    private fun skipSpaces() { while (peek() == ' '.code) next() }

    private fun readToken(): Any? = (readTokenOrEnd() ?: throw ImapException("line ended early")).value

    /** One value, or null at the end of the line (the CRLF is consumed). */
    private fun readTokenOrEnd(): Tok? {
        skipSpaces()
        return when (val c = peek()) {
            '\r'.code -> { next(); if (peek() == '\n'.code) next(); null }
            '\n'.code -> { next(); null }
            else -> Tok(readValue(c))
        }
    }

    private fun readValue(c: Int): Any? = when (c) {
        '('.code -> { next(); val l = mutableListOf<Any?>()
            while (true) { skipSpaces(); if (peek() == ')'.code) { next(); break }; l += readValue(peek()) }
            l }
        '"'.code -> { next(); val b = ByteArrayOutputStream()
            while (true) { val x = next(); if (x == '"'.code) break; if (x == '\\'.code) b.write(next()) else b.write(x) }
            b.toString(Charsets.UTF_8) }
        '{'.code -> { next(); val n = StringBuilder()
            while (true) { val x = next(); if (x == '}'.code) break; if (x != '+'.code) n.append(x.toChar()) }
            next(); next()   // CRLF
            val len = n.toString().toInt()
            val out = ByteArray(len); var got = 0
            if (peeked != -2) { out[0] = peeked.toByte(); peeked = -2; got = 1 }
            while (got < len) { val r = input.read(out, got, len - got); if (r < 0) throw ImapException("connection closed"); got += r }
            out }
        else -> {
            // An atom; brackets keep everything inside them (BODY[HEADER.FIELDS (FROM TO)]).
            val b = StringBuilder(); var depth = 0
            while (true) {
                val x = peek()
                if (x < 0 || x == '\r'.code || x == '\n'.code) break
                if (depth == 0 && (x == ' '.code || x == ')'.code || x == '('.code && b.isNotEmpty() && !b.endsWith("["))) break
                if (x == '['.code) depth++ else if (x == ']'.code) depth--
                b.append(next().toChar())
                // BODY[…]<0> / BODY[…] {n}: a literal straight after the atom is the next value.
            }
            val s = b.toString()
            if (s.equals("NIL", true)) null else s
        }
    }
}

/** One message in a FETCH answer: its fields by name ("UID" → "123", "FLAGS" → [..], "BODY[HEADER.FIELDS (…)]" → bytes). */
internal fun fetchItems(untagged: List<List<Any?>>): List<Map<String, Any?>> = untagged.mapNotNull { line ->
    if (line.size < 3 || line[1]?.toString()?.uppercase() != "FETCH") return@mapNotNull null
    val l = line[2] as? List<*> ?: return@mapNotNull null
    val m = mutableMapOf<String, Any?>()
    var i = 0
    while (i + 1 < l.size) {
        // BODY[...]<0> comes back as BODY[...] (the origin octet is part of the atom).
        m[l[i].toString().uppercase().replace(Regex("<\\d+>$"), "")] = l[i + 1]; i += 2
    }
    m
}

internal fun Any?.text(): String = when (this) { is ByteArray -> String(this, Charsets.UTF_8); null -> ""; else -> toString() }
