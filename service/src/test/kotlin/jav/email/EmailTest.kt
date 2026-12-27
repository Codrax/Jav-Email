package jav.email

import jav.link.TlsIdentity
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EmailTest {
    private val id = TlsIdentity.loadOrCreate(kotlin.io.path.createTempDirectory("jav-email").toFile().resolve("t.p12"), "test")

    @Test fun mimeReadsMultipartQuotedPrintableAndEncodedWords() {
        val raw = """From: =?UTF-8?B?QW5hIFDDtnA=?= <ana@example.org>
To: me@example.org
Subject: =?UTF-8?Q?Caf=C3=A9_tomorrow?=
 at 5
Content-Type: multipart/alternative; boundary="b1"

--b1
Content-Type: text/plain; charset=utf-8
Content-Transfer-Encoding: quoted-printable

See you at the caf=C3=A9 =
tomorrow.
--b1
Content-Type: text/html

<p>See you</p>
--b1--
""".replace("\n", "\r\n").toByteArray()
        val m = Mime.parse(raw)
        assertEquals("Ana Pöp <ana@example.org>", Mime.who(m.headers["from"]))
        assertEquals("Café tomorrow at 5", m.headers["subject"])
        assertEquals("See you at the café tomorrow.", m.text)
    }

    @Test fun htmlOnlyMailBecomesText() {
        val raw = "Content-Type: text/html; charset=utf-8\r\n\r\n<html><style>p{}</style><p>Hello&nbsp;there</p><ul><li>one</li><li>two</li></ul></html>".toByteArray()
        assertEquals("Hello there\n• one\n• two", Mime.parse(raw).text)
    }

    @Test fun builtMailRoundTrips() {
        val b = Mime.build("Codrut", "me@example.org", listOf("ana@example.org"), emptyList(), "Ziua de mâine", "Ne vedem mâine la 5.\n.dot line" + EmailCapability.footer(null))
        val m = Mime.parse(b)
        assertEquals("Ziua de mâine", m.headers["subject"])
        assertTrue(m.text.endsWith("Email sent by Jav,\nGet your own Jav Assistant from https://go.codrutsoft.com/jav"), m.text)
        assertTrue(m.text.startsWith("Ne vedem mâine la 5."))
    }

    @Test fun foldersInModifiedUtf7() {
        assertEquals("&ZeVnLIqe-", Imap.encodeFolder("日本語"))
        assertEquals("Trimise & arhivă", Imap.decodeFolder(Imap.encodeFolder("Trimise & arhivă")))
    }

    /** A scripted IMAP server over TLS: login, select, search, fetch with literals. */
    @Test fun imapSearchAndFetchOverTls() {
        val server = id.sslContext.serverSocketFactory.createServerSocket(0)
        val header = "From: Ana <ana@example.org>\r\nSubject: Hello\r\n\r\n"
        thread(isDaemon = true) {
            (server.accept() as SSLSocket).use { s ->
                val r = BufferedReader(InputStreamReader(s.inputStream)); val w = s.outputStream
                fun send(x: String) { w.write(x.toByteArray()); w.flush() }
                send("* OK ready\r\n")
                while (true) {
                    val line = r.readLine() ?: break
                    val tag = line.substringBefore(' ')
                    val cmd = line.substringAfter(' ').uppercase()
                    when {
                        cmd.startsWith("CAPABILITY") -> send("* CAPABILITY IMAP4rev1 AUTH=PLAIN MOVE\r\n$tag OK done\r\n")
                        cmd.startsWith("AUTHENTICATE") -> { send("+ \r\n"); r.readLine(); send("$tag OK logged in\r\n") }
                        cmd.startsWith("EXAMINE") || cmd.startsWith("SELECT") -> send("* 2 EXISTS\r\n* OK [UIDVALIDITY 1] fine (really)\r\n$tag OK [READ-ONLY] done\r\n")
                        cmd.startsWith("UID SEARCH") -> send("* SEARCH 41 42\r\n$tag OK done\r\n")
                        cmd.startsWith("UID FETCH") -> send("* 1 FETCH (UID 42 FLAGS (\\Seen) INTERNALDATE \" 7-Jul-2026 10:00:00 +0000\" BODY[HEADER.FIELDS (FROM SUBJECT)] {${header.length}}\r\n$header)\r\n$tag OK done\r\n")
                        cmd.startsWith("LOGOUT") -> { send("* BYE bye\r\n$tag OK done\r\n"); break }
                        else -> send("$tag BAD what\r\n")
                    }
                }
            }
        }
        Imap.connect("127.0.0.1", server.localPort, implicitTls = true, tls = id.sslContext.socketFactory).use { imap ->
            imap.login("me", "pässword")
            assertTrue("MOVE" in imap.capabilities)
            imap.command("EXAMINE", Imap.Arg.Raw("\"INBOX\""))
            val uids = imap.command("UID SEARCH", Imap.Arg.Raw("FROM"), Imap.Arg.Str("Ana")).untagged.first().drop(1)
            assertEquals(listOf("41", "42"), uids)
            val items = fetchItems(imap.command("UID FETCH", Imap.Arg.Raw("42"), Imap.Arg.Raw("(UID FLAGS INTERNALDATE BODY.PEEK[HEADER.FIELDS (FROM SUBJECT)])")).untagged)
            assertEquals("42", items.single()["UID"])
            assertEquals("Hello", Mime.headers(items.single().entries.first { it.key.startsWith("BODY[") }.value.text())["subject"])
            assertEquals(2026, Mime.internalDate(items.single()["INTERNALDATE"]?.toString())?.year)
        }
    }

    /** A scripted SMTP server: STARTTLS, AUTH PLAIN, the message with dot-stuffing. */
    @Test fun smtpSendsOverStartTls() {
        val server = ServerSocket(0)
        var got = ""
        val done = thread(isDaemon = true) {
            server.accept().use { plain ->
                var r = BufferedReader(InputStreamReader(plain.inputStream)); var w = plain.outputStream
                fun send(x: String) { w.write(x.toByteArray()); w.flush() }
                send("220 hi\r\n")
                var tls: SSLSocket? = null
                while (true) {
                    val l = r.readLine() ?: break
                    when {
                        l.startsWith("EHLO") -> send(if (tls == null) "250-hi\r\n250 STARTTLS\r\n" else "250-hi\r\n250 AUTH PLAIN LOGIN\r\n")
                        l == "STARTTLS" -> { send("220 go\r\n")
                            tls = (id.sslContext.socketFactory.createSocket(plain, "127.0.0.1", plain.port, false) as SSLSocket).apply { useClientMode = false; startHandshake() }
                            r = BufferedReader(InputStreamReader(tls.inputStream)); w = tls.outputStream }
                        l.startsWith("AUTH PLAIN") -> send("235 ok\r\n")
                        l.startsWith("MAIL") || l.startsWith("RCPT") -> send("250 ok\r\n")
                        l == "DATA" -> { send("354 go\r\n"); val b = StringBuilder()
                            while (true) { val x = r.readLine() ?: break; if (x == ".") break; b.append(x).append('\n') }
                            got = b.toString(); send("250 queued\r\n") }
                        l == "QUIT" -> { send("221 bye\r\n"); break }
                    }
                }
            }
        }
        val msg = Mime.build("", "me@example.org", listOf("ana@example.org"), emptyList(), "Hi", "line\n.starts with a dot")
        Smtp.send("127.0.0.1", server.localPort, "me", "pw", "me@example.org", listOf("ana@example.org"), msg, implicitTls = false, tls = id.sslContext.socketFactory)
        done.join(5_000)
        assertTrue("Subject: Hi" in got, got)
        assertTrue("\n..starts with a dot" in got, got)
    }

    @Test fun accountsFileAndProviders() {
        val f = kotlin.io.path.createTempDirectory("jav-acc").toFile().resolve("email-accounts.conf")
        f.writeText("default = work\n[gmail]\naddress = me@gmail.com\npassword = a b c d\n[work]\naddress = me@firma.ro\npassword = x#y\nsmtp = mail.firma.ro:587\n")
        val a = Accounts(f)
        assertEquals(listOf("gmail", "work"), a.all.map { it.id })
        assertEquals("work", a.default?.id)
        assertEquals("imap.gmail.com", a.pick("my gmail").single().imapHost)
        assertEquals("x#y", a.pick("work").single().password)
        assertEquals("mail.firma.ro" to 587, a.all[1].smtpHost to a.all[1].smtpPort)
        assertEquals(2, a.pick("").size)
    }

    // Owner: "attach 'file' to the email I am sending, also if an email has attachments it should tell me".
    @Test fun attachmentsBothWays() {
        val pdf = ByteArray(3000) { (it % 251).toByte() }
        val raw = Mime.build("Me", "me@example.org", listOf("ana@example.org"), emptyList(), "Report", "Here it is",
            files = listOf("report.pdf" to pdf, "notes.txt" to "hello".toByteArray()))
        val m = Mime.parse(raw)
        assertEquals("Here it is", m.text)
        assertEquals(listOf("report.pdf", "notes.txt"), m.attachments.map { it.name })
        assertEquals("application/pdf", m.attachments[0].type)
        assertTrue(pdf.contentEquals(m.attachments[0].data))
        assertEquals("hello", String(m.attachments[1].data))
        assertTrue(Mime.parse(Mime.build("Me", "me@example.org", listOf("a@b.c"), emptyList(), "x", "plain")).attachments.isEmpty())
    }
}
