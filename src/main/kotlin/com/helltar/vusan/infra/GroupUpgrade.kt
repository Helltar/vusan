package com.helltar.vusan.infra

import com.helltar.vusan.infra.tables.GroupLogTable
import com.helltar.vusan.infra.tables.ScheduledTasksTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update

/**
 * Moves what is kept about a group to the id it goes on under once it became a supergroup: Telegram gives it a new
 * one, and the old one takes no message any more.
 *
 * Message ids stay behind. The supergroup counts its own from one, so an old id would name somebody else's message
 * there. Where the new id holds a row of its own already (a person's conversation, a day of the diary), that row
 * stands and the old one stays where it was. Running it again moves only what is left.
 *
 * Plain SQL over every table that names a chat, as a schema step is, since no repository owns them all. Widgets are
 * left out: a group takes none, and each is its message.
 */
object GroupUpgrade {

    private const val LOG_LINES_AT_ONCE = 500

    // one row a chat and day, span, person or sticker
    private val KEYED_ON_CHAT =
        listOf("chat_diary", "chat_diary_look_back", "leave_alone", "telegram_chat_stickers", "telegram_chat_sticker_sets")

    /** How many tasks and log lines went to the new id. */
    data class Moved(val tasks: Int, val logLines: Int)

    suspend fun move(from: Long, to: Long): Moved {
        require(from < 0 && to < 0 && from != to) { "not a group and its supergroup: from=[$from] to=[$to]" }

        val tasks =
            Db.dbTransaction {
                val held = "SELECT user_id FROM conversations WHERE chat_id = $to"

                // the topic needs nothing: a group without the upgrade has none
                exec("UPDATE scheduled_tasks SET creator_message_id = NULL WHERE chat_id = $from")
                exec("UPDATE conversation_messages SET chat_id = $to WHERE chat_id = $from AND user_id NOT IN ($held)")
                exec("UPDATE conversations SET chat_id = $to WHERE chat_id = $from AND user_id NOT IN ($held)")
                exec("UPDATE memories SET owner_id = $to WHERE scope = 'CHAT' AND owner_id = $from")
                exec("UPDATE telegram_polls SET chat_id = $to WHERE chat_id = $from")

                KEYED_ON_CHAT.forEach { exec("UPDATE OR IGNORE $it SET chat_id = $to WHERE chat_id = $from") }

                ScheduledTasksTable.update({ ScheduledTasksTable.chatId eq from }) { it[chatId] = to }
            }

        var logLines = 0

        // every line is indexed again as it moves, so a long log goes in pieces that let other writes in between
        do {
            val moved = moveLogLines(from, to)
            logLines += moved
        } while (moved > 0)

        return Moved(tasks, logLines)
    }

    private suspend fun moveLogLines(from: Long, to: Long): Int = Db.dbTransaction {
        val lines =
            GroupLogTable
                .select(GroupLogTable.id)
                .where { GroupLogTable.chatId eq from }
                .limit(LOG_LINES_AT_ONCE)
                .map { it[GroupLogTable.id] }

        if (lines.isEmpty()) return@dbTransaction 0

        GroupLogTable.update({ GroupLogTable.id inList lines }) {
            it[chatId] = to
            it[messageId] = null
            it[replyToMessageId] = null
        }
    }
}
