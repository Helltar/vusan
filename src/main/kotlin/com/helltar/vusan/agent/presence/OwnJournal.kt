package com.helltar.vusan.agent.presence

import com.helltar.vusan.agent.neutralizePromptBlocks
import com.helltar.vusan.infra.Db.dbRead
import com.helltar.vusan.infra.Db.dbTransaction
import com.helltar.vusan.infra.tables.OwnJournalTable
import com.helltar.vusan.request.ChatRef
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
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

    /** The newest [limit] entries of [chat], oldest first. */
    suspend fun recent(chat: ChatRef, limit: Int = SHOWN_ENTRIES): List<JournalEntry> = dbRead {
        OwnJournalTable
            .selectAll()
            .where { OwnJournalTable.chatId eq chat.id }
            .orderBy(OwnJournalTable.writtenAt to SortOrder.DESC, OwnJournalTable.id to SortOrder.DESC)
            .limit(limit)
            .map { JournalEntry(it[OwnJournalTable.writtenAt], it[OwnJournalTable.content]) }
            .reversed()
    }

    /** The text of a `<journal>` block for [chat], or `null` while nothing is written. */
    suspend fun blockFor(chat: ChatRef): String? =
        recent(chat).takeIf { it.isNotEmpty() }?.let { renderJournal(it, zone) }

    companion object {
        /** An entry is a few sentences; a longer one is refused, not cut. */
        const val MAX_ENTRY_CHARS = 800

        // every look and every group turn carries the block, so it is the last few entries and no more
        const val SHOWN_ENTRIES = 3
    }
}

private val WRITTEN_AT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

// an entry may retell what it read on a page or in the chat, so it is defused like any quoted text
internal fun renderJournal(entries: List<JournalEntry>, zone: ZoneId): String =
    entries.joinToString("\n\n") {
        "${WRITTEN_AT.format(ZonedDateTime.ofInstant(it.writtenAt, zone))}: ${it.content.neutralizePromptBlocks()}"
    }
