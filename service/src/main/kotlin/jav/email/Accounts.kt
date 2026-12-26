package jav.email

import java.io.File

/** One email account: IMAP to read, SMTP to send, a password (an app password where the provider has them). */
data class Account(
    /** What the owner calls it: "gmail", "work". The section name in email-accounts.conf. */
    val id: String,
    val address: String,
    val password: String,
    val user: String = address,
    val imapHost: String,
    val imapPort: Int = 993,
    val smtpHost: String,
    val smtpPort: Int = 465,
    /** The name on sent mail. */
    val name: String = "",
    /** Where archive moves mail ("" = found from the server's folders). */
    val archive: String = "",
) {
    val gmail get() = imapHost.endsWith("gmail.com")
}

/**
 * email-accounts.conf, next to email.conf (owner: hand-editable, passwords in it, so it is private: never committed,
 * readable only by the owner). One [section] per account; the top `default = <account>` is the one mail is sent from.
 *
 *   default = gmail
 *   [gmail]
 *   address = me@gmail.com
 *   password = abcd efgh ijkl mnop
 *   # imap = imap.gmail.com:993, smtp = smtp.gmail.com:465, user = …, name = …, archive = …
 */
class Accounts(val file: File) {
    @Volatile var all: List<Account> = emptyList(); private set
    @Volatile var defaultId: String = ""; private set
    @Volatile var problems: List<String> = emptyList(); private set
    private var stamp = -1L

    val default: Account? get() = all.firstOrNull { it.id == defaultId } ?: all.firstOrNull()

    init {
        if (!file.exists()) {
            file.writeText(TEMPLATE)
            runCatching { java.nio.file.Files.setPosixFilePermissions(file.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")) }
        }
        reload()
    }

    /** Re-reads the file when it changed by hand. */
    @Synchronized fun reload() {
        if (file.lastModified() == stamp) return
        stamp = file.lastModified()
        val top = mutableMapOf<String, String>()
        val sections = linkedMapOf<String, MutableMap<String, String>>()
        var cur: MutableMap<String, String> = top
        for (raw in file.readLines()) {
            val l = raw.trim()
            if (l.isEmpty() || l.startsWith("#") || l.startsWith(";")) continue
            if (l.startsWith("[") && l.endsWith("]")) { cur = sections.getOrPut(l.drop(1).dropLast(1).trim().lowercase()) { mutableMapOf() }; continue }
            val i = l.indexOf('='); if (i <= 0) continue
            cur[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
        }
        val bad = mutableListOf<String>()
        all = sections.mapNotNull { (id, m) ->
            val address = m["address"]?.takeIf { '@' in it } ?: run { bad += "[$id]: no address"; return@mapNotNull null }
            val password = m["password"]?.takeIf { it.isNotEmpty() } ?: run { bad += "[$id]: no password"; return@mapNotNull null }
            val guess = Providers.guess(address)
            fun hp(v: String?, fallback: Pair<String, Int>) = v?.let { s -> s.substringBefore(':').trim() to (s.substringAfter(':', "").trim().toIntOrNull() ?: fallback.second) } ?: fallback
            val (ih, ip) = hp(m["imap"], guess.first); val (sh, sp) = hp(m["smtp"], guess.second)
            Account(id, address, password, m["user"] ?: address, ih, ip, sh, sp, m["name"].orEmpty(), m["archive"].orEmpty())
        }
        defaultId = top["default"]?.lowercase().orEmpty()
        if (defaultId.isNotEmpty() && all.none { it.id == defaultId }) bad += "default = $defaultId: no such account"
        problems = bad
    }

    /** The accounts an action covers: the one named ("gmail", its address, a part of either), else every one. */
    fun pick(named: String?): List<Account> {
        reload()
        val n = named?.trim()?.lowercase()?.removeSuffix(" account")?.removePrefix("my ")?.takeIf { it.isNotEmpty() && it !in setOf("all", "any", "every", "everything") }
            ?: return all.ifEmpty { throw jav.dcm.ActionException("no email accounts yet: add one to ${file.name}") }
        return listOfNotNull(all.firstOrNull { it.id == n } ?: all.firstOrNull { it.address.equals(n, true) }
            ?: all.firstOrNull { it.id.contains(n) || n.contains(it.id) } ?: all.firstOrNull { it.address.lowercase().contains(n) }
            ?: all.firstOrNull { it.imapHost.contains(n) })
            .ifEmpty { throw jav.dcm.ActionException("no email account called \"$named\" (accounts: ${all.joinToString { it.id }})") }
    }

    /** Where mail is sent from: the account named, else the default. */
    fun sender(named: String?): Account =
        if (named?.trim().isNullOrEmpty()) default ?: throw jav.dcm.ActionException("no email accounts yet: add one to ${file.name}")
        else pick(named).first()

    companion object {
        const val TEMPLATE = """# Jav's email accounts (private: it holds passwords; never share or commit this file).
# One [section] per account; its name is what you call it ("Jav, check my gmail"). Use an app password where the
# provider has them (Gmail, Yahoo, iCloud, Outlook…): Jav logs in with a password over IMAP and SMTP, no OAuth.
# The servers are found from the address for the big providers; set imap = host:port and smtp = host:port otherwise
# (993 / 465 = TLS from the start, other ports use STARTTLS).
#
# default = gmail          the account mail is sent from when you don't name one
#
# [gmail]
# address = you@gmail.com
# password = abcd efgh ijkl mnop
# name = Your Name         (optional: the name on mail you send)
# archive = [Gmail]/All Mail   (optional: where "archive" moves mail)
"""
    }
}

/** Servers of the big providers, by the address's domain. (imap host:port, smtp host:port) */
object Providers {
    private val known = mapOf(
        listOf("gmail.com", "googlemail.com") to (("imap.gmail.com" to 993) to ("smtp.gmail.com" to 465)),
        listOf("outlook.com", "hotmail.com", "live.com", "msn.com") to (("outlook.office365.com" to 993) to ("smtp-mail.outlook.com" to 587)),
        listOf("yahoo.com", "ymail.com") to (("imap.mail.yahoo.com" to 993) to ("smtp.mail.yahoo.com" to 465)),
        listOf("icloud.com", "me.com", "mac.com") to (("imap.mail.me.com" to 993) to ("smtp.mail.me.com" to 587)),
        listOf("fastmail.com", "fastmail.fm") to (("imap.fastmail.com" to 993) to ("smtp.fastmail.com" to 465)),
        listOf("gmx.com", "gmx.net", "gmx.de") to (("imap.gmx.net" to 993) to ("mail.gmx.net" to 465)),
        listOf("yandex.com", "yandex.ru") to (("imap.yandex.com" to 993) to ("smtp.yandex.com" to 465)),
        listOf("zoho.com", "zohomail.com") to (("imap.zoho.com" to 993) to ("smtp.zoho.com" to 465)),
        listOf("aol.com") to (("imap.aol.com" to 993) to ("smtp.aol.com" to 465)),
        listOf("mail.com") to (("imap.mail.com" to 993) to ("smtp.mail.com" to 465)),
        listOf("yahoo.ro") to (("imap.mail.yahoo.com" to 993) to ("smtp.mail.yahoo.com" to 465)),
    )

    fun guess(address: String): Pair<Pair<String, Int>, Pair<String, Int>> {
        val d = address.substringAfter('@').lowercase()
        return known.entries.firstOrNull { d in it.key }?.value ?: (("imap.$d" to 993) to ("smtp.$d" to 465))
    }
}
