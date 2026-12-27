# Jav-Email protocol

A device of the proxy (platform `email`, see ../Jav-DCM/PROTOCOL.md for the link). One capability, `email`.
Empty arguments mean "not given" (the brain's grammar sends every key). `account` = an account's name from
email-accounts.conf, its address or a part of either; empty = every account. Email ids: `<account>:<uid>` (inbox) or
`<account>:<folder>:<uid>`.

| Action | Arguments | Result |
|---|---|---|
| `email.viewaccounts` | – | `accounts: [{name, address, default?, unread?, problem?}]`, `problems?` (bad lines in the file) |
| `email.viewemails` | `account?, search? (subject / text), from? (name or address), since?, until? (YYYY-MM-DD, today, yesterday), unread? ("true"), folder? (inbox, sent, archive, trash, spam, a name), limit? (10)` | `emails: [{id, from, subject, date, account, unread?, folder?}]` newest first, every account merged; `matching`, `failed?` |
| `email.read` | `email` (an id, or words of the subject / sender: the newest match in the inbox), `account?` | `email: {id, from, to, cc?, subject, date, account, text (≤ 6000), attachmentCount?, attachments?: [{name, type, size}]}`; marks it read |
| `email.attachments` | `email`, `account?` | `{id, email (subject), count, attachments: [{name, type, size}]}` |
| `email.saveattachments` | `email`, `name?` (one of them; empty / "all" = all), `account?` | `{email, files: [{name, type, size, base64}]}` (≤ 20 MB together); the brain writes them on the owner's device |
| `email.markallasread` | `account?` | `marked: {account: count}` (inbox) |
| `email.delete` | `email, account?` | `deleted, from, account, to` (moved to the Trash; no Trash folder = expunged). **Off by default** (owner) |
| `email.archive` | `email, account?` | `archived, from, account, to` (Gmail: All Mail; else the \Archive folder, else "Archive", made if missing) |
| `email.send` | `to` (addresses, comma-separated), `subject, text, from?` (an account; else the default), `files?` ([{name, base64}], ≤ 20 MB) | `sent, from, to, subject, attached?` — **off by default** |
| `email.reply` | `email, text, all?` ("true" = everyone), `account?`, `files?` | `sent, from, to, subject` — **off by default**; Re:, In-Reply-To / References, the original quoted |

send and reply follow their level: at Ask they answer "CONFIRM: …" until sent again with `_confirmed: true` (the owner's Send on screen); every sent
email gets "Email sent by <assistant>,\nGet your own Jav Assistant from https://go.codrutsoft.com/jav" at the bottom of what Jav wrote
(`assistant`: the name the brain sends, else "Jav"; `footer: false` leaves it out: Javy's Settings → Advanced → Signatures). Non-Gmail accounts also get a copy in
their Sent folder.
