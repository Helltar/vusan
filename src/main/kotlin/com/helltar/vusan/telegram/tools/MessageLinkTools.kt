package com.helltar.vusan.telegram.tools

import com.helltar.vusan.agent.grouplog.GroupLogRepository
import com.helltar.vusan.request.RequestContext
import com.helltar.vusan.telegram.telegramChatId
import com.helltar.vusan.telegram.telegramMessageIdOrNull
import com.helltar.vusan.tools.Arg
import com.helltar.vusan.tools.Tool
import com.helltar.vusan.tools.ToolSet
import com.helltar.vusan.tools.requireToolText
import com.helltar.vusan.tools.suspendToolGuard

/**
 * Links to a supergroup's messages, the form only telegram has: `t.me/<username>/<id>` for a public group,
 * which opens for anyone, and `t.me/c/<chat>/<id>` for a private one, which opens for its members. A message in
 * a forum topic carries the topic between the two, read from the group log, or the link opens the topic's
 * General instead. A basic group has no message links at all, so it is never offered the tool.
 */
class MessageLinkTools(
    private val context: RequestContext,
    private val groupLog: GroupLogRepository?,
) : ToolSet {

    @Tool(MessageLinkToolDescriptions.LINK_TO_MESSAGE, readOnly = true)
    suspend fun linkToMessage(
        @Arg(MessageLinkToolDescriptions.MESSAGE_ID) messageId: String,
    ): String = suspendToolGuard {
        val id = messageId.requireToolText("messageId", MAX_MESSAGE_ID_CHARS)
        val number = requireNotNull(id.telegramMessageIdOrNull) { "`$id` is not a message number" }
        val topic = groupLog?.findMessage(context.chatRef, id)?.threadId

        "Link to message $id: ${messageLink(context.chat.username, context.chatRef.telegramChatId, topic, number)}"
    }

    private companion object {
        const val MAX_MESSAGE_ID_CHARS = 32
    }
}

/** The supergroup chat types, the only ones whose messages telegram links to. */
internal val LINKABLE_CHAT_TYPES = setOf("supergroup", "supergroup_forum")

internal fun messageLink(username: String?, chatId: Long, topicId: String?, messageId: Long): String {
    val chat = username?.takeIf { it.isNotBlank() } ?: "c/${privateLinkId(chatId)}"
    val topic = topicId?.let { "$it/" }.orEmpty()

    return "https://t.me/$chat/$topic$messageId"
}

// a supergroup's id is -100 followed by the number its private links use
private fun privateLinkId(chatId: Long): String {
    val text = chatId.toString()
    require(text.startsWith(SUPERGROUP_PREFIX)) { "chat $chatId is not a supergroup, and only a supergroup's messages have links" }

    return text.removePrefix(SUPERGROUP_PREFIX)
}

private const val SUPERGROUP_PREFIX = "-100"
