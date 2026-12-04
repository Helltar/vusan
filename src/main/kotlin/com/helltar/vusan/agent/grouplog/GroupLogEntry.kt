package com.helltar.vusan.agent.grouplog

import com.helltar.vusan.request.ChatRef
import java.time.Instant

/**
 * One message seen in a group chat. Media is reduced to [kind] plus a short human [descriptor]; neither the
 * file nor the telegram file ids that could fetch it are stored.
 *
 * [threadId] is the forum topic it was written in. [originalText] and [logId] are filled only on read: the
 * text before the message's first edit, and the row's own number, which pages a long read.
 */
data class GroupLogEntry(
    val chat: ChatRef,
    val messageId: String?,
    val kind: String,
    val sentAt: Instant,
    val senderId: String? = null,
    val senderUsername: String? = null,
    val senderName: String? = null,
    val text: String? = null,
    val descriptor: String? = null,
    val forwardFrom: String? = null,
    val replyToMessageId: String? = null,
    val threadId: String? = null,
    val originalText: String? = null,
    val logId: Long? = null,
) {

    init {
        require(kind.isNotBlank()) { "Chat log entry kind must not be blank" }
        require((text?.length ?: 0) <= MAX_TEXT_CHARS) { "Chat log entry text over $MAX_TEXT_CHARS chars" }
        require((descriptor?.length ?: 0) <= MAX_DESCRIPTOR_CHARS) { "Chat log entry descriptor over $MAX_DESCRIPTOR_CHARS chars" }
        require((forwardFrom?.length ?: 0) <= MAX_FORWARD_FROM_CHARS) { "Chat log entry forward label over $MAX_FORWARD_FROM_CHARS chars" }
    }

    companion object {
        /** [kind] of a message the bot sent. */
        const val BOT_KIND = "bot"

        /** [kind] of a forum topic's opening, or of its renaming; [text] is the topic's name. */
        const val TOPIC_CREATED_KIND = "topic created"
        const val TOPIC_RENAMED_KIND = "topic renamed"

        // what one message may cost the log, bot lines included; every writer caps to these, and
        // GroupLogTable's two varchar widths mirror the last two
        const val MAX_TEXT_CHARS = 2_000
        const val MAX_DESCRIPTOR_CHARS = 200
        const val MAX_FORWARD_FROM_CHARS = 128
    }
}

/** One person's share of a chat over a stretch, under their transcript name. */
data class AuthorActivity(val senderId: String, val name: String, val messages: Long, val lastSeenAt: Instant)
