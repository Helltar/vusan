package com.helltar.vusan.telegram.delivery

import com.helltar.vusan.outbox.AgentResult
import com.helltar.vusan.outbox.BotOutbox
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.outbox.OutboxItem

// `sendMessage` holds the model to a length, but a closing text or a wrap-up answer is as long as the model
// made it, and telegram refuses an over-long message whole, which would lose the answer.

// room at a piece's end for closing the tags still open there
private const val CLOSING_TAGS_ROOM = 120

private val HTML_TAG = Regex("""<(/?)([a-zA-Z][\w-]*)(?:\s[^<>]*)?>""")
private val HTML_ENTITY = Regex("""&(?:[a-zA-Z]+|#\d+|#x[0-9a-fA-F]+);""")

private class OpenTag(val name: String, val markup: String)

/**
 * The same answer in messages telegram takes: a text over the limit becomes several, a comment over it several
 * after the rest, and one past [BotOutbox.MAX_TEXT_MESSAGES] messages a file, since a wall that long is a
 * runaway model more often than an answer. An answer that fits comes back as it is.
 */
internal fun AgentResult.withLongTextsSplit(): AgentResult {
    val longComment = comment?.takeIf { it.length > BotOutbox.MAX_TEXT_MESSAGE_CHARS }

    if (longComment == null && outputs.none { it.isLongText() }) return this

    val split = outputs.flatMap { item -> if (item.isLongText()) (item.output as BotOutput.Text).text.asItems(item) else listOf(item) }
    val closing = longComment?.asItems(OutboxItem(BotOutput.Text(longComment), toPrivate = commentToPrivate)).orEmpty()

    return copy(outputs = split + closing, comment = comment.takeIf { longComment == null })
}

private fun OutboxItem.isLongText(): Boolean =
    !delivered && output is BotOutput.Text && output.text.length > BotOutbox.MAX_TEXT_MESSAGE_CHARS

private fun String.asItems(like: OutboxItem): List<OutboxItem> {
    // markdown code turns into html first, so a fence cut in half is a tag to close rather than stray backticks
    val html = withModelMarkupRepaired()
    val pieces = html.splitIntoMessages(BotOutbox.MAX_TEXT_MESSAGE_CHARS)

    if (pieces.size > BotOutbox.MAX_TEXT_MESSAGES)
        return listOf(like.copy(output = BotOutput.Document(htmlReplyDocument(html).encodeToByteArray(), FALLBACK_DOCUMENT_FILENAME)))

    return pieces.map { like.copy(output = BotOutput.Text(it)) }
}

/**
 * Cuts telegram html into pieces of at most [maxChars], between paragraphs where it can, else lines, else words.
 * A tag open at a cut is closed there and opened again in the next piece, so each piece stands on its own.
 */
internal fun String.splitIntoMessages(maxChars: Int): List<String> {
    val pieces = mutableListOf<String>()
    var open = emptyList<OpenTag>()
    var rest = this

    while (true) {
        val opening = open.joinToString("") { it.markup }

        if (opening.length + rest.length <= maxChars) {
            pieces += opening + rest
            return pieces
        }

        // a link's address counts against the piece, but never so much that no text moves
        val cut = rest.cutWithin((maxChars - opening.length - CLOSING_TAGS_ROOM).coerceAtLeast(maxChars / 2))
        val head = rest.take(cut).trimEnd()

        open = head.openTagsAfter(open)
        pieces += opening + head + open.asReversed().joinToString("") { "</${it.name}>" }

        // only the separator goes: indentation inside a code block is content
        rest = rest.drop(cut).let { if (it.startsWith('\n')) it.trimStart('\n') else it.removePrefix(" ") }
    }
}

private fun String.cutWithin(room: Int): Int {
    // a space inside `<a href=…>` is no place to cut
    val markup = (HTML_TAG.findAll(this) + HTML_ENTITY.findAll(this)).map { it.range }.takeWhile { it.first <= room || it.last <= room }.toList()

    fun spanAt(index: Int): IntRange? = markup.firstOrNull { index > it.first && index <= it.last }

    for (separator in listOf("\n\n", "\n", " ")) {
        generateSequence(lastIndexOf(separator, room)) { lastIndexOf(separator, it - 1) }
            .takeWhile { it >= room / 2 }
            .firstOrNull { spanAt(it) == null }
            ?.let { return it }
    }

    val hard = spanAt(room)?.first?.takeIf { it > 0 } ?: room

    return if (this[hard - 1].isHighSurrogate()) hard - 1 else hard
}

private fun String.openTagsAfter(before: List<OpenTag>): List<OpenTag> {
    val open = before.toMutableList()

    HTML_TAG.findAll(this).forEach { tag ->
        val (slash, name) = tag.destructured

        if (slash.isEmpty()) {
            open += OpenTag(name, tag.value)
        } else {
            open.indexOfLast { it.name.equals(name, ignoreCase = true) }.takeIf { it >= 0 }?.let(open::removeAt)
        }
    }

    return open
}
