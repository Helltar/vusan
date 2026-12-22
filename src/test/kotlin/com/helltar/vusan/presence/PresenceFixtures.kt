package com.helltar.vusan.presence

import com.helltar.vusan.grouplog.GroupLogEntry
import com.helltar.vusan.request.ChatRef
import com.helltar.vusan.request.testChat
import java.time.Instant

internal val CHAT: ChatRef = testChat(-100)

internal fun person(
    messageId: Int,
    text: String,
    at: Instant,
    name: String = "Alice",
    senderId: Long = 7,
    chat: ChatRef = CHAT,
) =
    GroupLogEntry(
        chat = chat,
        messageId = messageId,
        kind = "text",
        sentAt = at,
        senderId = senderId,
        senderName = name,
        text = text,
    )

internal fun bot(text: String, at: Instant, chat: ChatRef = CHAT, unprompted: Boolean = false) =
    GroupLogEntry(chat = chat, messageId = null, kind = GroupLogEntry.BOT_KIND, sentAt = at, text = text, unprompted = unprompted)

/** A photo with no caption, as the log keeps one: no text, no descriptor, and the way back to its file. */
internal fun photo(messageId: Int, media: String, at: Instant, senderId: Long = 7, chat: ChatRef = CHAT) =
    GroupLogEntry(chat = chat, messageId = messageId, kind = "photo", sentAt = at, senderId = senderId, senderName = "Alice", media = media)
