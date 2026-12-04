package com.helltar.vusan.agent.grouplog

import com.helltar.vusan.agent.neutralizePromptBlocks
import com.helltar.vusan.common.collapseWhitespaceAndCap
import com.helltar.vusan.common.limitTo
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

private const val ANONYMOUS_LABEL = "anon"
private const val BOT_LABEL = "bot"

// kinds whose whole content is the text, so a `[kind]` marker says nothing.
private val TEXTUAL_KINDS = setOf("text", "rich message")

private val TIME_ONLY = DateTimeFormatter.ofPattern("HH:mm")
// the log is kept for years, so a date always carries its year
private val DATE_AND_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

/**
 * [text] holds the [includedCount] entries that fit its budget, the newest unless the read kept the oldest;
 * [included] are those entries, so a page knows where the next one starts.
 */
internal data class RenderedGroupLog(val text: String, val includedCount: Int, val included: List<GroupLogEntry> = emptyList())

/**
 * What a line shows when the model may point at the message: its number and whether its file can be opened,
 * what it replies to, its forum topic by name from [topics], the text before an edit, and what a tool already
 * read out of the file. Lines of [marked] rows start with `*`, the matches of a search among the lines around
 * them.
 */
internal class LineDetail(val topics: Map<String, String> = emptyMap(), val marked: Set<Long> = emptySet())

/**
 * Drops the exchanges [userId] already had with the bot: their answered messages and the bot's answers.
 *
 * Those turns are replayed as real `user`/`assistant` roles from that user's history, so keeping them would
 * show the exchange twice. Everyone else's messages stay, with the bot's replies to them, which are in nobody
 * else's history.
 *
 * The link is the reply anchor: in a group the bot answers by replying. An unanchored reply (a scheduled
 * task, a rejected anchor) has no link and stays, as nothing proves it a duplicate.
 */
internal fun List<GroupLogEntry>.withoutExchangesWith(userId: String): List<GroupLogEntry> {
    val ownMessageIds = mapNotNullTo(mutableSetOf()) { it.messageId.takeIf { _ -> it.senderId == userId } }

    val answeredIds =
        filter { it.kind == GroupLogEntry.BOT_KIND }
            .mapNotNullTo(mutableSetOf()) { it.replyToMessageId?.takeIf(ownMessageIds::contains) }

    if (answeredIds.isEmpty()) return this

    return filterNot { entry ->
        when (entry.kind) {
            GroupLogEntry.BOT_KIND -> entry.replyToMessageId in answeredIds
            else -> entry.messageId in answeredIds
        }
    }
}

/**
 * Renders entries as a transcript, oldest first. If it fits [budgetChars] as written, everything is quoted in
 * full; otherwise each message is cut to [maxTextChars] and lines are taken from the newest end, since recaps
 * ask how a conversation ended far more than how it began, or with [keepOldest] from the oldest, for a page
 * read forward. [RenderedGroupLog.includedCount] says how much got in. [detail] adds what lets the model point
 * at a message.
 */
internal fun renderGroupLog(
    entries: List<GroupLogEntry>,
    zone: ZoneId,
    maxTextChars: Int,
    budgetChars: Int,
    keepOldest: Boolean = false,
    detail: LineDetail? = null,
): RenderedGroupLog {
    val spansDays = entries.mapTo(mutableSetOf()) { LocalDate.ofInstant(it.sentAt, zone) }.size > 1
    // a line a tool shows may be from any year, and the model has nothing else to date it by
    val formatter = if (spansDays || detail != null) DATE_AND_TIME else TIME_ONLY

    // the cap keeps one long message from crowding out a busy window; a narrow window or one person's
    // messages is asked about for what was said, and cutting there leaves the model retelling a story from
    // its opening only.
    renderWholeOrNull(entries, zone, formatter, budgetChars, detail)?.let { return it }

    val lines = ArrayDeque<Pair<GroupLogEntry, String>>()
    var used = 0

    for (entry in if (keepOldest) entries else entries.asReversed()) {
        val line = entry.toLine(zone, formatter, maxTextChars, detail)
        val cost = line.length + 1

        if (lines.isNotEmpty() && used + cost > budgetChars) break

        if (keepOldest) lines.addLast(entry to line) else lines.addFirst(entry to line)
        used += cost
    }

    return RenderedGroupLog(lines.joinToString("\n") { it.second }, lines.size, lines.map { it.first })
}

private fun renderWholeOrNull(
    entries: List<GroupLogEntry>,
    zone: ZoneId,
    formatter: DateTimeFormatter,
    budgetChars: Int,
    detail: LineDetail?,
): RenderedGroupLog? {
    val lines = ArrayList<String>(entries.size)
    var used = 0

    for (entry in entries) {
        val line = entry.toLine(zone, formatter, maxTextChars = Int.MAX_VALUE, detail)
        used += line.length + 1

        if (used > budgetChars) return null

        lines += line
    }

    return RenderedGroupLog(lines.joinToString("\n"), lines.size, entries)
}

// everything but the clock is user text (names, forwarded channels, the message), shown inside
// `<recent_chat>` ahead of the request; neutralizing the line keeps one member from opening a prompt block in
// someone else's turn.
private fun GroupLogEntry.toLine(zone: ZoneId, formatter: DateTimeFormatter, maxTextChars: Int, detail: LineDetail?): String =
    buildString {
        if (detail != null) append(if (logId in detail.marked) "* " else "  ")
        append(formatter.format(ZonedDateTime.ofInstant(sentAt, zone)))
        append(' ')
        append(authorLabel())
        detail?.let { references(it) }?.let { append(" ($it)") }
        forwardFrom?.let { append(" [forward from $it]") }
        mediaMarker()?.let { append(" $it") }
        text?.let { append(": ${it.limitTo(maxTextChars)}") }
        if (detail != null) originalText?.let { append(" [before the edit: ${it.limitTo(maxTextChars)}]") }
        if (detail != null) mediaReading?.let { append(" [read from its file: ${it.collapseWhitespaceAndCap(maxTextChars)}]") }
    }.neutralizePromptBlocks()

private fun GroupLogEntry.references(detail: LineDetail): String? =
    listOfNotNull(
        messageId?.let { if (media != null) "message $it, has file" else "message $it" },
        replyToMessageId?.let { "reply to $it" },
        threadId?.let { id -> detail.topics[id]?.let { "topic \"$it\"" } ?: "topic $id" },
    ).joinToString(", ").takeIf { it.isNotEmpty() }

private fun GroupLogEntry.authorLabel(): String =
    if (kind == GroupLogEntry.BOT_KIND) BOT_LABEL else senderUsername ?: senderName ?: ANONYMOUS_LABEL

internal fun GroupLogEntry.mediaMarker(): String? =

    when {
        kind in TEXTUAL_KINDS -> null
        // a bot row names its content in the descriptor; a `bot` prefix would stutter.
        kind == GroupLogEntry.BOT_KIND -> descriptor?.let { "[$it]" }
        else -> "[${listOfNotNull(kind, descriptor).joinToString(" ")}]"
    }
