# Jav-Email

Part of **Jav**, a local-first voice assistant. This module gives every Jav your email: it links to the Jav proxy
like a device and offers the `email` capability. Ask "Jav, check my email", "any emails from Ana this week?", "read
the one about the invoice", "archive it", "mark everything as read", "email Ana that I'll be late".

- **IMAP + SMTP with a password** (an app password for Gmail, Yahoo, iCloud, Outlook…). No OAuth, no library: plain
  TLS sockets from the JDK, never a password in the clear (STARTTLS is required on non-TLS ports).
- **Several accounts.** Every action covers all of them unless you name one ("check my gmail"); mail is sent from the
  default account unless you name another.
- **Sending is off by default.** At Ask, Jav shows the draft on your screen with Send / Don't send first; at Enable it sends at once.
  Every email Jav sends ends with "Email sent by <your assistant's name>, Get your own Jav Assistant from https://go.codrutsoft.com/jav".

## Setup
```bash
./gradlew :service:run --args="--proxy https://your-proxy:7720"   # first start prints the block for the proxy's cap.conf
```
Then add your accounts to `email-accounts.conf` (made on first start, readable only by you):
```ini
default = gmail

[gmail]
address = you@gmail.com
password = abcd efgh ijkl mnop     # an app password

[work]
address = you@company.com
password = …
imap = mail.company.com:993        # only needed for providers Jav doesn't know
smtp = mail.company.com:587
```
`--check` logs in to every account and shows its unread count. To let Jav send, add to `email.conf`:
```ini
[levels]
email.send=on
email.reply=on
```

## Actions
See [PROTOCOL.md](PROTOCOL.md): `email.viewaccounts`, `email.viewemails`, `email.read`, `email.markallasread`,
`email.archive`, `email.send`, `email.reply`.
