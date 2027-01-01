# Storage

The SQLite database: how it is reached, how its shape moves between releases, what each table holds
and how long. Part of the [architecture index](../architecture.md). The operator's side — backups,
updates — is in [configuration](../configuration.md#updates-and-backups).

## Access

`infra/Database.kt` is the only way in. `Db.connect(path)` opens the file once, and from then on:

- **`Db.dbTransaction { … }`** — for anything that writes. Writers queue one at a time in a fair
  mutex, on one connection that opens each transaction with `BEGIN IMMEDIATE`, so SQLite never sees
  two writers from this process. A block therefore never suspends and does no network or other slow
  work: it would hold every other writer.
- **`Db.dbRead { … }`** — for what only reads, on a pool of connections that refuse to write
  (`query_only`), each reading its own snapshot beside the writer in WAL mode. A write sent this way
  fails loudly instead of slipping past the queue.
- **Nothing else** — Exposed's `transaction {}` and `suspendTransaction(...)` outside that file are a
  detekt finding.

Every connection runs with `synchronous=NORMAL`, which keeps every committed transaction in WAL mode,
and `secure_delete`, which zeroes a deleted row instead of leaving it in a free page.
`Db.checkpoint` folds the WAL back into the file after an erasure.

## Schema versions

`infra/Schema.kt` declares the shape the code expects, and SQLite's `PRAGMA user_version` carries the
number saying a database has it. Nothing is reconciled from declarations, which could add a column but
never rebuild a key, so two installations could drift apart.

- **A fresh database** — created whole from the table declarations and stamped with
  `Schema.VERSION`. `Schema.fullText` adds the FTS5 index and its triggers, which Exposed cannot
  declare.
- **An older one** — moved forward through `Schema.steps`: plain SQL per version, all the steps a
  start needs in one transaction with the stamps, after a `VACUUM INTO` copy is left beside the file
  (`vusan.db.schema-<N>`).
- **A change** — edit the table, raise `Schema.VERSION` by one and add the step that reaches it. A
  released step is frozen: a database it already moved is never moved again, so editing one splits
  deployments. `DatabaseMigrationTest` proves the steps land on what a fresh database gets.
- **What stops a start** — a database older than the first step, or newer than the build.

## Tables

Times are UTC text of one width (`utcTimestamp`), so text order is time order whatever `TZ` says.

Rows key on Telegram's own ids, as numbers. A conversation is one person in one chat, so a private
exchange never replays as that person's words in a group.

| Table | Keyed on | Kept |
|---|---|---|
| `conversation_messages` | person and chat, then interaction | until recapped; then the last 100 interactions, for `CONVERSATION_RETENTION_DAYS` |
| `conversations` | person and chat | the recap, its watermark and the revision `/clear` raises |
| `memories` | owner: a person or a group | 20 entries per owner, the oldest dropped |
| `scheduled_tasks` | id, read by person and by due time | until the last fire, then deleted |
| `leave_alone` | chat and person | until the request ends |
| `group_log`, `group_log_fts` | id, read by chat and send time | for good |
| `chat_diary`, `chat_diary_look_back` | chat and day, chat and span | for good, like the log |
| `telegram_pending_updates` | update id | until picked up, or `SPOOL_RETENTION` |
| `telegram_polls` | poll id | 30 days |
| `telegram_widgets`, `telegram_widget_votes` | chat and message | 90 days |
| `telegram_sticker_sets`, `telegram_stickers` | set name, `file_unique_id` | shared by every chat; re-read daily |
| `telegram_chat_sticker_sets`, `telegram_chat_stickers` | chat and set, chat and sticker | which stickers a chat uses |

The `telegram_` tables are read and written by `telegram/` alone.

## Retention

Each store prunes where it is written, and `infra/Maintenance` runs a pass on the way up and every six
hours for what nobody writes to any more ([scheduled work](scheduling.md#maintenance)).

- **Never pruned** — the group log and the diary. Only the owner's `/forget` deletes them, a group at
  a time ([commands](commands.md#forgetting-a-group)).
- **Wiped on request** — `/clear` deletes one conversation and its recap, and raises its revision so
  an unanswered choice from before it no longer answers.
