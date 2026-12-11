package com.helltar.vusan.agent.presence

import com.helltar.vusan.agent.neutralizePromptBlocks
import com.helltar.vusan.infra.Db.dbRead
import com.helltar.vusan.infra.Db.dbTransaction
import com.helltar.vusan.infra.tables.OwnJournalTable
import com.helltar.vusan.request.ChatRef
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll

/** What the bot wrote down for itself after one turn of its own. */
data class JournalEntry(val writtenAt: Instant, val content: String)

/**
 * The bot's own journal, one per chat: what it did on its own there and what it made of it, in its own words.
 * A turn of its own writes an entry, and the last few are shown to its looks and its turns in that chat, so a
 * thread it picked up yesterday is still there today. Kept per chat like everything else of the bot's own.
 */
class OwnJournal(
    private val zone: ZoneId,
    private val clock: () -> Instant = Instant::now,
) {

    suspend fun write(chat: ChatRef, content: String) {
        dbTransaction {
            OwnJournalTable.insert {
                it[chatId] = chat.id
                it[writtenAt] = clock()
                it[OwnJournalTable.content] = content
            }
        }
    }

    /**
     * The newest [limit] entries of [chat] that are not past [SHOWN_FOR], oldest first. An entry is written by
     * a turn that read pages and the chat, so it may carry what one of them planted; it is shown defused, and
     * it stops being shown on its own instead of waiting for newer entries to push it out.
     */
    suspend fun recent(chat: ChatRef, limit: Int = SHOWN_ENTRIES): List<JournalEntry> = dbRead {
        OwnJournalTable
            .selectAll()
            .where { (OwnJournalTable.chatId eq chat.id) and (OwnJournalTable.writtenAt greaterEq clock().minus(SHOWN_FOR)) }
            .orderBy(OwnJournalTable.writtenAt to SortOrder.DESC, OwnJournalTable.id to SortOrder.DESC)
            .limit(limit)
            .map { JournalEntry(it[OwnJournalTable.writtenAt], it[OwnJournalTable.content]) }
            .reversed()
    }

    /** Every entry of [chat] written from [from] until [until], oldest first, however old. */
    suspend fun between(chat: ChatRef, from: Instant, until: Instant): List<JournalEntry> = dbRead {
        OwnJournalTable
            .selectAll()
            .where {
                (OwnJournalTable.chatId eq chat.id) and (OwnJournalTable.writtenAt greaterEq from) and (OwnJournalTable.writtenAt less until)
            }
            .orderBy(OwnJournalTable.writtenAt to SortOrder.ASC, OwnJournalTable.id to SortOrder.ASC)
            .map { JournalEntry(it[OwnJournalTable.writtenAt], it[OwnJournalTable.content]) }
    }

    /** When the first entry of [chat] was written, or `null` while there is none. */
    suspend fun firstWrittenAt(chat: ChatRef): Instant? = dbRead {
        OwnJournalTable
            .select(OwnJournalTable.writtenAt)
            .where { OwnJournalTable.chatId eq chat.id }
            .orderBy(OwnJournalTable.writtenAt to SortOrder.ASC)
            .limit(1)
            .firstOrNull()
            ?.get(OwnJournalTable.writtenAt)
    }

    /** The text of a `<journal>` block for [chat], or `null` while nothing is written. */
    suspend fun blockFor(chat: ChatRef): String? =
        recent(chat).takeIf { it.isNotEmpty() }?.let { renderJournal(it, zone) }

    companion object {
        /** An entry is a paragraph or two; a longer one is refused, not cut. */
        const val MAX_ENTRY_CHARS = 1_500

        // every look and every group turn carries the block, so it is the last few entries and no more
        const val SHOWN_ENTRIES = 3

        val SHOWN_FOR: Duration = Duration.ofDays(7)
    }
}

private val WRITTEN_AT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

// an entry may retell what it read on a page or in the chat, so it is defused like any quoted text
internal fun renderJournal(entries: List<JournalEntry>, zone: ZoneId): String =
    entries.joinToString("\n\n") {
        "${WRITTEN_AT.format(ZonedDateTime.ofInstant(it.writtenAt, zone))}: ${it.content.neutralizePromptBlocks()}"
    }
