package com.helltar.vusan.telegram.delivery

import com.helltar.vusan.outbox.AgentResult
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.outbox.OutboxItem

/**
 * What rides on what in one answer, settled before anything is sent: indexes among the outputs, with
 * [COMMENT_INDEX] for the comment as a message of its own, and `null` where there is no place.
 */
internal data class DeliveryPlan(
    /** The media the comment goes out on as its caption; without one it goes alone, last. */
    val captionIndex: Int?,
    /** The first words the chat gets, which carry a task's hidden ping. */
    val pingIndex: Int?,
    /** The last message of the chat that can carry a task's button. */
    val keyboardIndex: Int?,
) {

    companion object {
        // stands for the comment sent on its own, which has no index among the outputs
        const val COMMENT_INDEX = -2

        private const val MAX_CAPTION_CHARS = 1000

        fun of(result: AgentResult, tagged: Boolean, pings: Boolean): DeliveryPlan {
            val comment = result.comment?.takeIf { it.isNotBlank() }
            val captionIndex = comment?.takeIf { it.length <= MAX_CAPTION_CHARS }?.let { singleCaptionIndex(result.outputs, result.commentToPrivate) }

            val commentAlone = comment != null && captionIndex == null
            val commentInChat = comment != null && !result.commentToPrivate
            val chatItems = result.outputs.withIndex().filter { !it.value.delivered && !it.value.toPrivate }

            val pingIndex =
                when {
                    !pings -> null
                    commentInChat -> if (commentAlone) COMMENT_INDEX else captionIndex
                    else -> chatItems.firstOrNull { it.value.output is BotOutput.Text }?.index
                }

            // a ping with no words to ride on goes on a message of its own, which then carries the button too
            val keyboardIndex =
                when {
                    !tagged || (pings && pingIndex == null) -> null
                    commentAlone && commentInChat -> COMMENT_INDEX
                    else -> chatItems.lastOrNull { it.value.output.acceptsReplyMarkup }?.index
                }

            return DeliveryPlan(captionIndex, pingIndex, keyboardIndex)
        }

        // an already delivered item can neither carry the caption nor keep the last media output from taking it,
        // and a caption goes only where the comment goes: words meant for the private chat must not ride on the
        // chat's media.
        private fun singleCaptionIndex(outputs: List<OutboxItem>, commentToPrivate: Boolean): Int? {
            val pending = outputs.withIndex().filter { !it.value.delivered }

            val wordsOfTheirOwn =
                pending.any {
                    it.value.output is BotOutput.Text ||
                            it.value.output is BotOutput.InlineChoice ||
                            it.value.output is BotOutput.RichMessage
                }

            if (wordsOfTheirOwn) return null

            return pending.filter { it.value.output.acceptsCaption && it.value.toPrivate == commentToPrivate }.singleOrNull()?.index
        }
    }
}
