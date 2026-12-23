package com.helltar.vusan.presence

import com.helltar.vusan.infra.Db.dbRead
import com.helltar.vusan.infra.Db.dbTransaction
import com.helltar.vusan.infra.tables.ChatDiaryLookBackTable
import com.helltar.vusan.infra.tables.ChatDiaryTable
import com.helltar.vusan.infra.tables.GroupLogTable
import com.helltar.vusan.request.ChatRef
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.upsert
import java.time.Instant
import java.time.LocalDate

/** What the bot wrote about one day of one group. */
data class DiaryEntry(val day: LocalDate, val content: String)

/** How long a span a look-back covers. */
enum class DiaryPeriod {
    /** Monday to Sunday. */
    WEEK,
    MONTH,
}

/** One closed week or month, named by its period and first local day. */
data class DiarySpan(val period: DiaryPeriod, val firstDay: LocalDate) {

    val lastDay: LocalDate
        get() =
            when (period) {
                DiaryPeriod.WEEK -> firstDay.plusDays(6)
                DiaryPeriod.MONTH -> firstDay.plusMonths(1).minusDays(1)
            }
}

/** What the bot wrote looking back over one week or month of a group, from its daily entries. */
data class DiaryLookBack(val span: DiarySpan, val content: String)

/**
 * The bot's diary: one entry per chat per closed local day, one look-back per closed week and month. Dropped
 * with the chat's transcript by [com.helltar.vusan.grouplog.GroupLogRepository.clear], since it was
 * written from it.
 */
class DiaryRepository {

    suspend fun has(chat: ChatRef, day: LocalDate): Boolean = dbRead {
        ChatDiaryTable
            .select(ChatDiaryTable.day)
            .where { inChat(chat) and (ChatDiaryTable.day eq day.toString()) }
            .any()
    }

    /** The entries from [since] on, oldest first. */
    suspend fun since(chat: ChatRef, since: LocalDate): List<DiaryEntry> = dbRead {
        ChatDiaryTable
            .selectAll()
            // `yyyy-MM-dd` sorts as the dates do, so a text column compares correctly
            .where { inChat(chat) and (ChatDiaryTable.day greaterEq since.toString()) }
            .orderBy(ChatDiaryTable.day to SortOrder.ASC)
            .map { DiaryEntry(LocalDate.parse(it[ChatDiaryTable.day]), it[ChatDiaryTable.content]) }
    }

    /** The entries from [from] to [to] inclusive, oldest first. */
    suspend fun between(chat: ChatRef, from: LocalDate, to: LocalDate): List<DiaryEntry> = dbRead {
        ChatDiaryTable
            .selectAll()
            .where {
                inChat(chat) and (ChatDiaryTable.day greaterEq from.toString()) and (ChatDiaryTable.day lessEq to.toString())
            }
            .orderBy(ChatDiaryTable.day to SortOrder.ASC)
            .map { DiaryEntry(LocalDate.parse(it[ChatDiaryTable.day]), it[ChatDiaryTable.content]) }
    }

    /** The day of [chat]'s oldest entry, or `null` when it has none. */
    suspend fun firstDay(chat: ChatRef): LocalDate? = dbRead {
        ChatDiaryTable
            .select(ChatDiaryTable.day)
            .where { inChat(chat) }
            .orderBy(ChatDiaryTable.day to SortOrder.ASC)
            .limit(1)
            .map { LocalDate.parse(it[ChatDiaryTable.day]) }
            .firstOrNull()
    }

    /** The chats with an entry from [from] to [to] inclusive. */
    suspend fun chatsWithEntries(from: LocalDate, to: LocalDate): List<ChatRef> = dbRead {
        ChatDiaryTable
            .select(ChatDiaryTable.chatId)
            .where { (ChatDiaryTable.day greaterEq from.toString()) and (ChatDiaryTable.day lessEq to.toString()) }
            .withDistinct()
            .map { ChatRef(it[ChatDiaryTable.chatId]) }
    }

    /**
     * Stores [entry]; with [writtenFrom], only while the log still holds a message of that time, and answers
     * whether it did. Writing takes a model call, and a chat forgotten meanwhile must not come back as its diary.
     */
    suspend fun store(chat: ChatRef, entry: DiaryEntry, writtenFrom: ClosedRange<Instant>? = null): Boolean {
        require(entry.content.isNotBlank()) { "A diary entry must not be blank" }

        return dbTransaction {
            if (writtenFrom != null && !isLogged(chat, writtenFrom)) return@dbTransaction false

            ChatDiaryTable.upsert(
                onUpdate = { it[ChatDiaryTable.content] = entry.content },
            ) {
                it[chatId] = chat.id
                it[day] = entry.day.toString()
                it[content] = entry.content
            }

            true
        }
    }

    private fun isLogged(chat: ChatRef, period: ClosedRange<Instant>): Boolean =
        GroupLogTable
            .select(GroupLogTable.id)
            .where {
                (GroupLogTable.chatId eq chat.id) and
                        (GroupLogTable.sentAt greaterEq period.start) and
                        (GroupLogTable.sentAt lessEq period.endInclusive)
            }
            .limit(1)
            .any()

    suspend fun hasLookBack(chat: ChatRef, span: DiarySpan): Boolean = dbRead {
        ChatDiaryLookBackTable
            .select(ChatDiaryLookBackTable.firstDay)
            .where { lookBacksInChat(chat, span.period) and (ChatDiaryLookBackTable.firstDay eq span.firstDay.toString()) }
            .any()
    }

    /** The newest look-back over a [period] starting before [before]. */
    suspend fun latestLookBack(chat: ChatRef, period: DiaryPeriod, before: LocalDate): DiaryLookBack? = dbRead {
        ChatDiaryLookBackTable
            .selectAll()
            .where { lookBacksInChat(chat, period) and (ChatDiaryLookBackTable.firstDay less before.toString()) }
            .orderBy(ChatDiaryLookBackTable.firstDay to SortOrder.DESC)
            .limit(1)
            .map {
                DiaryLookBack(
                    DiarySpan(period, LocalDate.parse(it[ChatDiaryLookBackTable.firstDay])),
                    it[ChatDiaryLookBackTable.content],
                )
            }
            .firstOrNull()
    }

    /** The look-backs of either period whose span reaches into [from]..[to], oldest first. */
    suspend fun lookBacksBetween(chat: ChatRef, from: LocalDate, to: LocalDate): List<DiaryLookBack> = dbRead {
        ChatDiaryLookBackTable
            .selectAll()
            .where {
                // no span exceeds a month, so one starting earlier cannot reach [from]
                (ChatDiaryLookBackTable.chatId eq chat.id) and
                        (ChatDiaryLookBackTable.firstDay greaterEq from.minusMonths(1).toString()) and
                        (ChatDiaryLookBackTable.firstDay lessEq to.toString())
            }
            .orderBy(ChatDiaryLookBackTable.firstDay to SortOrder.ASC)
            .map {
                DiaryLookBack(
                    DiarySpan(
                        DiaryPeriod.valueOf(it[ChatDiaryLookBackTable.period].uppercase()),
                        LocalDate.parse(it[ChatDiaryLookBackTable.firstDay]),
                    ),
                    it[ChatDiaryLookBackTable.content],
                )
            }
            .filter { it.span.lastDay >= from }
    }

    /** Stores [lookBack] while the entries it was written from are still there, and answers whether it did. */
    suspend fun storeLookBack(chat: ChatRef, lookBack: DiaryLookBack): Boolean {
        require(lookBack.content.isNotBlank()) { "A diary look-back must not be blank" }

        return dbTransaction {
            val hasEntries =
                ChatDiaryTable
                    .select(ChatDiaryTable.day)
                    .where {
                        inChat(chat) and
                                (ChatDiaryTable.day greaterEq lookBack.span.firstDay.toString()) and
                                (ChatDiaryTable.day lessEq lookBack.span.lastDay.toString())
                    }
                    .limit(1)
                    .any()

            if (!hasEntries) return@dbTransaction false

            ChatDiaryLookBackTable.upsert(
                onUpdate = { it[ChatDiaryLookBackTable.content] = lookBack.content },
            ) {
                it[chatId] = chat.id
                it[period] = lookBack.span.period.name.lowercase()
                it[firstDay] = lookBack.span.firstDay.toString()
                it[content] = lookBack.content
            }

            true
        }
    }
}

private fun lookBacksInChat(chat: ChatRef, period: DiaryPeriod): Op<Boolean> =
    (ChatDiaryLookBackTable.chatId eq chat.id) and
            (ChatDiaryLookBackTable.period eq period.name.lowercase())

private fun inChat(chat: ChatRef): Op<Boolean> =
    ChatDiaryTable.chatId eq chat.id
