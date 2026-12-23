package com.helltar.vusan.tools.choice

import com.helltar.vusan.tools.Arg
import com.helltar.vusan.tools.Tool
import com.helltar.vusan.tools.ToolSet
import com.helltar.vusan.outbox.BotOutbox
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.request.ChatRef
import com.helltar.vusan.request.ConversationScope
import com.helltar.vusan.request.RequestContext
import com.helltar.vusan.tools.suspendToolGuard

class InlineChoiceTools(
    private val context: RequestContext,
    private val outbox: BotOutbox,
    private val currentHistoryRevision: suspend (scope: ConversationScope) -> Long,
) : ToolSet {

    @Tool(InlineChoiceToolDescriptions.ASK_WITH_BUTTONS)
    suspend fun askWithButtons(
        @Arg(InlineChoiceToolDescriptions.QUESTION)
        question: String,
        @Arg(InlineChoiceToolDescriptions.OPTIONS)
        options: List<String>,
    ): String = suspendToolGuard {
        val ownerId = context.sender.id

        // asked in the person's private chat, the question is pressed there too: it lives by that conversation, and
        // the group's message it came from is not one to answer there
        val movedToPrivate = outbox.redirectToPrivate && !context.chat.isPrivate
        val scope = if (movedToPrivate) ConversationScope(context.user, ChatRef(context.user.id)) else context.scope

        val choice =
            BotOutput.InlineChoice(
                question = question.trim(),
                options = options.map { it.trim() },
                ownerId = ownerId,
                historyRevision = currentHistoryRevision(scope),
                originMessageId = context.messageId.takeUnless { movedToPrivate },
            )

        if (outbox.enqueueInlineChoice(choice)) {
            "Question queued with ${choice.options.size} buttons. " +
                    "End your turn now and wait for the user's selection; do not send the question again."
        } else {
            "Message limit reached: ${BotOutbox.MAX_TEXT_MESSAGES} separate messages are already queued for this reply. " +
                    "Do not send more; finish your turn now."
        }
    }
}
