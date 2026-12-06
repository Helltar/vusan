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
    const val VERSION = 12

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
