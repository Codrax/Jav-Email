# Jav-Email

Part of **Jav** ("YOU-DEVICE"). The owner's email for every brain: a proxy device (platform `email`) with the `email`
capability. Architecture: `../CLAUDE.md`. Protocol: **PROTOCOL.md**.

## Layout
```
service/src/main/kotlin/jav/email/
  Imap.kt             IMAP4rev1 client on JDK TLS sockets (LOGIN / AUTHENTICATE PLAIN, literals, FETCH parser, modified UTF-7)
  Smtp.kt             SMTP: 465 = TLS, else STARTTLS (required), AUTH PLAIN / LOGIN, dot-stuffing
  Mime.kt             headers + encoded words, multipart, base64 / quoted-printable, charsets, HTML → text; builds plain mail
  Accounts.kt         email-accounts.conf (one [section] per account, `default =`), Providers (servers by domain)
  EmailCapability.kt  the actions
  Main.kt             CLI: --dir, --proxy, --listen, --name, --check, --pairing, --debug-ui (DcmDebugScreen), --render-png
```
A `DcmEngine` from `../Jav-DCM` (includeBuild). Build and test in a scratch copy with Jav-DCM next to it (a build here
rebuilds Jav-DCM's jars, which a running Javy may load).

## Decisions (owner)
- "IMAP, password auth, app passwords, no OAuth". No mail library (nothing was in the Gradle cache and installs need
  the owner's OK): IMAP, SMTP and MIME are written here.
- Several accounts; every action covers all of them unless one is named ("check my gmail"); viewemails merges them,
  newest first. A default account (`default =`) is where mail is sent from.
- email.send / email.reply are off by default (Jav-DCM `Levels.DEFAULTS`); their level decides (owner): Ask = the brain's
  popup with the draft, Enable = sent at once. (They used to need `_confirmed` whatever the level.)
- Every sent email ends with "Email sent by <assistant name>,\nGet your own Jav Assistant from https://go.codrutsoft.com/jav"
  (unless the brain sends `footer: false`: the owner switched the email signature off in Javy, 2026-12-27)
  (owner, 2026-12-27; the brain passes `assistant` = its name with send / reply, "Jav" when none).
- email.send to a contact's name: the brain looks the address up (contacts.viewcontacts on every device that has it).
- email.conf, email-accounts.conf (passwords, mode 600) and *.p12 are private: gitignored. Never commit them.
- **Notifications** (owner: "push to the notification stack when something new happens … pick how often to check and
  enable/disable this altogether for each module in the conf"): `[notifications] enabled=on|off, every=30s|5m|1h` in
  email.conf (Jav-DCM `NotifySettings`, written into the file when missing); new mail (unread in the inbox since the last look; the first look only notes what is there), every 5 min by default, pushed with `DcmEngine.notify` into the
  proxy's bucket (Jav-CAP), where the brains read them for recaps.

- **Attachments** (owner: "tell me how many attached files it has … save them … attach 'file' to the email"): read gives
  attachmentCount + name / type / size; `attachments` lists them; `saveattachments {email, name?}` returns the files as
  base64 (the brain writes them on the owner's device); send / reply take `files: [{name, base64}]` (multipart/mixed).
  At most 20 MB together (MAX_FILES).
- `email.delete` (owner, 2026-12-27: off by default): moves the mail to the Trash (no Trash folder = expunged).
