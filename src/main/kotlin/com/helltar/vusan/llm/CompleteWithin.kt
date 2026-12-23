package com.helltar.vusan.llm

import com.helltar.vusan.common.limitTo
import io.github.oshai.kotlinlogging.KotlinLogging

private val log = KotlinLogging.logger("CompleteWithin")

// a rewrite sheds about a tenth of the text whatever length it is asked for, and naming the share to drop
// changed nothing when measured, so one round does not always get under the limit
private const val MAX_REWRITES = 2

/**
 * Completes [request] with a text of at most [maxChars], for text the bot keeps and rereads. An over-long
 * answer is handed back to be rewritten in [askedChars] rather than cut, since a cut silently drops the end
 * mid-sentence, and a rewrite still too long is handed back once more. Only the last rewrite still over
 * [maxChars] is cut, with a warning, and an empty or refused rewrite leaves the answer before it to be cut.
 * Returns the last reply, its text replaced only when cut, or dropped when the model declined: its words about
 * declining are not the text asked for, and kept they would replace what the bot remembers.
 */
internal suspend fun LlmClient.completeWithin(
    model: LlmModel,
    request: ChatRequest,
    askedChars: Int,
    maxChars: Int,
    what: String,
): Reply {
    var reply = complete(model, request)
    if (reply.stopReason == StopReason.REFUSAL) return reply.copy(message = Message.Assistant(emptyList()))

    var kept = reply.message.text.trim()

    if (kept.length <= maxChars) return reply

    var messages = request.messages
    val lengths = mutableListOf(kept.length)

    for (_ in 1..MAX_REWRITES) {
        messages = messages + reply.message + Message.User(rewriteRequest(kept.length, askedChars))
        reply = complete(model, request.copy(messages = messages))
        val rewritten = reply.message.text.trim()

        if (rewritten.isEmpty() || reply.stopReason == StopReason.REFUSAL) break

        kept = rewritten
        lengths += kept.length

        if (kept.length <= maxChars) {
            log.info { "$what written again shorter: chars=$lengths max=[$maxChars]" }

            return reply
        }
    }

    log.warn { "$what still over the limit when written again, cut: chars=$lengths max=[$maxChars]" }

    return reply.copy(message = Message.Assistant(kept.limitTo(maxChars)))
}

private fun rewriteRequest(length: Int, askedChars: Int): String =
    "That is $length characters, more than the text can hold. Write it again in at most $askedChars characters: " +
            "keep what matters most and leave out the rest, rather than cutting the end off. Return only the text."
