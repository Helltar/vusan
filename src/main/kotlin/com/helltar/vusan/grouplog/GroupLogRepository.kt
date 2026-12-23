package com.helltar.vusan.grouplog

import com.helltar.vusan.common.limitTo
import com.helltar.vusan.infra.Db.dbRead
import com.helltar.vusan.infra.Db.dbTransaction
import com.helltar.vusan.infra.tables.ChatDiaryLookBackTable
import com.helltar.vusan.infra.tables.ChatDiaryTable
import com.helltar.vusan.infra.tables.GroupLogTable
import com.helltar.vusan.request.ChatRef
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.core.min
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.time.Instant
import java.time.ZoneId

/**
 * The running transcript of a group chat: every message, not only those addressed to the bot. Unlike
 * [com.helltar.vusan.conversation], which is keyed by user **and** chat and holds only turns the bot
 * took part in. Kept without a time or size limit; nothing here deletes a row but [clear].
 */
class GroupLogRepository(
    /**
     * The zone a transcript day is cut on; diary entries are keyed by day, so every reader takes it from
     * here.
     */
    val zone: ZoneId = ZoneId.systemDefault(),
) {

    suspend fun record(entry: GroupLogEntry) {
        // exposed rejects an over-long value instead of truncating, and every field comes from outside, so
        // the fit is enforced at the one writer.
        dbTransaction {
            GroupLogTable.insertIgnore {
                it[chatId] = entry.chat.id
                it[messageId] = entry.messageId
                it[senderId] = entry.senderId
                it[senderUsername] = entry.senderUsername.fitColumn(USERNAME_COLUMN_CHARS)
                it[senderName] = entry.senderName.fitColumn(NAME_COLUMN_CHARS)
                it[kind] = entry.kind.limitTo(KIND_COLUMN_CHARS)
                it[text] = entry.text
                it[descriptor] = entry.descriptor.fitColumn(DESCRIPTOR_COLUMN_CHARS)
                it[forwardFrom] = entry.forwardFrom.fitColumn(FORWARD_COLUMN_CHARS)
                it[replyToMessageId] = entry.replyToMessageId
                it[sentAt] = entry.sentAt
                it[threadId] = entry.threadId
                it[media] = entry.media
                it[unprompted] = entry.unprompted
            }
        }
    }

    /**
     * Applies an edit to a message already in the transcript, changing only what telegram lets an edit
     * change. The text before the first edit that changed it is kept beside the new one, so the words are
     * still found. A message the log never saw is not inserted: its surroundings are missing too, and one
     * backfilled row would read as if nothing else was said.
     */
    suspend fun recordEdit(entry: GroupLogEntry): Boolean {
        val editedMessageId = entry.messageId ?: return false

        return dbTransaction {
            val stored =
                GroupLogTable
                    .select(GroupLogTable.text, GroupLogTable.originalText, GroupLogTable.media)
                    .where { inChat(entry.chat) and (GroupLogTable.messageId eq editedMessageId) }
                    .firstOrNull() ?: return@dbTransaction false

            val original = stored[GroupLogTable.originalText] ?: stored[GroupLogTable.text]?.takeIf { it != entry.text }

            GroupLogTable.update({
                inChat(entry.chat) and (GroupLogTable.messageId eq editedMessageId)
            }) {
                it[kind] = entry.kind.limitTo(KIND_COLUMN_CHARS)
                it[text] = entry.text
                it[descriptor] = entry.descriptor.fitColumn(DESCRIPTOR_COLUMN_CHARS)
                it[originalText] = original

                // an edit may swap the file; one that only changes the words carries the same file again, and what
                // was read from it stays
                if (entry.media != null && entry.media != stored[GroupLogTable.media]) {
                    it[media] = entry.media
                    it[mediaReading] = null
                }
            } > 0
        }
    }

    /** How many rows [filter] covers, or only those past [beyond] in its direction; exact whatever a page shows. */
    suspend fun count(filter: LogFilter, beyond: LogCursor? = null): Long = dbRead {
        val bound = beyond?.let { boundOf(it, filter.chat) ?: return@dbRead 0L }

        GroupLogTable
            .select(GroupLogTable.id)
            .where { bound?.let { filterCondition(filter) and it } ?: filterCondition(filter) }
            .count()
    }

    /**
     * Up to [limit] rows of [filter], oldest first in the result. Without a [cursor] they are taken from the
     * newest end, or with [fromOldest] from the oldest; with one, from right past it in its direction.
     */
    suspend fun page(
        filter: LogFilter,
        limit: Int,
        cursor: LogCursor? = null,
        fromOldest: Boolean = false,
    ): List<GroupLogEntry> = dbRead {
        val ascending = cursor?.newer ?: fromOldest
        val bound = cursor?.let { boundOf(it, filter.chat) ?: return@dbRead emptyList() }
        val order = if (ascending) SortOrder.ASC else SortOrder.DESC

        val rows =
            GroupLogTable
                .selectAll()
                .where { bound?.let { filterCondition(filter) and it } ?: filterCondition(filter) }
                .orderBy(GroupLogTable.sentAt to order, GroupLogTable.id to order)
                .limit(limit)
                .map { it.toEntry() }

        if (ascending) rows else rows.reversed()
    }

    /**
     * Keeps [reading] — what a tool read out of the file of message [messageId] — beside it, replacing an
     * earlier one. Whole: it is a transcript or a description, and the next search should find all of it.
     */
    suspend fun keepReading(chat: ChatRef, messageId: Int, reading: String) {
        dbTransaction {
            GroupLogTable.update({ inChat(chat) and (GroupLogTable.messageId eq messageId) }) {
                it[mediaReading] = reading
            }
        }
    }

    /** The row of [chat] that recorded message [messageId], if the log has it. */
    suspend fun findMessage(chat: ChatRef, messageId: Int): GroupLogEntry? = dbRead {
        GroupLogTable
            .selectAll()
            .where { inChat(chat) and (GroupLogTable.messageId eq messageId) }
            .firstOrNull()
            ?.toEntry()
    }

    /**
     * Up to [before] rows of [anchor]'s chat ahead of it, the anchor, and up to [after] rows behind it, in
     * order. Whatever the window or author, these are the rows a person would have seen around it.
     */
    suspend fun around(anchor: GroupLogEntry, before: Int, after: Int): List<GroupLogEntry> {
        val logId = requireNotNull(anchor.logId) { "only a row read from the log has neighbors" }
        val chat = LogFilter.wholeChat(anchor.chat)

        val earlier = if (before > 0) page(chat, before, LogCursor(logId, newer = false)) else emptyList()
        val later = if (after > 0) page(chat, after, LogCursor(logId, newer = true)) else emptyList()

        return earlier + anchor + later
    }

    /**
     * The current name of each forum topic in [threadIds] that the log saw open or renamed. A topic opened
     * before the bot joined has no name here.
     */
    suspend fun topicNames(chat: ChatRef, threadIds: Set<Int>): Map<Int, String> {
        if (threadIds.isEmpty()) return emptyMap()

        return dbRead {
            GroupLogTable
                .select(GroupLogTable.threadId, GroupLogTable.text)
                .where {
                    inChat(chat) and
                            (GroupLogTable.threadId inList threadIds) and
                            (GroupLogTable.kind inList listOf(GroupLogEntry.TOPIC_CREATED_KIND, GroupLogEntry.TOPIC_RENAMED_KIND))
                }
                .orderBy(GroupLogTable.sentAt to SortOrder.ASC, GroupLogTable.id to SortOrder.ASC)
                .mapNotNull { row -> row[GroupLogTable.threadId]?.let { id -> row[GroupLogTable.text]?.let { id to it } } }
                .toMap()
        }
    }

    // a cursor names a row, and ties on the send time fall back to the row number, the same order a page
    // walks. a row that is gone, or another chat's, leaves nothing to continue from: the model writes the
    // cursor back, and one chat's row must not even lend its time to another's read.
    private fun boundOf(cursor: LogCursor, chat: ChatRef): Op<Boolean>? {
        val at =
            GroupLogTable
                .select(GroupLogTable.sentAt)
                .where { (GroupLogTable.id eq cursor.logId) and inChat(chat) }
                .firstOrNull()
                ?.get(GroupLogTable.sentAt) ?: return null

        return if (cursor.newer) {
            (GroupLogTable.sentAt greater at) or ((GroupLogTable.sentAt eq at) and (GroupLogTable.id greater cursor.logId))
        } else {
            (GroupLogTable.sentAt less at) or ((GroupLogTable.sentAt eq at) and (GroupLogTable.id less cursor.logId))
        }
    }

    /**
     * The tail of the conversation for `<recent_chat>`. [excludeMessageId] drops the message that triggered
     * the turn, which the model already sees as the request.
     */
    suspend fun recent(
        chat: ChatRef,
        limit: Int,
        since: Instant,
        excludeMessageId: Int? = null,
    ): List<GroupLogEntry> = dbRead {
        GroupLogTable
            .selectAll()
            .where {
                var condition = inChat(chat) and (GroupLogTable.sentAt greaterEq since)

                excludeMessageId?.let {
                    // the bot's rows have no message id, and `!=` against null is null in SQL: without the
                    // null arm every bot reply would be excluded too.
                    condition = condition and ((GroupLogTable.messageId neq it) or GroupLogTable.messageId.isNull())
                }

                condition
            }
            .orderBy(GroupLogTable.sentAt to SortOrder.DESC, GroupLogTable.id to SortOrder.DESC)
            .limit(limit)
            .map { it.toEntry() }
            .reversed()
    }

    /** The newest [limit] lines the bot wrote into [chat] on its own since [since], oldest first; stickers have no words. */
    suspend fun unpromptedLines(chat: ChatRef, since: Instant, limit: Int): List<GroupLogEntry> = dbRead {
        GroupLogTable
            .selectAll()
            .where {
                inChat(chat) and
                        (GroupLogTable.sentAt greaterEq since) and
                        (GroupLogTable.unprompted eq true) and
                        GroupLogTable.text.isNotNull()
            }
            .orderBy(GroupLogTable.sentAt to SortOrder.DESC, GroupLogTable.id to SortOrder.DESC)
            .limit(limit)
            .map { it.toEntry() }
            .reversed()
    }

    /** When the oldest message kept of [chat] was sent. */
    suspend fun firstMessageAt(chat: ChatRef): Instant? = dbRead {
        val first = GroupLogTable.sentAt.min()

        GroupLogTable.select(first).where { inChat(chat) }.firstOrNull()?.get(first)
    }

    /** The chats people wrote in between [from] and [to]; the bot's own lines do not count. */
    suspend fun activeChats(from: Instant, to: Instant): List<ChatRef> = dbRead {
        GroupLogTable
            .select(GroupLogTable.chatId)
            .where {
                (GroupLogTable.sentAt greaterEq from) and
                        (GroupLogTable.sentAt lessEq to) and
                        (GroupLogTable.kind neq GroupLogEntry.BOT_KIND)
            }
            .withDistinct()
            .map { ChatRef(it[GroupLogTable.chatId]) }
    }

    /**
     * Who wrote in [chat] since [since], how much and when last. Senders without an id of their own (an
     * anonymous admin, a linked channel) are left out, as they are not one person.
     */
    suspend fun authorActivity(chat: ChatRef, since: Instant): List<AuthorActivity> = dbRead {
        val messages = GroupLogTable.id.count()
        val lastSeenAt = GroupLogTable.sentAt.max()
        val username = GroupLogTable.senderUsername.max()
        val name = GroupLogTable.senderName.max()

        GroupLogTable
            .select(GroupLogTable.senderId, messages, lastSeenAt, username, name)
            .where {
                inChat(chat) and
                        (GroupLogTable.sentAt greaterEq since) and
                        (GroupLogTable.kind neq GroupLogEntry.BOT_KIND) and
                        GroupLogTable.senderId.isNotNull()
            }
            .groupBy(GroupLogTable.senderId)
            .mapNotNull { row ->
                AuthorActivity(
                    senderId = row[GroupLogTable.senderId] ?: return@mapNotNull null,
                    name = row[username] ?: row[name] ?: return@mapNotNull null,
                    messages = row[messages],
                    lastSeenAt = row[lastSeenAt] ?: return@mapNotNull null,
                )
            }
    }

    /**
     * Every chat with a record: its messages, when they run from and to, and the days its diary covers. A chat
     * whose messages went under the retention there once was can have a diary and no messages.
     */
    suspend fun recordedChats(): List<RecordedChat> = dbRead {
        val messages = GroupLogTable.id.count()
        val first = GroupLogTable.sentAt.min()
        val last = GroupLogTable.sentAt.max()
        val days = ChatDiaryTable.day.count()

        val logged =
            GroupLogTable
                .select(GroupLogTable.chatId, messages, first, last)
                .groupBy(GroupLogTable.chatId)
                .associate { ChatRef(it[GroupLogTable.chatId]) to Triple(it[messages], it[first], it[last]) }

        val diaries =
            ChatDiaryTable
                .select(ChatDiaryTable.chatId, days)
                .groupBy(ChatDiaryTable.chatId)
                .associate { ChatRef(it[ChatDiaryTable.chatId]) to it[days] }

        (logged.keys + diaries.keys).map { chat ->
            val log = logged[chat]

            RecordedChat(chat, log?.first ?: 0L, log?.second, log?.third, diaries[chat] ?: 0L)
        }
    }

    /**
     * Drops everything recorded for [chat]: the transcript, with what the search index and the readings of its
     * files held, and the diary written from it. The index is merged after, so the words it held do not linger
     * in its older segments.
     */
    suspend fun clear(chat: ChatRef): ClearedLog = dbTransaction {
        val entries =
            ChatDiaryTable.deleteWhere { ChatDiaryTable.chatId eq chat.id }

        val lookBacks =
            ChatDiaryLookBackTable.deleteWhere { ChatDiaryLookBackTable.chatId eq chat.id }

        val messages = GroupLogTable.deleteWhere { inChat(chat) }

        exec("INSERT INTO group_log_fts (group_log_fts) VALUES ('optimize')")

        ClearedLog(messages, entries + lookBacks)
    }
}

// mirror the varchar widths in GroupLogTable.
private const val USERNAME_COLUMN_CHARS = 64
private const val NAME_COLUMN_CHARS = 200
private const val KIND_COLUMN_CHARS = 24
private const val DESCRIPTOR_COLUMN_CHARS = 200
private const val FORWARD_COLUMN_CHARS = 128

private fun String?.fitColumn(maxChars: Int): String? = this?.limitTo(maxChars)

private fun inChat(chat: ChatRef): Op<Boolean> =
    GroupLogTable.chatId eq chat.id

private fun filterCondition(filter: LogFilter): Op<Boolean> {
    val window =
        inChat(filter.chat) and
                (GroupLogTable.sentAt greaterEq filter.from) and
                (GroupLogTable.sentAt lessEq filter.to)

    var condition = window

    filter.author?.let { condition = condition and authorCondition(it, window) }
    filter.match?.let { condition = condition and FullTextMatch(it) }

    return condition
}

// `group_log.id IN (rows the index matches)`: the index knows nothing of chats or windows, and the rest of the
// condition narrows its answer. the query is bound, never spliced in.
private class FullTextMatch(private val query: String) : Op<Boolean>() {

    override fun toQueryBuilder(queryBuilder: QueryBuilder) {
        queryBuilder {
            append(GroupLogTable.id)
            append(" IN (SELECT rowid FROM group_log_fts WHERE group_log_fts MATCH ")
            registerArgument(TextColumnType(), query)
            append(")")
        }
    }
}

// the model passes whatever the user called the person: a username matches exactly (with or without `@`), a
// display name by substring, so "olena" finds "Olena Petrenko". names are compared here rather than in SQL,
// since sqlite's `lower` and `like` fold ASCII alone and would miss a cyrillic name even as it is written; the
// window's distinct names are few
private fun authorCondition(author: String, window: Op<Boolean>): Op<Boolean> {
    val needle = author.trim().removePrefix("@").lowercase()

    val names =
        GroupLogTable
            .select(GroupLogTable.senderName)
            .where { window and GroupLogTable.senderName.isNotNull() }
            .withDistinct()
            .mapNotNull { it[GroupLogTable.senderName] }
            .filter { needle in it.lowercase() }

    return (GroupLogTable.senderUsername.lowerCase() eq needle) or (GroupLogTable.senderName inList names)
}

private fun ResultRow.toEntry(): GroupLogEntry =
    GroupLogEntry(
        chat = ChatRef(this[GroupLogTable.chatId]),
        messageId = this[GroupLogTable.messageId],
        kind = this[GroupLogTable.kind],
        sentAt = this[GroupLogTable.sentAt],
        senderId = this[GroupLogTable.senderId],
        senderUsername = this[GroupLogTable.senderUsername],
        senderName = this[GroupLogTable.senderName],
        text = this[GroupLogTable.text],
        descriptor = this[GroupLogTable.descriptor],
        forwardFrom = this[GroupLogTable.forwardFrom],
        replyToMessageId = this[GroupLogTable.replyToMessageId],
        threadId = this[GroupLogTable.threadId],
        media = this[GroupLogTable.media],
        unprompted = this[GroupLogTable.unprompted],
        originalText = this[GroupLogTable.originalText],
        mediaReading = this[GroupLogTable.mediaReading],
        logId = this[GroupLogTable.id].value,
    )

/** A chat with a record, as [GroupLogRepository.recordedChats] lists it. */
data class RecordedChat(
    val chat: ChatRef,
    val messages: Long,
    val firstAt: Instant?,
    val lastAt: Instant?,
    val diaryDays: Long,
)

/** What [GroupLogRepository.clear] removed: transcript rows, and diary entries with look-backs. */
data class ClearedLog(val messages: Int, val diaryEntries: Int)
