package jav.email

import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import jav.dcm.DcmConfigFile
import jav.dcm.DcmEngine
import jav.dcm.NotifySettings
import jav.dcm.LogLevel
import jav.dcm.debugui.DcmDebugScreen
import jav.link.TlsIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.time.LocalTime
import kotlin.system.exitProcess

private const val USAGE = """
Jav email: the owner's email accounts (IMAP + SMTP, passwords / app passwords), for every brain.
It links to the proxy (CAP) like a device and offers the "email" capability: view accounts and emails, read, mark all
as read, archive; send and reply (off until switched on in email.conf's [levels]: ask = confirmed on the owner's screen by
Jav first, on = sent at once).

  --dir <folder>          where email.conf (+ its TLS identity) and email-accounts.conf (the accounts, hand-edited) live
                          (default: the current folder)
  --proxy <url>           the proxy to dial, e.g. https://proxy.example (default on first start: https://127.0.0.1:7720)
  --listen <port>         also wait for the proxy to connect here (default 0 = off)
  --name <name>           name on the proxy (default "email")
  --check                 log in to every account, list its folders and unread count, then exit
  --pairing               print the block for the proxy's cap.conf and exit
  --update                install the latest GitHub release over this one, then exit
  --version               print the version and exit
"""
private const val DEBUG_USAGE = """
  --debug-ui              open the realtime debug window
  --render-png <file>     after 3 s, render the debug UI offscreen to a PNG and exit
"""

fun main(args: Array<String>) {
    val opts = parseArgs(args)
    val release = System.getProperty("jav.release") == "true"
    if ("help" in opts) { println(USAGE.trimIndent() + if (release) "" else "\n" + DEBUG_USAGE.trimIndent()); return }
    val version = System.getProperty("jav.version") ?: "dev"
    if ("version" in opts) { println(version); return }
    if ("update" in opts) {
        try { jav.link.SelfUpdate.run("Codrax/Jav-Email", version) } catch (e: Exception) { println("Update failed: ${e.message}"); exitProcess(1) }
        return
    }
    if (release && ("debug-ui" in opts || "render-png" in opts)) { println("This is a release build: no debug window."); exitProcess(2) }

    val dir = File(opts["dir"] ?: ".").canonicalFile.also { it.mkdirs() }
    val accounts = Accounts(File(dir, "email-accounts.conf"))
    accounts.problems.forEach { println("email-accounts.conf: $it") }
    if ("check" in opts) { check(accounts); return }

    val confFile = File(dir, "email.conf")
    var (config, created) = DcmConfigFile.load(confFile, opts["name"] ?: "email")
    if (created) config = config.copy(proxyHost = "127.0.0.1", proxyPort = 7720, listenPort = 0)
    opts["name"]?.let { config = config.copy(name = it) }
    opts["listen"]?.toIntOrNull()?.let { config = config.copy(listenPort = it) }
    opts["proxy"]?.let { p -> config = try { config.withProxyUrl(p) } catch (e: IllegalArgumentException) { println(e.message); exitProcess(2) } }

    lateinit var engine: DcmEngine
    val mail = EmailCapability(accounts) { runCatching { engine.log(LogLevel.INFO, it) } }
    val caps = listOf(mail)
    // New mail → the proxy's notification bucket (owner): [notifications] enabled / every in email.conf.
    val notes = NotifySettings.load(confFile)
    val extra = notes.section("New mail")
    // Rewritten when an action isn't in the file yet (owner: every action listed, commented with its default), keeping the values set.
    val listed = confFile.takeIf { it.isFile }?.readText().orEmpty()
    val missing = caps.any { c -> c.actions.keys.any { "${c.id}.$it=" !in listed } } || "[notifications]" !in listed
    if (created || missing || listOf("name", "listen", "proxy").any { it in opts }) DcmConfigFile.save(confFile, config, caps, ask = true, extra = extra)
    if ("pairing" in opts) { print(config.proxyEntry()); return }
    val identity = TlsIdentity.loadOrCreate(File(dir, "email-tls.p12"), "jav-email ${config.uuid}")
    engine = DcmEngine(config, identity, "email", caps, saveConfig = { DcmConfigFile.save(confFile, it, caps, ask = true, extra = NotifySettings.load(confFile).section("New mail")) })
    engine.askThroughClient = true   // "ask" actions are confirmed on the owner's screen by the brain
    if (created) {
        engine.log(LogLevel.INFO, "First start: made a new identity in $confFile")
        println("\nAdd this to the proxy's device list (cap.conf), or paste it in Javy's Settings → Proxy → Manage clients:\n\n" + config.proxyEntry())
    }

    CoroutineScope(Dispatchers.Default).launch {
        engine.logEvents.collect { e -> if (e.level != LogLevel.DEBUG || "verbose" in opts) println("${LocalTime.now().toString().take(12)} ${e.level.name.padEnd(5)} ${e.message}") }
    }
    engine.start()
    Runtime.getRuntime().addShutdownHook(Thread { engine.close() })
    // Every account's sign-in, in the background (the link to the proxy doesn't wait for slow mail servers).
    kotlin.concurrent.thread(isDaemon = true, name = "email-signin") {
        signInAll(accounts) { line -> engine.log(if ("FAILED" in line) LogLevel.WARN else LogLevel.INFO, line) }
    }

    if (notes.enabled) kotlin.concurrent.thread(isDaemon = true, name = "email-notify") { watchMail(accounts, mail, engine, notes) }
    else engine.log(LogLevel.INFO, "Notifications off ([notifications] in email.conf)")

    opts["render-png"]?.let { out ->
        Thread.sleep(3_000)
        val scene = androidx.compose.ui.ImageComposeScene(760, 1000, androidx.compose.ui.unit.Density(1f)) { DcmDebugScreen(engine) }
        scene.render(0)
        File(out).writeBytes(scene.render(1_000_000_000).encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)!!.bytes)
        println("Rendered $out"); exitProcess(0)
    }
    if ("debug-ui" in opts) {
        application {
            Window(onCloseRequest = ::exitApplication, title = "Jav · email · debug", state = rememberWindowState(width = 760.dp, height = 960.dp)) { DcmDebugScreen(engine) }
        }
        exitProcess(0)
    } else Thread.currentThread().join()
}

/**
 * New mail as notifications (owner: "the email client … can push to the notification stack when something new happens").
 * Every [NotifySettings.every] each account's unread inbox is looked at (read-only); mail that wasn't unread at the last
 * look is pushed (the first look only notes what's there: what was unread at start isn't new).
 */
internal fun watchMail(accounts: Accounts, mail: EmailCapability, engine: DcmEngine, notes: NotifySettings) {
    engine.log(LogLevel.INFO, "Notifications on: new mail checked every ${notes.every}")
    val seen = mutableMapOf<String, MutableSet<Long>>()
    while (true) {
        accounts.reload()
        for (a in accounts.all) {
            val now = runCatching { mail.unreadInbox(a) }.onFailure { engine.log(LogLevel.DEBUG, "${a.id}: new mail check failed: ${it.message}") }.getOrNull() ?: continue
            val known = seen[a.id]
            if (known != null) for (m in now.filter { it.uid !in known }) {
                val from = Mime.addresses(m.from).firstOrNull()?.let { (n, ad) -> n.ifEmpty { ad } } ?: m.from
                engine.notify("email", "New email from $from", m.subject + if (accounts.all.size > 1) " (${a.id})" else "",
                    key = m.messageId ?: "${a.id}:${m.uid}", at = m.date?.toInstant()?.toEpochMilli() ?: System.currentTimeMillis())
                engine.log(LogLevel.INFO, "${a.id}: new email from $from")
            }
            seen.getOrPut(a.id) { mutableSetOf() }.apply { if (known == null) clear(); addAll(now.map { it.uid }) }
        }
        Thread.sleep(notes.everyMs)
    }
}

/** One account's sign-in, reading (IMAP) and sending (SMTP): "ok · INBOX 1234 messages, 5 unread", else what failed. */
internal fun signIn(a: Account): Pair<Boolean, String> {
    val read = try {
        Imap.connect(a.imapHost, a.imapPort).use { imap ->
            imap.login(a.user, a.password)
            val st = imap.command("STATUS", Imap.Arg.Raw("INBOX"), Imap.Arg.Raw("(MESSAGES UNSEEN)")).untagged.firstOrNull()
            val f = (st?.getOrNull(2) as? List<*>)?.map { it.toString() }.orEmpty()
            val n = f.indexOf("MESSAGES").takeIf { it >= 0 }?.let { f.getOrNull(it + 1) }
            val u = f.indexOf("UNSEEN").takeIf { it >= 0 }?.let { f.getOrNull(it + 1) }
            "reading ok (INBOX: ${n ?: "?"} messages, ${u ?: "?"} unread)"
        }
    } catch (e: Exception) { return false to "reading FAILED (${a.imapHost}:${a.imapPort}): ${e.message ?: e.javaClass.simpleName}" }
    val send = try { Smtp.login(a.smtpHost, a.smtpPort, a.user, a.password); "sending ok" }
        catch (e: Exception) { return false to "$read · sending FAILED (${a.smtpHost}:${a.smtpPort}): ${e.message ?: e.javaClass.simpleName}" }
    return true to "$read · $send"
}

/** The account list, then each one's sign-in (owner: "a login process for each account to know if it succeeded"). */
internal fun signInAll(accounts: Accounts, out: (String) -> Unit) {
    if (accounts.all.isEmpty()) { out("No accounts yet: add one to ${accounts.file}"); return }
    out("Accounts (${accounts.all.size}): " + accounts.all.joinToString { "${it.id} <${it.address}>" + if (it.id == accounts.default?.id) " (default)" else "" })
    var ok = 0
    for (a in accounts.all) {
        out("${a.id}: signing in as ${a.user}…")
        val (good, what) = signIn(a)
        if (good) ok++
        out("${a.id}: ${if (good) "signed in · " else ""}$what")
    }
    out("Signed in: $ok of ${accounts.all.size}" + if (ok < accounts.all.size) " (fix the others in ${accounts.file.name}, then restart)" else "")
}

/** --check: the same, then exit, so a wrong password shows before Jav needs it. */
private fun check(accounts: Accounts) = signInAll(accounts) { println(it) }

private fun parseArgs(args: Array<String>): Map<String, String> {
    val flags = setOf("debug-ui", "help", "update", "version", "pairing", "verbose", "check")
    val out = mutableMapOf<String, String>()
    var i = 0
    while (i < args.size) {
        val a = args[i].removePrefix("--")
        if (a in flags || a == "h") { out[if (a == "h") "help" else a] = ""; i++ } else { out[a] = args.getOrElse(i + 1) { "" }; i += 2 }
    }
    return out
}
