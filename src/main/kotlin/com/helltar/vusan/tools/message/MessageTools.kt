package com.helltar.vusan.tools.message

import com.helltar.vusan.tools.Activity
import com.helltar.vusan.tools.ToolActivity
import com.helltar.vusan.tools.Arg
import com.helltar.vusan.tools.Tool
import com.helltar.vusan.tools.ToolSet
import com.helltar.vusan.tools.TurnNarrator
import com.helltar.vusan.outbox.BotOutbox
import com.helltar.vusan.tools.requireToolText
import com.helltar.vusan.tools.suspendToolGuard

private const val MAX_MESSAGE_CHARS = 4000

// telegram caps a rich message at 32768 UTF-8 characters (Bot API 10.1).
private const val MAX_RICH_MESSAGE_CHARS = 32768

// an announcement is a sentence or two about what comes next; anything longer is the answer, which is not due
// yet.
private const val MAX_ANNOUNCEMENT_CHARS = 500

// interim messages are for results worth reading early; more is the turn narrating itself
private const val MAX_INTERIM_MESSAGES = 3

// a phrase for the log line, like an initiative look's reason
internal const val MAX_SILENCE_REASON_CHARS = 160

private const val QUEUE_FULL =
    "Message limit reached: ${BotOutbox.MAX_TEXT_MESSAGES} separate messages are already queued for this reply. " +
        "Do not send more; finish your turn now."

class MessageTools(
    private val outbox: BotOutbox,
    private val narrator: TurnNarrator? = null,
) : ToolSet {

    private var interimSent = 0

    @Tool(MessageToolDescriptions.SEND_MESSAGE)
    @Activity(ToolActivity.WRITING)
    suspend fun sendMessage(
        @Arg(MessageToolDescriptions.TEXT, takesReference = true)
        text: String,
        @Arg(MessageToolDescriptions.REPLY_TO)
        replyTo: Int? = null,
    ): String = suspendToolGuard {
        val trimmed = text.requireToolText("Message text", MAX_MESSAGE_CHARS)
        val anchor = replyTo?.also { require(it > 0) { "`replyTo` is a message number, as a group log line shows it" } }

        if (outbox.enqueueText(trimmed, replyTo = anchor)) {
            "Delivered" + anchor?.let { " as a reply to message $it" }.orEmpty() + ". The user has received this message. " +
                "Only call sendMessage again if you have a distinct additional message to send for this user request."
        } else {
            "Message limit reached: ${BotOutbox.MAX_TEXT_MESSAGES} separate messages are already queued for this reply. " +
                "Do not call sendMessage again; finish your turn now."
        }
    }

    @Tool(MessageToolDescriptions.SEND_RICH_MESSAGE)
    @Activity(ToolActivity.WRITING)
    suspend fun sendRichMessage(
        @Arg(MessageToolDescriptions.RICH_MARKDOWN, takesReference = true)
        markdown: String,
    ): String = suspendToolGuard {
        val trimmed = markdown.requireToolText("Rich message", MAX_RICH_MESSAGE_CHARS)

        if (outbox.enqueueRichMessage(trimmed)) {
            "Delivered. The user has received this rich message. Do not repeat the same content with sendMessage."
        } else {
            "Message limit reached: ${BotOutbox.MAX_TEXT_MESSAGES} separate messages are already queued for this reply. " +
                "Do not send more; finish your turn now."
        }
    }

    @Tool(MessageToolDescriptions.ANNOUNCE_PLAN)
    suspend fun announcePlan(
        @Arg(MessageToolDescriptions.PLAN_TEXT)
        text: String,
    ): String = suspendToolGuard {
        val trimmed = text.requireToolText("Plan", MAX_ANNOUNCEMENT_CHARS)

        when {
            outbox.hasAnnounced ->
                "You have already announced this turn's plan and the user is reading it. " +
                    "Get on with the work and report the result at the end."

            // a reply the user wants in private must not show in the chat, where the live status is; the
            // words go to the private chat with the rest, and a full queue refuses them rather than leaking
            // them.
            outbox.redirectToPrivate ->
                if (outbox.enqueueText(trimmed, announcement = true)) {
                    "This reply goes to the user's private chat, so the plan was queued with it rather than shown here. " +
                        "Do not announce anything else; write the result into the same reply."
                } else {
                    QUEUE_FULL
                }

            // the live status shows it in the chat right now.
            narrator?.say(trimmed) == true -> {
                outbox.recordDelivered(trimmed)
                "Sent. The user can read this while the rest of the turn runs. " +
                    "Announce nothing further: do the work, and do not repeat these words in your final answer."
            }

            // nobody watches a scheduled run go by, so the words travel with the answer.
            outbox.enqueueText(trimmed, announcement = true) ->
                "This turn has no live chat to announce into, so the text was queued with the rest of the reply. " +
                    "Do not announce anything else; write the result into the same reply."

            else -> QUEUE_FULL
        }
    }

    @Tool(MessageToolDescriptions.SEND_MESSAGE_NOW)
    @Activity(ToolActivity.WRITING)
    suspend fun sendMessageNow(
        @Arg(MessageToolDescriptions.NOW_TEXT)
        text: String,
    ): String = suspendToolGuard {
        val trimmed = text.requireToolText("Message text", MAX_MESSAGE_CHARS)

        when {
            interimSent >= MAX_INTERIM_MESSAGES ->
                "You have already sent $MAX_INTERIM_MESSAGES messages this way in this turn. " +
                    "Finish the work and put the rest into your final answer."

            // a reply the user wants in private must not show in the chat; the words go to the private chat
            // with the rest, and a full queue refuses them rather than leaking them
            outbox.redirectToPrivate ->
                if (outbox.enqueueText(trimmed)) {
                    "This reply goes to the user's private chat, so the text was queued with the rest of it rather than sent here."
                } else {
                    QUEUE_FULL
                }

            // in the chat now, recorded as an answer rather than a promise
            narrator?.send(trimmed) == true -> {
                interimSent++
                outbox.recordDelivered(trimmed, announcement = false)
                "Sent. The user is reading it now; do not repeat it in your final answer."
            }

            // nobody watches this turn go by, so the words travel with the answer
            outbox.enqueueText(trimmed) ->
                "This turn has no live chat to send into, so the text was queued with the rest of the reply."

            else -> QUEUE_FULL
        }
    }

    @Tool(MessageToolDescriptions.REPLY_IN_PRIVATE_MESSAGES)
    suspend fun replyInPrivateMessages(): String = suspendToolGuard {
        outbox.useDirectMessages()
        "Subsequent replies will be sent to the user's private chat."
    }

    // the model never reads this result, since the turn ends with this batch; it is for the next turn, which
    // replays it from history and must see the silence was chosen
    @Tool(MessageToolDescriptions.STAY_SILENT)
    suspend fun staySilent(
        @Arg(MessageToolDescriptions.SILENCE_REASON)
        reason: String,
    ): String = suspendToolGuard {
        val trimmed = reason.requireToolText("Reason", MAX_SILENCE_REASON_CHARS)

        require(outbox.staySilent(trimmed)) {
            "silence is no longer open: a message, a reaction or an announcement of this turn is already queued or in the chat. " +
                "Finish the turn with what you have"
        }

        "Nothing was sent, on purpose, and the turn ended here."
    }
}
