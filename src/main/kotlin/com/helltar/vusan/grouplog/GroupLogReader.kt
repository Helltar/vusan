package com.helltar.vusan.grouplog

import com.helltar.vusan.common.neutralizePromptBlocks
import com.helltar.vusan.common.rethrowIfCancellation
import com.helltar.vusan.request.ChatRef
import io.github.oshai.kotlinlogging.KotlinLogging
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * Answers "what happened in this chat" under a fixed character budget, for any stretch of the log, which is
 * kept for good.
 *
 * A window that fits is quoted verbatim. One that does not and covers more than one local day is given day by
 * day: each **closed** day as the diary entry already written about it, today verbatim. Nothing is generated
 * for the read, so it costs no model call. Anything else that does not fit is quoted a page at a time, each
 * page naming the cursor that continues it.
 *
 * A search never takes the diary path: an entry keeps what a day was about and drops exactly the one message
 * that named something. Every line a tool reads carries its message number, so the model can point at it.
 */
class GroupLogReader(
    private val repository: GroupLogRepository,
    private val diary: RememberedDays?,
    private val budgetChars: Int,
    private val zone: ZoneId = repository.zone,
) {

    private val rowLimit = (budgetChars / MIN_LINE_COST).coerceIn(1, MAX_ROWS)

    /**
     * The messages of [filter], or the page of them [cursor] continues. A window reaching today is paged from
     * its newest end back, an earlier one from its start forward, the way each is usually asked about.
     */
    suspend fun read(filter: LogFilter, cursor: LogCursor? = null, now: Instant = Instant.now()): String {
        val total = repository.count(filter)

        if (total == 0L) return emptyResult(filter)

        val forward = cursor?.newer ?: (LocalDate.ofInstant(filter.to, zone) < LocalDate.ofInstant(now, zone))
        val entries = repository.page(filter, rowLimit, cursor, fromOldest = forward)
        val rendered = renderGroupLog(entries, zone, LOG_LINE_CHARS, budgetChars, keepOldest = forward, detailFor(filter.chat, entries))

        if (cursor == null && rendered.includedCount.toLong() >= total) {
            return header(filter, total) + "\n\n" + block("transcript", rendered.text)
        }

        // a diary entry is about the whole chat, so it cannot answer "what did this person say", and it opens a
        // read rather than following a page of it
        val chatDiary = diary?.takeIf { filter.author == null && cursor == null }

        if (chatDiary != null && spansDays(filter)) return rememberedResult(filter, now, chatDiary)

        return pagedResult(filter, total, rendered, now, chatDiary)
    }

    /**
     * The messages of [filter] matching its full-text query, each with the lines around it, newest first
     * when they do not all fit; [cursor] continues to older or newer matches.
     */
    suspend fun search(filter: LogFilter, cursor: LogCursor? = null): String {
        val query = requireNotNull(filter.match) { "a search needs a query" }
        val total = repository.count(filter)

        if (total == 0L) return emptyResult(filter)

        val forward = cursor?.newer ?: false
        // each match brings its neighbors, so fewer of them fill the budget than of plain lines
        val matches = repository.page(filter, rowLimit / (1 + CONTEXT_BEFORE + CONTEXT_AFTER), cursor, fromOldest = forward)

        val lines =
            matches
                .flatMap { repository.around(it, before = CONTEXT_BEFORE, after = CONTEXT_AFTER) }
                .distinctBy { it.logId }
                .sortedWith(compareBy({ it.sentAt }, { it.logId }))

        val marked = matches.mapNotNullTo(mutableSetOf()) { it.logId }
        val detail = LineDetail(topicsOf(filter.chat, lines), marked)
        val rendered = renderGroupLog(lines, zone, LOG_LINE_CHARS, budgetChars, keepOldest = forward, detail)
        val shown = rendered.included.filter { it.logId in marked }

        return buildString {
            append(header(filter, total))
            appendLine()
            append("Lines starting with `*` are the matches; the rest are the messages around them. Query: `$query`.")

            if (shown.size < total) {
                appendLine()
                append("Shown are ${shown.size} of the matches. ")
                append(continuations(filter, shown))
            }

            appendLine()
            appendLine()
            append(block("transcript", rendered.text))
        }
    }

    /** Message [messageId] of [chat] with the messages before and after it, whoever wrote them. */
    suspend fun around(chat: ChatRef, messageId: Int): String {
        val anchor =
            repository.findMessage(chat, messageId)
                ?: return "Message $messageId is not in this group's log: it may be the bot's own, or older than the log."

        val lines = repository.around(anchor, before = AROUND_BEFORE, after = AROUND_AFTER)
        val detail = LineDetail(topicsOf(chat, lines), setOfNotNull(anchor.logId))
        val rendered = renderGroupLog(lines, zone, LOG_LINE_CHARS, budgetChars, detail = detail)

        return buildString {
            append("Message $messageId in this group's log, with the messages before and after it; its line starts with `*`.")
            appendLine()
            appendLine()
            append(block("transcript", rendered.text))
        }
    }

    private suspend fun detailFor(chat: ChatRef, entries: List<GroupLogEntry>): LineDetail =
        LineDetail(topicsOf(chat, entries))

    private suspend fun topicsOf(chat: ChatRef, entries: List<GroupLogEntry>): Map<Int, String> =
        repository.topicNames(chat, entries.mapNotNullTo(mutableSetOf()) { it.threadId })

    private fun spansDays(filter: LogFilter): Boolean =
        LocalDate.ofInstant(filter.from, zone) < LocalDate.ofInstant(filter.to, zone)

    private suspend fun pagedResult(filter: LogFilter, total: Long, rendered: RenderedGroupLog, now: Instant, chatDiary: RememberedDays?): String {
        val day = LocalDate.ofInstant(filter.from, zone)
        val closedDay = !spansDays(filter) && day < LocalDate.ofInstant(now, zone)

        // the gist first, for a past day too long to quote: the pages then give its exact words
        val remembered = chatDiary?.takeIf { closedDay }?.let { diaryBetween(filter.chat, it, day, day)[day] }

        return buildString {
            append(header(filter, total))
            appendLine()
            append("Too much to quote at once: shown are ${rendered.includedCount} messages. ")
            append(continuations(filter, rendered.included))
            append(" $COUNT_FROM_HEADER")

            remembered?.let {
                appendLine()
                appendLine()
                append(block("day date=\"$day\"", it.neutralizePromptBlocks(), closingTag = "day"))
                appendLine()
                append("That is your diary entry about the day: how you remembered it, not what was said.")
            }

            appendLine()
            appendLine()
            append(block("transcript", rendered.text))
        }
    }

    // exact counts on both sides of what was shown, and the cursor for each side that has any
    private suspend fun continuations(filter: LogFilter, shown: List<GroupLogEntry>): String {
        val first = shown.firstOrNull()?.logId ?: return ""
        val last = shown.last().logId ?: return ""

        val earlier = LogCursor(first, newer = false)
        val later = LogCursor(last, newer = true)
        val earlierCount = repository.count(filter, earlier)
        val laterCount = repository.count(filter, later)

        return listOfNotNull(
            "$earlierCount earlier: call again with `page` = `${earlier.token}`.".takeIf { earlierCount > 0 },
            "$laterCount later: call again with `page` = `${later.token}`.".takeIf { laterCount > 0 },
        ).joinToString(" ")
    }

    private suspend fun rememberedResult(filter: LogFilter, now: Instant, diary: RememberedDays): String {
        val today = LocalDate.ofInstant(now, zone)

        // snapping to a day boundary makes every past day whole, so each is told by its entry rather than an
        // entry plus a stray part of its transcript.
        val firstDay = LocalDate.ofInstant(filter.from, zone)
        val lastDay = LocalDate.ofInstant(filter.to, zone)
        val snapped = filter.copy(from = firstDay.startOfDay())
        val lastClosedDay = minOf(lastDay, today.minusDays(1))

        // snapping widened the window, so a count over the caller's narrower one would contradict this
        // header.
        val total = repository.count(snapped)

        val todayFilter = filter.copy(from = maxOf(today.startOfDay(), filter.from)).takeIf { lastDay >= today }
        val todayTotal = todayFilter?.let { repository.count(it) } ?: 0L
        val todayBudget = (budgetChars * TODAY_BUDGET_SHARE).toInt()
        val todayEntries = todayFilter?.let { repository.page(it, MAX_ROWS) }.orEmpty()
        val todayRendered = renderGroupLog(todayEntries, zone, LOG_LINE_CHARS, todayBudget, detail = detailFor(filter.chat, todayEntries))

        val written = if (firstDay <= lastClosedDay) diaryBetween(filter.chat, diary, firstDay, lastClosedDay) else emptyMap()
        val entries = fitEntries(written, budgetChars - todayRendered.text.length)
        // a day nobody wrote in has nothing to remember. counted from the log's first day: a window may be asked
        // for from any year, and each day here is a query
        val firstLogged = repository.firstMessageAt(filter.chat)?.let { LocalDate.ofInstant(it, zone) }

        val unwritten =
            firstLogged
                ?.let { first -> generateSequence(maxOf(firstDay, first)) { it.plusDays(1) }.takeWhile { it <= lastClosedDay } }
                .orEmpty()
                .filter { it !in written }
                .toList()
                .filter { hasMessages(filter.chat, it) }

        return buildString {
            append(header(snapped, total))
            appendLine()
            append("Too much to quote in full: each closed day is given as your diary entry about it — ")
            append("how you remembered the day, not what was said")
            append(if (todayFilter != null) ", and today is quoted. " else ". ")
            append("For exact words, a link, or who wrote something, read one day at a time (`from` = `yyyy-MM-dd`) ")
            append("or search with `searchGroupLog` from the `group_log_search` group. ")
            append(COUNT_FROM_HEADER)

            if (entries.size < written.size) {
                appendLine()
                append("The oldest ${written.size - entries.size} entries of the window did not fit and are omitted.")
            }

            if (unwritten.isNotEmpty()) {
                appendLine()
                append("No diary entry for ${unwritten.joinToString()}.")
            }

            entries.forEach {
                appendLine()
                appendLine()
                append(it)
            }

            if (todayRendered.includedCount > 0) {
                appendLine()
                appendLine()
                append(
                    block(
                        """today date="$today" messages="$todayTotal" quoted="${todayRendered.includedCount}"""",
                        todayRendered.text,
                        closingTag = "today",
                    ),
                )
            }
        }
    }

    // an unreadable diary leaves closed days without entries rather than failing: today is still quoted, and
    // the result says which days have nothing.
    private suspend fun diaryBetween(chat: ChatRef, diary: RememberedDays, from: LocalDate, to: LocalDate): Map<LocalDate, String> =
        runCatching { diary.between(chat, from, to) }
            .getOrElse {
                it.rethrowIfCancellation()
                log.warn(it) { "diary read failed for chat=[$chat] from=[$from] to=[$to]" }
                emptyMap()
            }

    private suspend fun hasMessages(chat: ChatRef, day: LocalDate): Boolean =
        repository.count(LogFilter(chat, day.startOfDay(), day.plusDays(1).startOfDay().minusMillis(1))) > 0

    // newest first so the recent days survive a tight budget, then back into reading order.
    private fun fitEntries(written: Map<LocalDate, String>, budget: Int): List<String> {
        val blocks = ArrayDeque<String>()
        var used = 0

        for ((day, entry) in written.toSortedMap().entries.reversed()) {
            val rendered = block("day date=\"$day\"", entry.neutralizePromptBlocks(), closingTag = "day")

            if (blocks.isNotEmpty() && used + rendered.length > budget) break

            blocks.addFirst(rendered)
            used += rendered.length
        }

        return blocks.toList()
    }

    private fun emptyResult(filter: LogFilter): String =
        buildString {
            append("No messages")
            filter.author?.let { append(" from `$it`") }
            filter.match?.let { append(" matching `$it`") }
            if (filter.author == null && filter.match == null) append(" recorded")
            append(" between ${stamp(filter.from)} and ${stamp(filter.to)}.")
        }

    // the count spans the whole window while the transcript may be a subset, so it is labeled exact;
    // otherwise "how many" becomes a tally of visible lines.
    private fun header(filter: LogFilter, total: Long): String =
        buildString {
            append("Chat log for this group.")
            appendLine()
            append("Window: ${stamp(filter.from)} .. ${stamp(filter.to)} ${zone.id}.")
            appendLine()
            append("Messages in this window: $total")
            filter.author?.let { append(" from `$it`") }
            filter.match?.let { append(" matching the query") }
            append(" (exact, for the whole window).")
        }

    private fun stamp(instant: Instant): String =
        TIMESTAMP.format(ZonedDateTime.ofInstant(instant, zone))

    private fun LocalDate.startOfDay(): Instant = atStartOfDay(zone).toInstant()

    private companion object {
        // a floor for one rendered line, turning the character budget into a row limit so a wide window never
        // leaves SQLite whole.
        const val MIN_LINE_COST = 40
        const val MAX_ROWS = 1_000

        // share of the budget for quoting today, which most questions are about.
        const val TODAY_BUDGET_SHARE = 0.4

        // a match is read with what led to it and what answered it
        const val CONTEXT_BEFORE = 1
        const val CONTEXT_AFTER = 1

        // enough of a conversation around one message to see what it was part of
        const val AROUND_BEFORE = 10
        const val AROUND_AFTER = 10

        const val COUNT_FROM_HEADER = "Answer how many and how often from the count above, never by counting what is quoted."

        val TIMESTAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        val log = KotlinLogging.logger {}
    }
}

// only line breaks are trimmed: a tool's transcript lines open with a marker column of spaces
private fun block(openTag: String, content: String, closingTag: String = openTag): String =
    "<$openTag>\n${content.trim('\n')}\n</$closingTag>"

// one line of a rendered transcript, wherever quoted
internal const val LOG_LINE_CHARS = 300

// one local day's transcript for the diary writer, which reads it whole: the rows read and the rendering
// budget. a busy group writes tens of thousands of characters a day and overflow is cut from the morning, so
// it holds such a day whole; it is paid once per closed day, never per turn.
internal const val DAY_SOURCE_ROWS = 3_000
internal const val DAY_SOURCE_CHARS = 100_000

internal suspend fun GroupLogRepository.dayEntries(chat: ChatRef, day: LocalDate, zone: ZoneId): List<GroupLogEntry> {
    val start = day.atStartOfDay(zone).toInstant()
    val end = day.plusDays(1).atStartOfDay(zone).toInstant().minusMillis(1)

    return page(LogFilter(chat, start, end), limit = DAY_SOURCE_ROWS)
}

internal fun List<GroupLogEntry>.renderedDay(zone: ZoneId): RenderedGroupLog =
    renderGroupLog(this, zone, LOG_LINE_CHARS, DAY_SOURCE_CHARS)
