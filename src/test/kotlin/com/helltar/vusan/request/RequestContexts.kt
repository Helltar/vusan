package com.helltar.vusan.request

import com.helltar.vusan.i18n.Language

/**
 * An ordinary turn, for tests that need a context but are not about building one. Tests about identity or
 * capabilities build the record themselves, so what they assert stays visible.
 */
internal fun requestContext(
    chatId: Long = 1L,
    userId: Long = 1L,
    messageId: Int? = 1,
    replyToMessageId: Int? = null,
    isPrivate: Boolean = true,
    attachedFiles: List<AttachedFile> = emptyList(),
    language: Language = Language.DEFAULT,
    capabilities: ChatCapabilities = ChatCapabilities.UNRESTRICTED,
): RequestContext =
    RequestContext(
        chat = ChatContext(id = chatId, isPrivate = isPrivate, capabilities = capabilities),
        sender = SenderContext(id = userId),
        messageId = messageId,
        replyToMessageId = replyToMessageId,
        attachedFiles = attachedFiles,
        language = language,
    )

internal fun testUser(id: Long = 1L): UserRef = UserRef(id)

internal fun testChat(id: Long = -100L): ChatRef = ChatRef(id)

internal fun testScope(userId: Long = 1L, chatId: Long = -100L): ConversationScope =
    ConversationScope(testUser(userId), testChat(chatId))
