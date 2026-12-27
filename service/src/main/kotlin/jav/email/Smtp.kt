package jav.email

import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Base64
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

class SmtpException(message: String) : IOException(message)

/**
 * Sends one message (RFC 5321). Port 465 = TLS from the start, anything else = STARTTLS (never in the clear).
 * AUTH PLAIN, else LOGIN. [tls]: the socket factory (tests pass their own).
 */
object Smtp {
    /** Signs in and out again: the startup check (owner: see each account's login). */
    fun login(host: String, port: Int, user: String, password: String, timeoutMs: Int = 20_000) =
        send(host, port, user, password, "", emptyList(), ByteArray(0), timeoutMs, loginOnly = true)

    fun send(host: String, port: Int, user: String, password: String, from: String, to: List<String>, message: ByteArray,
             timeoutMs: Int = 30_000, implicitTls: Boolean = port == 465, tls: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory,
             loginOnly: Boolean = false) {
        require(loginOnly || to.isNotEmpty()) { "no one to send to" }
        val plain = Socket().apply { soTimeout = timeoutMs; connect(InetSocketAddress(host, port), timeoutMs) }
        var sock: Socket = if (implicitTls) (tls.createSocket(plain, host, port, true) as SSLSocket).also { it.startHandshake() } else plain
        var r = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
        var w: OutputStream = sock.getOutputStream()
        try {
            fun reply(): Pair<Int, List<String>> {
                val lines = mutableListOf<String>()
                while (true) {
                    val l = r.readLine() ?: throw SmtpException("the mail server closed the connection")
                    lines += l
                    if (l.length < 4 || l[3] != '-') return (l.take(3).toIntOrNull() ?: 0) to lines
                }
            }
            fun cmd(s: String, expect: Int, shown: String = s): List<String> {
                w.write("$s\r\n".toByteArray()); w.flush()
                val (code, lines) = reply()
                if (code / 100 != expect / 100) throw SmtpException("$shown: ${lines.joinToString(" ").take(300)}")
                return lines
            }
            reply().let { if (it.first != 220) throw SmtpException("the mail server didn't greet: ${it.second.joinToString(" ").take(200)}") }
            val me = runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrNull()?.takeIf { '.' in it } ?: "jav.local"
            var ehlo = cmd("EHLO $me", 250)
            if (!implicitTls) {
                if (ehlo.none { it.drop(4).uppercase().startsWith("STARTTLS") }) throw SmtpException("the mail server offers no STARTTLS: not sending a password in the clear")
                cmd("STARTTLS", 220)
                sock = (tls.createSocket(plain, host, port, true) as SSLSocket).also { it.startHandshake() }
                r = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8)); w = sock.getOutputStream()
                ehlo = cmd("EHLO $me", 250)
            }
            val auth = ehlo.firstOrNull { it.drop(4).uppercase().startsWith("AUTH") }?.drop(4)?.uppercase().orEmpty()
            if ("PLAIN" in auth || "LOGIN" !in auth)
                cmd("AUTH PLAIN " + Base64.getEncoder().encodeToString("\u0000$user\u0000$password".toByteArray()), 235, "login")
            else {
                cmd("AUTH LOGIN", 334, "login")
                cmd(Base64.getEncoder().encodeToString(user.toByteArray()), 334, "login")
                cmd(Base64.getEncoder().encodeToString(password.toByteArray()), 235, "login")
            }
            if (loginOnly) { runCatching { cmd("QUIT", 221) }; return }
            cmd("MAIL FROM:<$from>", 250)
            for (t in to) cmd("RCPT TO:<$t>", 250)
            cmd("DATA", 354)
            // Dot-stuffing: a line starting with "." gets another one.
            val text = String(message, Charsets.ISO_8859_1).replace("\r\n.", "\r\n..").let { if (it.startsWith(".")) ".$it" else it }
            w.write(text.toByteArray(Charsets.ISO_8859_1))
            if (!text.endsWith("\r\n")) w.write("\r\n".toByteArray())
            cmd(".", 250, "sending")
            runCatching { cmd("QUIT", 221) }
        } finally { runCatching { sock.close() } }
    }
}
