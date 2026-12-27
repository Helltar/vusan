package com.helltar.vusan.infra

import com.helltar.vusan.infra.tables.ChatDiaryLookBackTable
import com.helltar.vusan.infra.tables.ChatDiaryTable
import com.helltar.vusan.infra.tables.TelegramChatStickerSetsTable
import com.helltar.vusan.infra.tables.TelegramChatStickersTable
import com.helltar.vusan.infra.tables.ConversationMessagesTable
import com.helltar.vusan.infra.tables.ConversationsTable
import com.helltar.vusan.infra.tables.GroupLogTable
import com.helltar.vusan.infra.tables.LeaveAloneTable
import com.helltar.vusan.infra.tables.MemoryTable
import com.helltar.vusan.infra.tables.TelegramPendingUpdatesTable
import com.helltar.vusan.infra.tables.TelegramPollsTable
import com.helltar.vusan.infra.tables.ScheduledTasksTable
import com.helltar.vusan.infra.tables.TelegramStickerSetsTable
import com.helltar.vusan.infra.tables.TelegramStickersTable
import com.helltar.vusan.infra.tables.TelegramWidgetVotesTable
import com.helltar.vusan.infra.tables.TelegramWidgetsTable
import org.jetbrains.exposed.v1.core.Table

/**
 * The shape the code expects, and the number the database carries in `PRAGMA user_version` to say it has it.
 *
 * Nothing is reconciled from declarations, which could add a column but never rebuild a key, so two
 * installations could diverge. A deployed database moves forward through [steps], plain SQL written once; one
 * older than the first step or newer than this build is not opened.
 */
internal object Schema {

    /** Raise by one for every schema change, together with the step that reaches it. */
    const val VERSION = 19

    /**
     * The steps between versions: the statements under `N` take a database from `N - 1` to `N`. Every step a
     * start needs runs in one transaction with the stamps.
     *
     * A released step is frozen: a database it already moved is never moved again, so editing one splits
     * deployments. SQL rather than [tables], which describe only the newest shape. `DatabaseMigrationTest`
     * proves the steps land on what a fresh database gets.
     */
    val steps: Map<Int, List<String>> =
        mapOf(
            5 to listOf(
                "CREATE TABLE leave_alone (platform VARCHAR(16) NOT NULL, chat_id VARCHAR(64) NOT NULL, " +
                        "user_id VARCHAR(64) NOT NULL, ends_at TEXT NOT NULL, " +
                        "CONSTRAINT pk_leave_alone PRIMARY KEY (platform, chat_id, user_id))",
            ),
            6 to listOf(
                "CREATE TABLE chat_diary_look_back (platform VARCHAR(16) NOT NULL, chat_id VARCHAR(64) NOT NULL, " +
                        "period VARCHAR(8) NOT NULL, first_day VARCHAR(10) NOT NULL, content TEXT NOT NULL, " +
                        "CONSTRAINT pk_chat_diary_look_back PRIMARY KEY (platform, chat_id, period, first_day))",
            ),
            7 to listOf(
                "UPDATE scheduled_tasks SET language = CASE language WHEN 'ENGLISH' THEN 'en' " +
                        "WHEN 'UKRAINIAN' THEN 'uk' WHEN 'RUSSIAN' THEN 'ru' WHEN 'SPANISH' THEN 'es' END",
            ),
            8 to listOf(
                "DROP TABLE group_log_digests",
            ),
            9 to listOf(
                "ALTER TABLE scheduled_tasks ADD COLUMN deliver_privately BOOLEAN DEFAULT 0 NOT NULL",
            ),
            10 to listOf(
                "CREATE TABLE telegram_widgets (chat_id BIGINT NOT NULL, message_id INT NOT NULL, thread_id INT NULL, " +
                        "widget_id VARCHAR(64) NULL, requests VARCHAR(8) NOT NULL, caption TEXT NOT NULL, chat_data TEXT NULL, " +
                        "public_data TEXT NULL, revision INT DEFAULT 0 NOT NULL, created_at TEXT NOT NULL, " +
                        "CONSTRAINT pk_telegram_widgets PRIMARY KEY (chat_id, message_id))",
                "CREATE INDEX telegram_widgets_widget_id ON telegram_widgets (widget_id)",
                "CREATE INDEX telegram_widgets_created_at ON telegram_widgets (created_at)",
                "CREATE TABLE telegram_widget_votes (chat_id BIGINT NOT NULL, message_id INT NOT NULL, " +
                        "user_id BIGINT NOT NULL, choice VARCHAR(64) NOT NULL, " +
                        "CONSTRAINT pk_telegram_widget_votes PRIMARY KEY (chat_id, message_id, user_id))",
            ),
            // frozen like every step, so written out rather than taken from [fullText], which may move on
            11 to listOf(
                "ALTER TABLE group_log ADD COLUMN thread_id VARCHAR(64) NULL",
                "ALTER TABLE group_log ADD COLUMN original_text TEXT NULL",
                "ALTER TABLE group_log ADD COLUMN media TEXT NULL",
                "ALTER TABLE group_log ADD COLUMN media_reading TEXT NULL",
                "CREATE VIRTUAL TABLE group_log_fts USING fts5(text, descriptor, forward_from, original_text, media_reading, " +
                        "content='group_log', content_rowid='id', tokenize='unicode61', prefix='2 3')",
                "CREATE TRIGGER group_log_fts_insert AFTER INSERT ON group_log BEGIN " +
                        "INSERT INTO group_log_fts (rowid, text, descriptor, forward_from, original_text, media_reading) " +
                        "VALUES (new.id, new.text, new.descriptor, new.forward_from, new.original_text, new.media_reading); END",
                "CREATE TRIGGER group_log_fts_delete AFTER DELETE ON group_log BEGIN " +
                        "INSERT INTO group_log_fts (group_log_fts, rowid, text, descriptor, forward_from, original_text, media_reading) " +
                        "VALUES ('delete', old.id, old.text, old.descriptor, old.forward_from, old.original_text, old.media_reading); END",
                "CREATE TRIGGER group_log_fts_update AFTER UPDATE ON group_log BEGIN " +
                        "INSERT INTO group_log_fts (group_log_fts, rowid, text, descriptor, forward_from, original_text, media_reading) " +
                        "VALUES ('delete', old.id, old.text, old.descriptor, old.forward_from, old.original_text, old.media_reading); " +
                        "INSERT INTO group_log_fts (rowid, text, descriptor, forward_from, original_text, media_reading) " +
                        "VALUES (new.id, new.text, new.descriptor, new.forward_from, new.original_text, new.media_reading); END",
                "INSERT INTO group_log_fts (group_log_fts) VALUES ('rebuild')",
            ),
            12 to listOf(
                "ALTER TABLE scheduled_tasks ADD COLUMN paused_for_chat_access BOOLEAN DEFAULT 0 NOT NULL",
            ),
            // telegram is the only messenger: every owned table loses `platform` and takes its ids as numbers.
            // each table is rebuilt and renamed into place; an `AUTOINCREMENT` counter keeps the highest id it
            // ever gave, since an old keyboard or a model's earlier answer may still name a deleted row's id.
            13 to listOf(
                "CREATE TABLE conversation_messages_new (id INTEGER PRIMARY KEY AUTOINCREMENT, user_id BIGINT NOT NULL, " +
                        "chat_id BIGINT NOT NULL, interaction_id VARCHAR(36) NOT NULL, \"role\" VARCHAR(16) NOT NULL, content TEXT NOT NULL, " +
                        "tool_call_id VARCHAR(128) NULL, tool_name VARCHAR(128) NULL, tool_is_error BOOLEAN NULL, created_at TEXT NOT NULL)",
                "INSERT INTO conversation_messages_new (id, user_id, chat_id, interaction_id, role, content, tool_call_id, " +
                        "tool_name, tool_is_error, created_at) SELECT id, CAST(user_id AS INTEGER), CAST(chat_id AS INTEGER), " +
                        "interaction_id, role, content, tool_call_id, tool_name, tool_is_error, created_at " +
                        "FROM conversation_messages WHERE platform = 'TELEGRAM'",
                "INSERT INTO sqlite_sequence (name, seq) SELECT 'conversation_messages_new', seq FROM sqlite_sequence WHERE name = 'conversation_messages' " +
                        "AND NOT EXISTS (SELECT 1 FROM sqlite_sequence WHERE name = 'conversation_messages_new')",
                "UPDATE sqlite_sequence SET seq = max(seq, (SELECT seq FROM sqlite_sequence WHERE name = 'conversation_messages')) " +
                        "WHERE name = 'conversation_messages_new' AND EXISTS (SELECT 1 FROM sqlite_sequence WHERE name = 'conversation_messages')",
                "DROP TABLE conversation_messages",
                "ALTER TABLE conversation_messages_new RENAME TO conversation_messages",
                "CREATE INDEX conversation_messages_user_id_chat_id ON conversation_messages (user_id, chat_id)",
                "CREATE TABLE conversations_new (user_id BIGINT NOT NULL, chat_id BIGINT NOT NULL, revision BIGINT DEFAULT 0 NOT NULL, " +
                        "summary TEXT NULL, summarized_through_message_id BIGINT DEFAULT 0 NOT NULL, " +
                        "CONSTRAINT pk_conversations PRIMARY KEY (user_id, chat_id))",
                "INSERT INTO conversations_new (user_id, chat_id, revision, summary, summarized_through_message_id) " +
                        "SELECT CAST(user_id AS INTEGER), CAST(chat_id AS INTEGER), revision, summary, summarized_through_message_id " +
                        "FROM conversations WHERE platform = 'TELEGRAM'",
                "DROP TABLE conversations",
                "ALTER TABLE conversations_new RENAME TO conversations",
                "CREATE TABLE group_log_new (id INTEGER PRIMARY KEY AUTOINCREMENT, chat_id BIGINT NOT NULL, message_id INT NULL, " +
                        "sender_id BIGINT NULL, sender_username VARCHAR(64) NULL, sender_name VARCHAR(200) NULL, kind VARCHAR(24) NOT NULL, " +
                        "text TEXT NULL, \"descriptor\" VARCHAR(200) NULL, forward_from VARCHAR(128) NULL, reply_to_message_id INT NULL, " +
                        "sent_at TEXT NOT NULL, thread_id INT NULL, original_text TEXT NULL, media TEXT NULL, media_reading TEXT NULL, " +
                        "CONSTRAINT chk_group_log_signed_integer_message_id CHECK (message_id BETWEEN -2147483648 AND 2147483647), " +
                        "CONSTRAINT chk_group_log_signed_integer_reply_to_message_id CHECK (reply_to_message_id BETWEEN -2147483648 AND 2147483647), " +
                        "CONSTRAINT chk_group_log_signed_integer_thread_id CHECK (thread_id BETWEEN -2147483648 AND 2147483647))",
                "INSERT INTO group_log_new (id, chat_id, message_id, sender_id, sender_username, sender_name, kind, text, " +
                        "descriptor, forward_from, reply_to_message_id, sent_at, thread_id, original_text, media, media_reading) " +
                        "SELECT id, CAST(chat_id AS INTEGER), CAST(message_id AS INTEGER), CAST(sender_id AS INTEGER), sender_username, " +
                        "sender_name, kind, text, descriptor, forward_from, CAST(reply_to_message_id AS INTEGER), sent_at, " +
                        "CAST(thread_id AS INTEGER), original_text, media, media_reading FROM group_log WHERE platform = 'TELEGRAM'",
                "INSERT INTO sqlite_sequence (name, seq) SELECT 'group_log_new', seq FROM sqlite_sequence WHERE name = 'group_log' " +
                        "AND NOT EXISTS (SELECT 1 FROM sqlite_sequence WHERE name = 'group_log_new')",
                "UPDATE sqlite_sequence SET seq = max(seq, (SELECT seq FROM sqlite_sequence WHERE name = 'group_log')) " +
                        "WHERE name = 'group_log_new' AND EXISTS (SELECT 1 FROM sqlite_sequence WHERE name = 'group_log')",
                "DROP TABLE group_log",
                "ALTER TABLE group_log_new RENAME TO group_log",
                "CREATE INDEX group_log_chat_id_sent_at ON group_log (chat_id, sent_at)",
                "CREATE UNIQUE INDEX group_log_chat_id_message_id ON group_log (chat_id, message_id)",
                "CREATE TRIGGER group_log_fts_insert AFTER INSERT ON group_log BEGIN " +
                        "INSERT INTO group_log_fts (rowid, text, descriptor, forward_from, original_text, media_reading) " +
                        "VALUES (new.id, new.text, new.descriptor, new.forward_from, new.original_text, new.media_reading); END",
                "CREATE TRIGGER group_log_fts_delete AFTER DELETE ON group_log BEGIN " +
                        "INSERT INTO group_log_fts (group_log_fts, rowid, text, descriptor, forward_from, original_text, media_reading) " +
                        "VALUES ('delete', old.id, old.text, old.descriptor, old.forward_from, old.original_text, old.media_reading); END",
                "CREATE TRIGGER group_log_fts_update AFTER UPDATE ON group_log BEGIN " +
                        "INSERT INTO group_log_fts (group_log_fts, rowid, text, descriptor, forward_from, original_text, media_reading) " +
                        "VALUES ('delete', old.id, old.text, old.descriptor, old.forward_from, old.original_text, old.media_reading); " +
                        "INSERT INTO group_log_fts (rowid, text, descriptor, forward_from, original_text, media_reading) " +
                        "VALUES (new.id, new.text, new.descriptor, new.forward_from, new.original_text, new.media_reading); END",
                "INSERT INTO group_log_fts (group_log_fts) VALUES ('rebuild')",
                "CREATE TABLE chat_diary_new (chat_id BIGINT NOT NULL, \"day\" VARCHAR(10) NOT NULL, content TEXT NOT NULL, " +
                        "CONSTRAINT pk_chat_diary PRIMARY KEY (chat_id, day))",
                "INSERT INTO chat_diary_new (chat_id, day, content) SELECT CAST(chat_id AS INTEGER), day, content " +
                        "FROM chat_diary WHERE platform = 'TELEGRAM'",
                "DROP TABLE chat_diary",
                "ALTER TABLE chat_diary_new RENAME TO chat_diary",
                "CREATE TABLE chat_diary_look_back_new (chat_id BIGINT NOT NULL, period VARCHAR(8) NOT NULL, first_day VARCHAR(10) NOT NULL, " +
                        "content TEXT NOT NULL, CONSTRAINT pk_chat_diary_look_back PRIMARY KEY (chat_id, period, first_day))",
                "INSERT INTO chat_diary_look_back_new (chat_id, period, first_day, content) " +
                        "SELECT CAST(chat_id AS INTEGER), period, first_day, content FROM chat_diary_look_back WHERE platform = 'TELEGRAM'",
                "DROP TABLE chat_diary_look_back",
                "ALTER TABLE chat_diary_look_back_new RENAME TO chat_diary_look_back",
                "CREATE TABLE leave_alone_new (chat_id BIGINT NOT NULL, user_id BIGINT NOT NULL, ends_at TEXT NOT NULL, " +
                        "CONSTRAINT pk_leave_alone PRIMARY KEY (chat_id, user_id))",
                "INSERT INTO leave_alone_new (chat_id, user_id, ends_at) " +
                        "SELECT CAST(chat_id AS INTEGER), CAST(user_id AS INTEGER), ends_at FROM leave_alone WHERE platform = 'TELEGRAM'",
                "DROP TABLE leave_alone",
                "ALTER TABLE leave_alone_new RENAME TO leave_alone",
                "CREATE TABLE scheduled_tasks_new (id INTEGER PRIMARY KEY AUTOINCREMENT, user_id BIGINT NOT NULL, chat_id BIGINT NOT NULL, " +
                        "title VARCHAR(200) NULL, prompt TEXT NOT NULL, recurrence VARCHAR(100) NOT NULL, timezone VARCHAR(64) NOT NULL, " +
                        "next_fire_at TEXT NOT NULL, paused BOOLEAN DEFAULT 0 NOT NULL, self_initiated BOOLEAN DEFAULT 0 NOT NULL, " +
                        "chat_is_private BOOLEAN DEFAULT 1 NOT NULL, \"language\" VARCHAR(16) NULL, creator_message_id INT NULL, " +
                        "creator_thread_id INT NULL, creator_username VARCHAR(64) NULL, creator_display_name VARCHAR(200) NULL, " +
                        "deliver_privately BOOLEAN DEFAULT 0 NOT NULL, paused_for_chat_access BOOLEAN DEFAULT 0 NOT NULL, " +
                        "CONSTRAINT chk_scheduled_tasks_signed_integer_creator_message_id CHECK (creator_message_id BETWEEN -2147483648 AND 2147483647), " +
                        "CONSTRAINT chk_scheduled_tasks_signed_integer_creator_thread_id CHECK (creator_thread_id BETWEEN -2147483648 AND 2147483647))",
                "INSERT INTO scheduled_tasks_new (id, user_id, chat_id, title, prompt, recurrence, timezone, next_fire_at, paused, " +
                        "self_initiated, chat_is_private, language, creator_message_id, creator_thread_id, creator_username, " +
                        "creator_display_name, deliver_privately, paused_for_chat_access) SELECT id, CAST(user_id AS INTEGER), " +
                        "CAST(chat_id AS INTEGER), title, prompt, recurrence, timezone, next_fire_at, paused, self_initiated, " +
                        "chat_is_private, language, CAST(creator_message_id AS INTEGER), CAST(creator_thread_id AS INTEGER), " +
                        "creator_username, creator_display_name, deliver_privately, paused_for_chat_access " +
                        "FROM scheduled_tasks WHERE platform = 'TELEGRAM'",
                "INSERT INTO sqlite_sequence (name, seq) SELECT 'scheduled_tasks_new', seq FROM sqlite_sequence WHERE name = 'scheduled_tasks' " +
                        "AND NOT EXISTS (SELECT 1 FROM sqlite_sequence WHERE name = 'scheduled_tasks_new')",
                "UPDATE sqlite_sequence SET seq = max(seq, (SELECT seq FROM sqlite_sequence WHERE name = 'scheduled_tasks')) " +
                        "WHERE name = 'scheduled_tasks_new' AND EXISTS (SELECT 1 FROM sqlite_sequence WHERE name = 'scheduled_tasks')",
                "DROP TABLE scheduled_tasks",
                "ALTER TABLE scheduled_tasks_new RENAME TO scheduled_tasks",
                "CREATE INDEX scheduled_tasks_user_id ON scheduled_tasks (user_id)",
                "CREATE INDEX scheduled_tasks_paused_next_fire_at ON scheduled_tasks (paused, next_fire_at)",
                "CREATE TABLE memories_new (id INTEGER PRIMARY KEY AUTOINCREMENT, scope VARCHAR(16) NOT NULL, owner_id BIGINT NOT NULL, " +
                        "content TEXT NOT NULL)",
                "INSERT INTO memories_new (id, scope, owner_id, content) " +
                        "SELECT id, scope, CAST(owner_id AS INTEGER), content FROM memories WHERE platform = 'TELEGRAM'",
                "INSERT INTO sqlite_sequence (name, seq) SELECT 'memories_new', seq FROM sqlite_sequence WHERE name = 'memories' " +
                        "AND NOT EXISTS (SELECT 1 FROM sqlite_sequence WHERE name = 'memories_new')",
                "UPDATE sqlite_sequence SET seq = max(seq, (SELECT seq FROM sqlite_sequence WHERE name = 'memories')) " +
                        "WHERE name = 'memories_new' AND EXISTS (SELECT 1 FROM sqlite_sequence WHERE name = 'memories')",
                "DROP TABLE memories",
                "ALTER TABLE memories_new RENAME TO memories",
                "CREATE INDEX memories_scope_owner_id ON memories (scope, owner_id)",
            ),
            14 to listOf(
                "ALTER TABLE telegram_stickers ADD COLUMN description_version INT DEFAULT 0 NOT NULL",
            ),
            15 to listOf(
                "ALTER TABLE scheduled_tasks ADD COLUMN ping_owner BOOLEAN DEFAULT 1 NOT NULL",
            ),
            16 to listOf(
                "ALTER TABLE group_log ADD COLUMN unprompted BOOLEAN DEFAULT 0 NOT NULL",
            ),
            17 to listOf(
                "CREATE INDEX group_log_sent_at ON group_log (sent_at)",
            ),
            // every stored time was text in the JVM's zone and is UTC from here on. `local_to_utc` is the JVM's own
            // ([Db] lends it to the steps): SQLite's `utc` modifier goes by the C library's zone, which a container
            // without zone files takes for UTC whatever `TZ` says
            18 to listOf(
                "UPDATE telegram_pending_updates SET received_at = local_to_utc(received_at)",
                "UPDATE scheduled_tasks SET next_fire_at = local_to_utc(next_fire_at)",
                "UPDATE telegram_chat_stickers SET last_seen_at = local_to_utc(last_seen_at)",
                "UPDATE telegram_widgets SET created_at = local_to_utc(created_at)",
                "UPDATE telegram_chat_sticker_sets SET last_seen_at = local_to_utc(last_seen_at)",
                "UPDATE telegram_chat_sticker_sets SET learned_at = local_to_utc(learned_at)",
                "UPDATE telegram_sticker_sets SET refreshed_at = local_to_utc(refreshed_at)",
                "UPDATE leave_alone SET ends_at = local_to_utc(ends_at)",
                "UPDATE telegram_polls SET created_at = local_to_utc(created_at)",
                "UPDATE conversation_messages SET created_at = local_to_utc(created_at)",
                "UPDATE group_log SET sent_at = local_to_utc(sent_at)",
            ),
            19 to listOf(
                "ALTER TABLE scheduled_tasks ADD COLUMN check_command TEXT NULL",
            ),
        )

    /**
     * What [tables] cannot declare, run after them on a fresh database: the full-text index over the group log
     * and the triggers that keep it in step with every insert, edit and delete. It indexes the text, the media
     * label, the forward source, the text before an edit and what a tool read out of the message's file; `unicode61` folds case in every script, which
     * SQLite's own `LIKE` does only for ASCII.
     */
    val fullText: List<String> =
        listOf(
            "CREATE VIRTUAL TABLE group_log_fts USING fts5(text, descriptor, forward_from, original_text, media_reading, " +
                    "content='group_log', content_rowid='id', tokenize='unicode61', prefix='2 3')",
            "CREATE TRIGGER group_log_fts_insert AFTER INSERT ON group_log BEGIN " +
                    "INSERT INTO group_log_fts (rowid, text, descriptor, forward_from, original_text, media_reading) " +
                    "VALUES (new.id, new.text, new.descriptor, new.forward_from, new.original_text, new.media_reading); END",
            "CREATE TRIGGER group_log_fts_delete AFTER DELETE ON group_log BEGIN " +
                    "INSERT INTO group_log_fts (group_log_fts, rowid, text, descriptor, forward_from, original_text, media_reading) " +
                    "VALUES ('delete', old.id, old.text, old.descriptor, old.forward_from, old.original_text, old.media_reading); END",
            "CREATE TRIGGER group_log_fts_update AFTER UPDATE ON group_log BEGIN " +
                    "INSERT INTO group_log_fts (group_log_fts, rowid, text, descriptor, forward_from, original_text, media_reading) " +
                    "VALUES ('delete', old.id, old.text, old.descriptor, old.forward_from, old.original_text, old.media_reading); " +
                    "INSERT INTO group_log_fts (rowid, text, descriptor, forward_from, original_text, media_reading) " +
                    "VALUES (new.id, new.text, new.descriptor, new.forward_from, new.original_text, new.media_reading); END",
        )

    /** The oldest version [steps] can move forward; anything older was moved by hand. */
    val oldestStepped: Int = steps.keys.min() - 1

    val tables: List<Table> =
        listOf(
            ConversationMessagesTable,
            ConversationsTable,
            GroupLogTable,
            ChatDiaryTable,
            ChatDiaryLookBackTable,
            LeaveAloneTable,
            ScheduledTasksTable,
            MemoryTable,
            TelegramStickersTable,
            TelegramStickerSetsTable,
            TelegramChatStickerSetsTable,
            TelegramChatStickersTable,
            TelegramPendingUpdatesTable,
            TelegramPollsTable,
            TelegramWidgetsTable,
            TelegramWidgetVotesTable,
        )
}
