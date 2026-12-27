package jav.email

import jav.dcm.ActionException
import jav.dcm.Capability
import jav.dcm.act
import jav.dcm.intOr
import jav.dcm.result
import jav.dcm.str
import jav.dcm.strOrNull
import jav.email.Imap.Arg
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** One email as a list shows it. [id]: "gmail:1234" (the inbox) or "gmail:Sent:1234". */
data class Mail(val account: String, val folder: String, val uid: Long, val from: String, val to: String, val cc: String,
                val subject: String, val date: ZonedDateTime?, val unread: Boolean, val messageId: String?, val references: String?,
                val replyTo: String?) {
    val id get() = if (folder.equals("INBOX", true)) "$account:$uid" else "$account:$folder:$uid"
}

/**
 * The "email" capability (owner: "IMAP, password auth, app passwords, no OAuth"; several accounts, every one by default
 * unless one is named):
 *   viewaccounts · viewemails {account?, search?, from?, since?, until?, unread?, folder?, limit?} (newest first, all
 *   accounts as one) · read {email, account?} · markallasread {account?} · archive {email, account?} ·
 *   attachments {email, account?} (name, type, size) · saveattachments {email, name?, account?} (the files, base64) ·
 *   send {to, subject, text, from?, files?} · reply {email, text, all?, account?, files?} (files: [{name, base64}])
 * send / reply are off by default; their level decides (owner: "since ask can be defined server side, no need to confirm
 * actions for send on the client"): Ask = "CONFIRM: …" and the brain's popup, Enable = sent at once. Every sent email ends with [footer] (owner).
 */
class EmailCapability(private val accounts: Accounts, private val log: (String) -> Unit = {}) :
    Capability("email", "Email", "Read, search, archive and send the owner's email (IMAP / SMTP)") {

    companion object {
        /** Owner: "It should always add at the bottom" (their words). */
        /** Owner: "Email sent by [assistant name],\nGet your own Jav Assistant from https://go.codrutsoft.com/jav". */
        fun footer(assistant: String?) = "\n\nEmail sent by ${assistant?.trim()?.takeIf { it.isNotEmpty() }?.take(40) ?: "Jav"},\nGet your own Jav Assistant from https://go.codrutsoft.com/jav"
        /** Attachments in or out of one action, together (base64 on the link: a third more). */
        const val MAX_FILES = 20 shl 20
        private val ID = Regex("""^([a-z0-9_.\-]+):(?:(.+):)?(\d+)$""", RegexOption.IGNORE_CASE)
        private val IMAP_DAY = DateTimeFormatter.ofPattern("d-MMM-yyyy", Locale.ENGLISH)
        private val SHOWN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        private const val HEADER_FIELDS = "BODY.PEEK[HEADER.FIELDS (FROM TO CC SUBJECT DATE MESSAGE-ID REFERENCES REPLY-TO)]"
    }

    override fun unavailableReason(): String? = if (accounts.all.isEmpty()) "no accounts in ${accounts.file.name}" else null

    private fun <T> session(a: Account, body: (Imap) -> T): T {
        val imap = try { Imap.connect(a.imapHost, a.imapPort) } catch (e: Exception) { throw ActionException("${a.id}: can't reach ${a.imapHost}: ${e.message}") }
        try {
            try { imap.login(a.user, a.password) } catch (e: ImapException) { throw ActionException("${a.id}: login refused (${e.message?.substringAfter(": ")?.take(120)}). Gmail, Yahoo, iCloud and Outlook need an app password") }
            return body(imap)
        } finally { imap.close() }
    }

    /** name → flags of every folder. */
    private fun folders(imap: Imap): List<Pair<String, Set<String>>> = imap.command("LIST", Arg.Str(""), Arg.Str("*")).untagged
        .filter { it.getOrNull(0)?.toString()?.uppercase() == "LIST" }
        .mapNotNull { l -> val name = l.getOrNull(3)?.text() ?: return@mapNotNull null
            Imap.decodeFolder(name) to ((l.getOrNull(1) as? List<*>)?.map { it.toString().lowercase() }?.toSet() ?: emptySet()) }

    private fun folderNamed(imap: Imap, want: String?): String {
        val w = want?.trim().orEmpty()
        if (w.isEmpty() || w.equals("inbox", true)) return "INBOX"
        val all = folders(imap)
        val byFlag = mapOf("sent" to "\\sent", "trash" to "\\trash", "spam" to "\\junk", "junk" to "\\junk", "drafts" to "\\drafts",
            "archive" to "\\archive", "all" to "\\all", "starred" to "\\flagged")
        byFlag[w.lowercase()]?.let { f -> all.firstOrNull { f in it.second }?.let { return it.first } }
        return all.firstOrNull { it.first.equals(w, true) }?.first ?: all.firstOrNull { it.first.substringAfterLast('/').equals(w, true) }?.first
            ?: all.firstOrNull { it.first.contains(w, true) }?.first ?: throw ActionException("no folder called \"$w\" (folders: ${all.take(15).joinToString { it.first }})")
    }

    private fun select(imap: Imap, folder: String, write: Boolean) =
        imap.command(if (write) "SELECT" else "EXAMINE", Arg.Raw(Imap.quoted(Imap.encodeFolder(folder)) ?: "\"${Imap.encodeFolder(folder)}\""))

    /**
     * The owner's words as IMAP search keys, the forgiving way (owner: "and and & are the same thing, spaces don't matter,
     * uppercase does not matter, symbols can usually be ignored"): one key per word, so their order and what's between them
     * don't matter (IMAP SEARCH ignores case itself); symbols and "&" / "and" are dropped, one-letter words too when there
     * are others; a word with accents also matches without them ("Ștefan" or "Stefan"). Spaces inside a word ("whats app"
     * for "WhatsApp") can't be bridged here: the server does the matching.
     */
    private fun wordKeys(key: String, q: String): List<Arg> {
        val all = q.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() && it != "and" }
        val words = all.filter { it.length > 1 }.ifEmpty { all }.distinct()
        return words.flatMap { w ->
            val plain = jav.dcm.SearchText.key(w)
            if (plain.isEmpty() || plain == w) listOf(Arg.Raw(key), Arg.Str(w))
            else listOf(Arg.Raw("OR"), Arg.Raw(key), Arg.Str(w), Arg.Raw(key), Arg.Str(plain))
        }
    }

    private fun search(imap: Imap, criteria: List<Arg>): List<Long> {
        val utf8 = criteria.any { it is Arg.Str && Imap.quoted(it.s) == null }
        val args = (if (utf8) listOf(Arg.Raw("CHARSET UTF-8")) else emptyList()) + criteria.ifEmpty { listOf(Arg.Raw("ALL")) }
        return imap.command("UID SEARCH", *args.toTypedArray()).untagged.filter { it.getOrNull(0)?.toString()?.uppercase() == "SEARCH" }
            .flatMap { it.drop(1) }.mapNotNull { it?.toString()?.toLongOrNull() }.sorted()
    }

    /** The newest unread mail in [a]'s inbox (read-only: nothing is marked read), for the notifications. */
    fun unreadInbox(a: Account, limit: Int = 20): List<Mail> = session(a) { imap ->
        select(imap, "INBOX", false)
        headers(imap, a, "INBOX", search(imap, listOf(Arg.Raw("UNSEEN"))).takeLast(limit))
    }

    private fun headers(imap: Imap, a: Account, folder: String, uids: List<Long>): List<Mail> {
        if (uids.isEmpty()) return emptyList()
        val r = imap.command("UID FETCH", Arg.Raw(uids.joinToString(",")), Arg.Raw("(UID FLAGS INTERNALDATE $HEADER_FIELDS)"))
        return fetchItems(r.untagged).mapNotNull { m ->
            val uid = m["UID"]?.toString()?.toLongOrNull() ?: return@mapNotNull null
            val h = Mime.headers(m.entries.firstOrNull { it.key.startsWith("BODY[") }?.value.text())
            val flags = (m["FLAGS"] as? List<*>)?.map { it.toString().lowercase() }.orEmpty()
            Mail(a.id, folder, uid, h["from"].orEmpty(), h["to"].orEmpty(), h["cc"].orEmpty(), h["subject"].orEmpty().ifBlank { "(no subject)" },
                Mime.internalDate(m["INTERNALDATE"]?.toString()) ?: Mime.date(h["date"]), "\\seen" !in flags, h["message-id"], h["references"], h["reply-to"])
        }
    }

    private fun Mail.map(): Map<String, Any?> = buildMap {
        put("id", id); put("from", Mime.who(from)); put("subject", subject)
        date?.let { put("date", it.withZoneSameInstant(ZoneId.systemDefault()).format(SHOWN)) }
        put("account", account)
        if (unread) put("unread", true)
        if (!folder.equals("INBOX", true)) put("folder", folder)
    }

    private fun day(s: String?): LocalDate? = s?.trim()?.takeIf { it.isNotEmpty() }?.let {
        when (it.lowercase()) { "today" -> LocalDate.now(); "yesterday" -> LocalDate.now().minusDays(1)
            else -> runCatching { LocalDate.parse(it.take(10), java.time.format.DateTimeFormatter.ISO_LOCAL_DATE.withResolverStyle(java.time.format.ResolverStyle.LENIENT)) }.getOrElse { throw ActionException("can't read the date \"$s\": use YYYY-MM-DD") } }
    }

    private fun given(a: JsonObject, k: String) = a.strOrNull(k)?.trim()?.takeIf { it.isNotEmpty() && it.lowercase() != "none" }

    /** An email by its id, or the newest in the inbox whose subject / sender has the words. */
    private suspend fun find(a: JsonObject): Pair<Account, Mail> = withContext(Dispatchers.IO) {
        val which = a.str("email").trim()
        ID.matchEntire(which)?.let { m ->
            val acc = accounts.pick(m.groupValues[1]).first()
            val folder = m.groupValues[2].ifEmpty { "INBOX" }
            val mail = session(acc) { imap -> select(imap, folder, false); headers(imap, acc, folder, listOf(m.groupValues[3].toLong())).firstOrNull() }
                ?: throw ActionException("no email $which")
            return@withContext acc to mail
        }
        val words = which.lowercase().split(Regex("\\s+")).filter { it.length >= 2 && it !in setOf("the", "email", "from", "about", "my", "last", "latest") }
        val hits = coroutineScope {
            accounts.pick(given(a, "account")).map { acc -> async {
                runCatching { session(acc) { imap -> select(imap, "INBOX", false)
                    headers(imap, acc, "INBOX", search(imap, emptyList()).takeLast(80)).map { acc to it } } }.getOrDefault(emptyList())
            } }.awaitAll().flatten()
        }
        val match = hits.filter { (_, m) -> val hay = (m.subject + " " + m.from).lowercase(); words.isEmpty() || words.all { it in hay } }
        match.maxByOrNull { it.second.date?.toEpochSecond() ?: 0 } ?: throw ActionException("no recent email matches \"$which\"")
    }

    private fun move(imap: Imap, uid: Long, to: String) {
        val dest = Arg.Raw(Imap.quoted(Imap.encodeFolder(to)) ?: "\"${Imap.encodeFolder(to)}\"")
        if ("MOVE" in imap.capabilities) imap.command("UID MOVE", Arg.Raw(uid.toString()), dest)
        else {
            imap.command("UID COPY", Arg.Raw(uid.toString()), dest)
            imap.command("UID STORE", Arg.Raw(uid.toString()), Arg.Raw("+FLAGS.SILENT (\\Deleted)"))
            if ("UIDPLUS" in imap.capabilities) imap.command("UID EXPUNGE", Arg.Raw(uid.toString())) else imap.command("EXPUNGE")
        }
    }

    private fun Mime.Attachment.info() = mapOf("name" to name, "type" to type, "size" to sizeText(data.size))
    private fun sizeText(n: Int) = when { n < 1024 -> "$n B"; n < 1 shl 20 -> "${n / 1024} KB"; else -> "%.1f MB".format(Locale.ENGLISH, n / 1048576.0) }

    /** The whole message, parsed (text and attachments). */
    private suspend fun whole(acc: Account, m: Mail, markSeen: Boolean): Mime.Message = withContext(Dispatchers.IO) { session(acc) { imap ->
        select(imap, m.folder, markSeen)
        val raw = fetchItems(imap.command("UID FETCH", Arg.Raw(m.uid.toString()), Arg.Raw("(BODY.PEEK[])")).untagged)
            .firstOrNull()?.entries?.firstOrNull { it.key.startsWith("BODY[") }?.value as? ByteArray ?: throw ActionException("the email is gone")
        if (markSeen) imap.command("UID STORE", Arg.Raw(m.uid.toString()), Arg.Raw("+FLAGS.SILENT (\\Seen)"))
        Mime.parse(raw)
    } }

    /** `files: [{name, base64}]` (the brain reads them from the owner's device). */
    private fun files(a: JsonObject): List<Pair<String, ByteArray>> = ((a["files"] as? kotlinx.serialization.json.JsonArray) ?: return emptyList()).map { e ->
        val o = e as? JsonObject ?: throw ActionException("files: {name, base64} each")
        val name = (o["name"] as? JsonPrimitive)?.content?.substringAfterLast('/')?.ifBlank { null } ?: throw ActionException("a file without a name")
        name to runCatching { java.util.Base64.getDecoder().decode((o["base64"] as JsonPrimitive).content) }.getOrElse { throw ActionException("$name: not base64") }
    }.also { if (it.sumOf { f -> f.second.size } > MAX_FILES) throw ActionException("the attachments are over ${MAX_FILES shr 20} MB together") }

    private fun sendMail(acc: Account, to: List<String>, cc: List<String>, subject: String, body: String, inReplyTo: String? = null, refs: String? = null,
                         files: List<Pair<String, ByteArray>> = emptyList()) {
        val msg = Mime.build(acc.name, acc.address, to, cc, subject, body, inReplyTo, refs, files = files)
        val rcpt = (to + cc).map { Mime.addresses(it).firstOrNull()?.second ?: it }
        try { Smtp.send(acc.smtpHost, acc.smtpPort, acc.user, acc.password, acc.address, rcpt, msg) }
        catch (e: Exception) { throw ActionException("${acc.id}: not sent: ${e.message}") }
        // Gmail files sent mail itself; elsewhere a copy goes to the Sent folder.
        if (!acc.gmail) runCatching {
            session(acc) { imap -> folders(imap).firstOrNull { "\\sent" in it.second }?.let { imap.append(it.first, "\\Seen", msg) } }
        }.onFailure { log("${acc.id}: sent, but no copy in Sent: ${it.message}") }
    }

    private fun recipients(s: String?): List<String> = (s ?: "").split(Regex("[,;]")).map { it.trim() }.filter { it.isNotEmpty() }.onEach {
        if ('@' !in it) throw ActionException("\"$it\" isn't an email address")
    }

    override val actions = mapOf(
        "viewaccounts" to act { _ ->
            val list = accounts.apply { reload() }.all
            val rows = coroutineScope { list.map { acc -> async(Dispatchers.IO) {
                val unread = runCatching { session(acc) { imap ->
                    imap.command("STATUS", Arg.Raw("INBOX"), Arg.Raw("(UNSEEN)")).untagged.firstOrNull { it.getOrNull(0)?.toString()?.uppercase() == "STATUS" }
                        ?.let { (it.getOrNull(2) as? List<*>)?.let { l -> l.getOrNull(l.indexOfFirst { x -> x.toString().uppercase() == "UNSEEN" } + 1)?.toString()?.toIntOrNull() } }
                } }
                buildMap<String, Any?> {
                    put("name", acc.id); put("address", acc.address)
                    if (acc.id == accounts.default?.id) put("default", true)
                    unread.onSuccess { n -> n?.let { put("unread", it) } }.onFailure { put("problem", it.message) }
                }
            } }.awaitAll() }
            result("accounts" to rows, "problems" to accounts.problems.ifEmpty { null })
        },
        "viewemails" to act { a ->
            val limit = a.intOr("limit", 10).coerceIn(1, 50)
            val criteria = buildList {
                given(a, "from")?.let { addAll(wordKeys("FROM", it)) }
                given(a, "search")?.let { addAll(wordKeys("TEXT", it)) }
                day(given(a, "since"))?.let { add(Arg.Raw("SINCE ${it.format(IMAP_DAY)}")) }
                day(given(a, "until"))?.let { add(Arg.Raw("BEFORE ${it.plusDays(1).format(IMAP_DAY)}")) }
                if (a.strOrNull("unread")?.trim()?.lowercase() == "true") add(Arg.Raw("UNSEEN"))
            }
            val picked = accounts.pick(given(a, "account"))
            val failed = java.util.Collections.synchronizedList(mutableListOf<String>())
            val mails = coroutineScope { picked.map { acc -> async(Dispatchers.IO) {
                try { session(acc) { imap ->
                    val folder = folderNamed(imap, given(a, "folder"))
                    select(imap, folder, false)
                    val uids = search(imap, criteria)
                    (uids.size to headers(imap, acc, folder, uids.takeLast(limit)))
                } } catch (e: Exception) { failed += e.message ?: acc.id; 0 to emptyList() }
            } }.awaitAll() }
            val all = mails.flatMap { it.second }.sortedByDescending { it.date?.toEpochSecond() ?: 0 }.take(limit)
            if (all.isEmpty() && failed.size == picked.size && failed.isNotEmpty()) throw ActionException(failed.joinToString("; "))
            result("emails" to all.map { it.map() }, "matching" to mails.sumOf { it.first }, "accounts" to picked.map { it.id },
                "failed" to failed.toList().ifEmpty { null })
        },
        "read" to act { a ->
            val (acc, m) = find(a)
            val msg = whole(acc, m, markSeen = true)
            result("email" to m.map() - "unread" + mapOf("to" to Mime.who(m.to), "cc" to Mime.who(m.cc).ifEmpty { null },
                "text" to msg.text.take(6000), "attachmentCount" to msg.attachments.size.takeIf { it > 0 },
                "attachments" to msg.attachments.map { it.info() }.ifEmpty { null }))
        },
        // Owner: "I can ask it to tell me what the attachments are, I can ask it to save them".
        "attachments" to act { a ->
            val (acc, m) = find(a)
            val files = whole(acc, m, markSeen = false).attachments
            result("id" to m.id, "email" to m.subject, "count" to files.size, "attachments" to files.map { it.info() })
        },
        // The files themselves (base64): the brain writes them on the device the owner is at (~/Downloads).
        "saveattachments" to act { a ->
            val (acc, m) = find(a)
            val want = a.strOrNull("name")?.trim()?.lowercase().orEmpty().takeUnless { it.isEmpty() || it == "all" }
            val all = whole(acc, m, markSeen = false).attachments
            if (all.isEmpty()) throw ActionException("this email has no attachments")
            val files = if (want == null) all else all.filter { want in it.name.lowercase() }.ifEmpty { throw ActionException("no attachment called \"$want\" (it has: ${all.joinToString { it.name }})") }
            if (files.sumOf { it.data.size } > MAX_FILES) throw ActionException("the attachments are over ${MAX_FILES shr 20} MB together: save them one at a time")
            result("email" to m.subject, "files" to files.map { it.info() + ("base64" to java.util.Base64.getEncoder().encodeToString(it.data)) })
        },
        "markallasread" to act { a ->
            val done = coroutineScope { accounts.pick(given(a, "account")).map { acc -> async(Dispatchers.IO) {
                acc.id to runCatching { session(acc) { imap ->
                    select(imap, "INBOX", true)
                    val uids = search(imap, listOf(Arg.Raw("UNSEEN")))
                    uids.chunked(500).forEach { imap.command("UID STORE", Arg.Raw(it.joinToString(",")), Arg.Raw("+FLAGS.SILENT (\\Seen)")) }
                    uids.size
                } }
            } }.awaitAll() }
            if (done.all { it.second.isFailure }) throw ActionException(done.joinToString("; ") { it.second.exceptionOrNull()?.message.orEmpty() })
            result("marked" to done.associate { (id, r) -> id to (r.getOrNull() ?: "failed: ${r.exceptionOrNull()?.message}") })
        },
        "archive" to act { a ->
            val (acc, m) = find(a)
            val to = withContext(Dispatchers.IO) { session(acc) { imap ->
                val fs = folders(imap)
                val dest = acc.archive.ifEmpty { null }
                    ?: (if (acc.gmail) fs.firstOrNull { "\\all" in it.second }?.first else null)
                    ?: fs.firstOrNull { "\\archive" in it.second }?.first
                    ?: fs.firstOrNull { it.first.substringAfterLast('/').equals("archive", true) }?.first
                    ?: "Archive".also { imap.command("CREATE", Arg.Raw("Archive")) }
                select(imap, m.folder, true)
                move(imap, m.uid, dest)
                dest
            } }
            log("archived ${m.id} (${m.subject}) to $to")
            result("archived" to m.subject, "from" to Mime.who(m.from), "account" to acc.id, "to" to to)
        },
        // Owner: "the ability to delete … emails, but make it no by default" (email.delete is off in Jav-DCM's Levels.DEFAULTS).
        // Moved to the Trash (the server empties it later), so it can still be taken back there; no Trash = deleted.
        "delete" to act { a ->
            val (acc, m) = find(a)
            val where = withContext(Dispatchers.IO) { session(acc) { imap ->
                val fs = folders(imap)
                val trash = fs.firstOrNull { "\\trash" in it.second }?.first
                    ?: fs.firstOrNull { it.first.substringAfterLast('/').lowercase() in setOf("trash", "deleted", "deleted items", "deleted messages", "bin") }?.first
                select(imap, m.folder, true)
                if (trash != null && !trash.equals(m.folder, true)) { move(imap, m.uid, trash); trash }
                else {
                    imap.command("UID STORE", Arg.Raw(m.uid.toString()), Arg.Raw("+FLAGS.SILENT (\\Deleted)"))
                    if ("UIDPLUS" in imap.capabilities) imap.command("UID EXPUNGE", Arg.Raw(m.uid.toString())) else imap.command("EXPUNGE")
                    ""
                }
            } }
            log("deleted ${m.id} (${m.subject})" + if (where.isNotEmpty()) " to $where" else "")
            result("deleted" to m.subject, "from" to Mime.who(m.from), "account" to acc.id, "to" to where.ifEmpty { "gone (no Trash folder)" })
        },
        "send" to act { a ->
            val acc = accounts.sender(given(a, "from"))
            val to = recipients(a.str("to"))
            if (to.isEmpty()) throw ActionException("to whom?")
            val text = a.str("text").trim().ifEmpty { throw ActionException("the email is empty") }
            val subject = a.strOrNull("subject")?.trim().orEmpty()
            val files = files(a)
            withContext(Dispatchers.IO) { sendMail(acc, to, emptyList(), subject, text + (if (a.strOrNull("footer") == "false") "" else footer(a.strOrNull("assistant"))), files = files) }
            log("sent \"$subject\" from ${acc.id} to ${to.joinToString()}" + if (files.isEmpty()) "" else " with ${files.size} attachments")
            result("sent" to true, "from" to acc.address, "to" to to, "subject" to subject, "attached" to files.map { it.first }.ifEmpty { null })
        },
        "reply" to act { a ->
            val text = a.str("text").trim().ifEmpty { throw ActionException("the reply is empty") }
            val (acc, m) = find(a)
            val all = a.strOrNull("all")?.trim()?.lowercase() == "true"
            val original = withContext(Dispatchers.IO) { session(acc) { imap ->
                select(imap, m.folder, false)
                (fetchItems(imap.command("UID FETCH", Arg.Raw(m.uid.toString()), Arg.Raw("(BODY.PEEK[])")).untagged).firstOrNull()
                    ?.entries?.firstOrNull { it.key.startsWith("BODY[") }?.value as? ByteArray)?.let { Mime.parse(it).text }.orEmpty()
            } }
            val mine = acc.address.lowercase()
            val to = Mime.addresses(m.replyTo?.takeIf { it.isNotBlank() } ?: m.from).map { it.second }.filter { it.lowercase() != mine }.ifEmpty { Mime.addresses(m.from).map { it.second } }
            val cc = if (all) (Mime.addresses(m.to) + Mime.addresses(m.cc)).map { it.second }.filter { it.lowercase() != mine && it !in to }.distinct() else emptyList()
            val subject = if (m.subject.lowercase().startsWith("re:")) m.subject else "Re: ${m.subject}"
            val quote = original.lines().take(80).joinToString("\n") { "> $it" }
            val when_ = m.date?.withZoneSameInstant(ZoneId.systemDefault())?.format(SHOWN) ?: ""
            val body = text + (if (a.strOrNull("footer") == "false") "" else footer(a.strOrNull("assistant"))) + "\n\nOn $when_, ${Mime.who(m.from)} wrote:\n$quote"
            withContext(Dispatchers.IO) {
                sendMail(acc, to, cc, subject, body, m.messageId, listOfNotNull(m.references, m.messageId).joinToString(" ").ifEmpty { null }, files(a))
                runCatching { session(acc) { imap -> select(imap, m.folder, true); imap.command("UID STORE", Arg.Raw(m.uid.toString()), Arg.Raw("+FLAGS.SILENT (\\Answered)")) } }
            }
            log("replied to ${m.id} from ${acc.id}")
            result("sent" to true, "from" to acc.address, "to" to to + cc, "subject" to subject)
        },
    )
}
