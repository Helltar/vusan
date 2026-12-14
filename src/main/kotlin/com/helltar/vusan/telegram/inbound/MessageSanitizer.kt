package com.helltar.vusan.telegram.inbound

import com.helltar.vusan.common.neutralizePromptBlocks
import org.telegram.telegrambots.meta.api.objects.EntityType
import org.telegram.telegrambots.meta.api.objects.MessageEntity

// an incoming message's text or caption with its formatting entities.
internal data class MessageText(val text: String, val entities: List<MessageEntity>)

// entity offsets and lengths are utf-16 code units, as kotlin indexes strings; bounds are still clamped since
// entities come from outside.
internal fun MessageText.entitySpan(entity: MessageEntity): String {
    val start = entity.offset.coerceIn(0, text.length)
    val end = (entity.offset + entity.length).coerceIn(start, text.length)

    return text.substring(start, end)
}

internal fun sanitizeUserText(content: MessageText, botUserId: Long, botUsernames: Collection<String>): String {
    val expectedUsernames = botUsernames.normalizedUsernames()

    val removals =
        content.entities
            .filter { content.isBotMention(it, botUserId, expectedUsernames) }
            .sortedBy { it.offset }

    if (removals.isEmpty()) return content.text.trim().neutralizePromptBlocks()

    val sanitized =
        buildString {
            var position = 0

            removals.forEach { entity ->
                val start = entity.offset.coerceIn(position, content.text.length)
                append(content.text, position, start)
                position = (entity.offset + entity.length).coerceIn(start, content.text.length)
            }

            append(content.text, position, content.text.length)
        }

    return sanitized.cleanupAfterMentionRemoval().neutralizePromptBlocks()
}

private fun MessageText.isBotMention(entity: MessageEntity, botUserId: Long, expectedUsernames: Set<String>): Boolean =

    when (entity.type) {
        EntityType.MENTION -> normalizeUsername(entitySpan(entity)) in expectedUsernames
        EntityType.TEXTMENTION -> entity.user?.id == botUserId
        else -> false
    }

private fun String.cleanupAfterMentionRemoval(): String =
    replace(SPACE_BEFORE_PUNCTUATION, "$1")
        .replace(LEADING_PUNCTUATION, "$1")
        .replace(RUNS_OF_SPACES, " ")
        .replace(SPACES_AROUND_NEWLINE, "\n")
        .trim()

private val SPACE_BEFORE_PUNCTUATION = Regex("""[\t ]+([,.;:!?])""")
private val LEADING_PUNCTUATION = Regex("""(^|\n)[\t ]*[,.;:!?-]+[\t ]*""")
private val RUNS_OF_SPACES = Regex("""[\t ]{2,}""")
private val SPACES_AROUND_NEWLINE = Regex(""" *\n *""")
