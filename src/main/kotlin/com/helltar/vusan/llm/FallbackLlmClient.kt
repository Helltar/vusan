package com.helltar.vusan.llm

import com.helltar.vusan.common.collapseWhitespaceAndCap
import com.helltar.vusan.common.rethrowIfCancellation
import io.github.oshai.kotlinlogging.KotlinLogging
import java.time.Clock
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.toKotlinDuration
import java.time.Duration as JavaDuration

/**
 * The fallback [model] answering while the primary is out, and how long until the primary is back, known only
 * when the primary named that deadline.
 */
data class FallbackInUse(val model: String, val primaryBackIn: Duration?)

/**
 * A provider out [until] a deadline. [deadlineNamed] is true only when the provider stated it; otherwise it
 * is just when the next probe is due.
 */
class ProviderOutage(val until: Instant, val deadlineNamed: Boolean)

private val Message.hasImages: Boolean
    get() = this is Message.User && parts.any { it is Part.Image }

/**
 * The primary provider with a second behind it for when the first is out (a spent subscription, an expired
 * sign-in). A call refused that way is repeated on the fallback with its own model and options, and the
 * primary is left alone until the named deadline, then probed with one call.
 *
 * It wraps the client rather than the agent so every call is covered (turns, recaps, diary entries, vision on
 * the chat model) and a turn that hits the limit finishes on the fallback. A failure that is no outage
 * ([providerOutage]) reaches the caller.
 */
class FallbackLlmClient(
    private val primary: LlmClient,
    private val primaryLabel: String,
    private val fallback: LlmClient,
    private val fallbackLabel: String,
    private val fallbackModel: LlmModel,
    private val fallbackOptions: RequestOptions,
    private val clock: Clock = Clock.systemUTC(),
) : LlmClient {

    @Volatile
    private var primaryOutage: ProviderOutage? = null

    // past the deadline one call probes the primary; the rest stay on the fallback until it answers
    private val probing = AtomicBoolean(false)

    /** What answers while the primary is out, or `null` when it is the primary's turn. */
    val fallbackInUse: FallbackInUse?
        get() {
            val now = clock.instant()
            val outage = primaryOutage?.takeIf { it.until.isAfter(now) } ?: return null

            // only a provider-named deadline is worth telling people: others are just probe times, and an
            // expired sign-in stays expired however many pass.
            val primaryBackIn =
                outage.takeIf { it.deadlineNamed }?.let { JavaDuration.between(now, it.until).toKotlinDuration() }

            return FallbackInUse(fallbackModel.id, primaryBackIn)
        }

    override suspend fun complete(model: LlmModel, request: ChatRequest): Reply {
        val now = clock.instant()
        val known = primaryOutage

        if (known != null && known.until.isAfter(now)) return onFallback(request)
        if (known != null && !probing.compareAndSet(false, true)) return onFallback(request)

        if (known != null) log.info { "probing $primaryLabel again after its outage" }

        val reply =
            try {
                primary.complete(model, request).also { if (known != null) recovered() }
            } catch (e: Throwable) {
                e.rethrowIfCancellation()

                // counted from the failure: a call may take minutes to fail, longer than a passing outage lasts
                val failedAt = clock.instant()
                val outage = e.providerOutage(failedAt)

                if (outage == null) {
                    // some providers decline by failing the call rather than by a reply that says so
                    if (!request.options.fallBackOnRefusal || e.llmFailure(failedAt) != LlmFailure.ContentRefused) throw e

                    return onFallbackAfterRefusal(request, e.message?.collapseWhitespaceAndCap(LOG_REASON_MAX_CHARS))
                }

                primaryOutage = outage

                // the message carries the provider's body, often pretty-printed json: its first line alone is `{`
                log.warn {
                    "$primaryLabel is out for ${JavaDuration.between(failedAt, outage.until).toMinutes()}m: " +
                            "${e.message?.collapseWhitespaceAndCap(LOG_REASON_MAX_CHARS)}; answering from $fallbackLabel until then"
                }

                return onFallback(request)
            } finally {
                if (known != null) probing.set(false)
            }

        // a refusal says nothing about the primary being out, so the next call goes to it as usual
        if (reply.stopReason == StopReason.REFUSAL && request.options.fallBackOnRefusal)
            return onFallbackAfterRefusal(request, reply.refusal)

        return reply
    }

    override fun close() {
        primary.close()
        fallback.close()
    }

    private suspend fun onFallbackAfterRefusal(request: ChatRequest, reason: String?): Reply {
        log.warn { "$primaryLabel declined a call: ${reason ?: "no reason given"}; asking $fallbackLabel instead" }

        return onFallback(request)
    }

    // the fallback uses its own options but keeps what the caller asked of this call: the cache key (so it
    // builds a warm prefix per conversation too), whether to cache at all, and the call's own output ceiling.
    private suspend fun onFallback(request: ChatRequest): Reply {
        // a caller chose to send pictures by the primary's facts; a fallback that cannot see them would answer
        // about pictures it never saw
        check(fallbackModel.seesImages || request.messages.none { it.hasImages }) {
            "$primaryLabel is out and $fallbackLabel cannot see images; nothing was asked"
        }

        val asked = request.options

        val options =
            fallbackOptions.copy(
                promptCacheKey =
                    fallbackOptions.promptCacheKey?.let { own ->
                        // a primary without keys still says which conversation it is
                        asked.promptCacheKey ?: asked.conversationTag?.let { "$own-$it" } ?: own
                    },
                cachePrompt = asked.cachePrompt,
                maxOutputTokens = asked.maxOutputTokens ?: fallbackOptions.maxOutputTokens,
            )

        return fallback.complete(fallbackModel, request.copy(options = options))
    }

    private fun recovered() {
        primaryOutage = null
        log.info { "$primaryLabel is back; $fallbackLabel stands down" }
    }

    private companion object {
        const val LOG_REASON_MAX_CHARS = 600

        val log = KotlinLogging.logger {}
    }
}
