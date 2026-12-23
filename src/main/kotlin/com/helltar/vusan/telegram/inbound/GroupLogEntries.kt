package com.helltar.vusan.telegram.inbound

import com.helltar.vusan.grouplog.GroupLogEntry
import com.helltar.vusan.common.collapseWhitespaceAndCap
import com.helltar.vusan.request.ChatRef
import com.helltar.vusan.telegram.SentPoll
import org.telegram.telegrambots.meta.api.objects.EntityType
import org.telegram.telegrambots.meta.api.objects.MessageEntity
import org.telegram.telegrambots.meta.api.objects.User
import org.telegram.telegrambots.meta.api.objects.message.Message
import org.telegram.telegrambots.meta.api.objects.polls.PollAnswer
import java.time.Instant

// layout whitespace is noise in a transcript, so text is collapsed
private const val MAX_TEXT_CHARS = GroupLogEntry.MAX_TEXT_CHARS

// how a vote reads in the transcript, beside "text", "photo" and so on.
private const val POLL_ANSWER_KIND = "poll answer"

// changes to the chat itself, each a transcript line of its own
private const val JOINED_KIND = "joined"
private const val ADDED_KIND = "added"
private const val LEFT_KIND = "left"
private const val REMOVED_KIND = "removed"
private const val PINNED_KIND = "pinned"
private const val CHAT_RENAMED_KIND = "renamed the chat"

// a forwarded channel post can be thousands of characters of someone else's writing; the origin plus the
// opening is enough to recall what was shared.
private const val MAX_FORWARDED_TEXT_CHARS = 1_000

/**
 * An inbound message as its chat-log row, or `null` when there is nothing to record. A change to the chat
 * itself — who joined or left, what was pinned, a new title or topic — is recorded as what happened; other
 * service messages carry nothing worth reading back and are dropped.
 */
internal fun Message.toGroupLogEntry(): GroupLogEntry? {
    serviceEntryOrNull()?.let { return it }

    val forwardFrom = forwardOriginLabel()
    val kind = contentTypeName()
    val descriptor = groupLogDescriptor()

    val text =
        (textWithLinksOrNull() ?: textSnippetOrNull())
            ?.collapseWhitespaceAndCap(if (forwardFrom == null) MAX_TEXT_CHARS else MAX_FORWARDED_TEXT_CHARS)

    if (text == null && descriptor == null && kind == "unknown") return null

    return logEntry(kind, text, descriptor, forwardFrom, replyToMessageIdOrNull())
        .copy(media = loggedMediaOrNull()?.encode())
}

private fun Message.logEntry(
    kind: String,
    text: String?,
    descriptor: String? = null,
    forwardFrom: String? = null,
    replyToMessageId: Int? = null,
): GroupLogEntry =
    GroupLogEntry(
        chat = ChatRef(chatId),
        messageId = messageId,
        kind = kind,
        // telegram's send time, so diary days do not drift while the bot catches up on a backlog.
        sentAt = date?.let { Instant.ofEpochSecond(it.toLong()) } ?: Instant.now(),
        // one id stands for every anonymous admin and channel, so it says nothing about who wrote
        senderId = from?.takeIf { it.isPerson }?.id,
        senderUsername = senderUsernameOrNull(),
        senderName = senderDisplayNameOrNull(),
        text = text,
        descriptor = descriptor,
        forwardFrom = forwardFrom,
        replyToMessageId = replyToMessageId,
        threadId = forumTopicIdOrNull,
    )

// what changed in the chat rather than what was said. a member who joined or left by themselves is the
// sender; one added or removed by someone else is named in the text, under the sender who did it.
private fun Message.serviceEntryOrNull(): GroupLogEntry? {
    val members = newChatMembers.orEmpty()
    val left = leftChatMember
    val pinned = pinnedMessage
    val topicName = forumTopicEdited?.name

    return when {
        members.isNotEmpty() ->
            if (members.singleOrNull()?.id == from?.id) logEntry(JOINED_KIND, null) else logEntry(ADDED_KIND, members.namesOrNull())

        left != null -> if (left.id == from?.id) logEntry(LEFT_KIND, null) else logEntry(REMOVED_KIND, listOf(left).namesOrNull())

        // the pinned message is named by its number, and its words come along so a search finds the pin
        pinned != null ->
            logEntry(
                kind = PINNED_KIND,
                text = (pinned as? Message)?.let { it.textWithLinksOrNull() ?: it.textSnippetOrNull() }?.collapseWhitespaceAndCap(MAX_TEXT_CHARS),
                replyToMessageId = pinned.messageId,
            )

        newChatTitle != null -> logEntry(CHAT_RENAMED_KIND, newChatTitle.collapseWhitespaceAndCap(MAX_TEXT_CHARS))
        forumTopicCreated != null -> logEntry(GroupLogEntry.TOPIC_CREATED_KIND, forumTopicCreated.name?.collapseWhitespaceAndCap(MAX_TEXT_CHARS))
        topicName != null -> logEntry(GroupLogEntry.TOPIC_RENAMED_KIND, topicName.collapseWhitespaceAndCap(MAX_TEXT_CHARS))
        else -> null
    }
}

private fun List<User>.namesOrNull(): String? =
    mapNotNull { user ->
        val name = displayName(user.firstName, user.lastName)
        val handle = user.userName?.let { "@$it" }

        listOfNotNull(name, handle).joinToString(" ").takeIf { it.isNotEmpty() }
    }.joinToString(", ").takeIf { it.isNotEmpty() }?.collapseWhitespaceAndCap(MAX_TEXT_CHARS)

/**
 * The text or caption with the address of every link hidden behind words written after them in brackets, or
 * `null` when there is no such link: otherwise the log would keep "here" and lose where it pointed.
 */
internal fun Message.textWithLinksOrNull(): String? {
    val (body, entities) =
        text?.let { it to entities.orEmpty() }
            ?: caption?.let { it to captionEntities.orEmpty() }
            ?: return null

    val links = entities.filter { it.type == EntityType.TEXTLINK && !it.url.isNullOrBlank() }
    if (links.isEmpty()) return null

    // from the end, so an insertion never moves an offset still to come; telegram counts in UTF-16 units, as
    // a kotlin string does
    return links.sortedByDescending(MessageEntity::getOffset).fold(body) { result, link ->
        val end = link.offset + link.length

        if (end > result.length) result else result.substring(0, end) + " (${link.url})" + result.substring(end)
    }
}

/**
 * A vote on one of the bot's polls as a transcript line. `poll_answer` is not a message, but the transcript
 * is where the agent reads what happened, and a quiz whose answers never reach it is a question never heard
 * back from.
 *
 * `null` when there is nothing to record: an anonymous vote names no one, and a retracted one
 * ([PollAnswer.optionIds] empty) is no answer.
 */
internal fun PollAnswer.toGroupLogEntry(poll: SentPoll): GroupLogEntry? {
    val voter = user ?: return null
    val chosen = optionIds.orEmpty().mapNotNull { poll.options.getOrNull(it) }.ifEmpty { return null }

    val verdict =
        poll.correctOptionIndex?.let { correct ->
            if (optionIds.orEmpty().singleOrNull() == correct) " (correct)" else " (wrong)"
        }.orEmpty()

    return GroupLogEntry(
        chat = ChatRef(poll.chatId),
        // an answer is not a message: it has no id and nothing can reply to it.
        messageId = null,
        kind = POLL_ANSWER_KIND,
        sentAt = Instant.now(),
        senderId = voter.id,
        senderUsername = voter.userName,
        senderName = displayName(voter.firstName, voter.lastName),
        text = "answered: ${chosen.joinToString(", ")}$verdict".collapseWhitespaceAndCap(MAX_TEXT_CHARS),
    )
}
