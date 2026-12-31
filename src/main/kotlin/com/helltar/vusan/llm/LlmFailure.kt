package com.helltar.vusan.llm

import com.helltar.vusan.llm.codex.CodexAuthException
import java.time.Instant
import java.time.Duration as JavaDuration
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration
import kotlin.time.toKotlinDuration

/**
 * What a failed model call means, read once from the provider's status and kept body. Providers explain
 * refusals in prose that varies by endpoint and vendor, so most rules match the body. The repeat, the
 * fallback and the reply a person gets all read this one verdict, so a phrase learned for one cannot be
 * missed by another.
 */
sealed interface LlmFailure {

    /** The request itself was refused for its content. It usually repeats on any provider; only rewording helps. */
    data object ContentRefused : LlmFailure

    /** A spent allowance (a plan's usage, credits, a budget), lifting after [resetsIn] where the body says. */
    data class AllowanceSpent(val resetsIn: Duration?) : LlmFailure

    /** The sign-in or the key is dead: expired, revoked, or never there. */
    data object SignInRequired : LlmFailure

    /** The plan may not use the model any more: lapsed, or the model retired from it. */
    data object ModelNotInPlan : LlmFailure

    /** The request does not fit the model's window. */
    data object ContextOverflow : LlmFailure

    /** A rate limit or an overload: the provider asks to back off. */
    data object Overloaded : LlmFailure

    /** The provider broke on its side. */
    data object ServerError : LlmFailure

    /** No answer to read a status from: a timeout, a dropped connection, an unresolvable name. */
    data object NoAnswer : LlmFailure

    /** A provider error nothing above explains, most likely the bot's own request. */
    data object Unexplained : LlmFailure
}

// 429 (rate limit) and 503 or 529 (overloaded) ask us to back off
private val OVERLOADED_STATUSES = setOf(429, 503, 529)

private val SERVER_ERROR_STATUSES = setOf(500, 502, 504)

// a stream that failed on the way answered 200 long before, so there only the error it ended in tells these apart
private val STREAM_OVERLOADED_REGEX =
    Regex("overloaded|rate_limit|too_many_requests|resource_exhausted|unavailable", RegexOption.IGNORE_CASE)

private val STREAM_SERVER_ERROR_REGEX =
    Regex("""server_error|api_error|internal_error|"code"\s*:\s*"internal"""", RegexOption.IGNORE_CASE)

private val CONTEXT_OVERFLOW_REGEX =
    Regex(
        "context[_ ]length|context window|maximum context|too many (input )?tokens|" +
                "prompt is too long|input is too long",
        RegexOption.IGNORE_CASE,
    )

// a spent allowance (Codex usage, xAI credits) is reported in the body, not the status: a plain 429 is a rate
// limit retrying fixes, these mean "come back later". xAI sends a 402 on an API key and a 403 on a Grok
// subscription; openrouter a 403 naming the reset for a key's spending limit or budget.
private val ALLOWANCE_SPENT_REGEX =
    Regex(
        "usage_limit_reached|usage limit reached|usage_not_included|quota_exceeded|" +
                "insufficient_quota|exceeded your current quota|spending-limit|run out of credits|" +
                "key limit exceeded|budget limit exceeded",
        RegexOption.IGNORE_CASE,
    )

// a ChatGPT plan that may no longer use the model gets a 400 naming it, and so does every call until the plan
// or the model changes.
private val MODEL_NOT_IN_PLAN_REGEX =
    Regex("not supported when using codex with a chatgpt account", RegexOption.IGNORE_CASE)

// 402 is a spent allowance on any provider, whatever the body says
private const val PAYMENT_REQUIRED = 402

// a 403 alone says nothing about the sign-in: an unserved region, a model the key may not use, a cloudflare
// challenge on the codex backend
private val UNAUTHORIZED_REGEX =
    Regex("missing_authorization_header|token_expired|invalid_api_key|authentication_error|unauthorized", RegexOption.IGNORE_CASE)

// a content-policy refusal of the request itself, reported in the body under any status (a flagged stream
// even comes back 200)
private val CONTENT_REFUSED_REGEX =
    Regex(
        "cyber_policy|content[_ ]policy|content[_ ]filter|moderation|invalid_prompt|" +
                "prohibited_content|safety system|safety filter|was flagged",
        RegexOption.IGNORE_CASE,
    )

/** The provider failure anywhere in [this]'s cause chain. */
internal fun Throwable.providerError(): LlmException? =
    generateSequence(this) { it.cause }.filterIsInstance<LlmException>().firstOrNull()

/** What this failure means, or `null` when it is not the provider's. */
fun Throwable.llmFailure(now: Instant = Instant.now()): LlmFailure? {
    if (generateSequence(this) { it.cause }.any { it is CodexAuthException }) return LlmFailure.SignInRequired

    val error = providerError() ?: return null
    val text = error.body.orEmpty()

    return when {
        CONTENT_REFUSED_REGEX.containsMatchIn(text) -> LlmFailure.ContentRefused
        error.status == PAYMENT_REQUIRED || ALLOWANCE_SPENT_REGEX.containsMatchIn(text) -> LlmFailure.AllowanceSpent(usageLimitResetIn(text, now))
        error.status == 401 || UNAUTHORIZED_REGEX.containsMatchIn(text) -> LlmFailure.SignInRequired
        MODEL_NOT_IN_PLAN_REGEX.containsMatchIn(text) -> LlmFailure.ModelNotInPlan
        CONTEXT_OVERFLOW_REGEX.containsMatchIn(text) -> LlmFailure.ContextOverflow
        error.status in OVERLOADED_STATUSES -> LlmFailure.Overloaded
        error.status in SERVER_ERROR_STATUSES -> LlmFailure.ServerError
        error.status == null -> LlmFailure.NoAnswer
        error.status == STREAM_ERROR_STATUS && STREAM_OVERLOADED_REGEX.containsMatchIn(text) -> LlmFailure.Overloaded
        error.status == STREAM_ERROR_STATUS && STREAM_SERVER_ERROR_REGEX.containsMatchIn(text) -> LlmFailure.ServerError
        else -> LlmFailure.Unexplained
    }
}

internal fun Throwable.isContextOverflow(): Boolean =
    llmFailure() == LlmFailure.ContextOverflow

/**
 * How long the provider behind [this] is out, or `null` when the failure is not the provider's.
 *
 * A spent allowance, a dead sign-in or a model outside the plan refuse every call until something outside the
 * bot changes, so they keep the provider out until the deadline the body names, or [DEFAULT_PROVIDER_OUTAGE].
 * A rate limit, an overload, a server error that outlasted its retries or a call that got no answer usually
 * pass within minutes, so they keep it out for [TRANSIENT_OUTAGE]: long enough that a blip does not flip
 * calls back and forth, short enough not to pay for the fallback after it. A content refusal is no outage: it
 * repeats on any provider.
 */
internal fun Throwable.providerOutage(now: Instant = Instant.now()): ProviderOutage? =
    when (val failure = llmFailure(now)) {
        is LlmFailure.AllowanceSpent ->
            failure.resetsIn?.let { now.outageFor(it, deadlineNamed = true) } ?: now.outageFor(DEFAULT_PROVIDER_OUTAGE)

        LlmFailure.SignInRequired, LlmFailure.ModelNotInPlan -> now.outageFor(DEFAULT_PROVIDER_OUTAGE)
        LlmFailure.Overloaded, LlmFailure.ServerError, LlmFailure.NoAnswer -> now.outageFor(TRANSIENT_OUTAGE)
        LlmFailure.ContentRefused, LlmFailure.ContextOverflow, LlmFailure.Unexplained, null -> null
    }

// a spent subscription says when it lifts, as a countdown or a deadline (epoch seconds, or an ISO instant on
// openrouter), in JSON or flattened `key=value` lines, so both spellings match.
private val RESETS_IN_REGEX = Regex(""""?resets_in_seconds"?\s*[:=]\s*"?(\d+)""")
private val RESETS_AT_INSTANT_REGEX = Regex(""""?resets_at"?\s*[:=]\s*"?(\d{4}-\d{2}-\d{2}T[\d:.]+Z)""")
private val RESETS_AT_REGEX = Regex(""""?resets_at"?\s*[:=]\s*"?(\d+)""")

// no real window is longer, so a larger value is malformed (milliseconds read as seconds, say) and the reply
// says "later" instead of quoting a fake wait.
private val MAX_USAGE_LIMIT_RESET = 7.days

/** How long until the spent subscription lifts, or `null` when the body does not say. */
internal fun usageLimitResetIn(providerError: String, now: Instant = Instant.now()): Duration? =
    (RESETS_IN_REGEX.longIn(providerError)?.seconds
        ?: RESETS_AT_INSTANT_REGEX.instantIn(providerError)?.let { JavaDuration.between(now, it).toKotlinDuration() }
        ?: RESETS_AT_REGEX.longIn(providerError)?.let { (it - now.epochSecond).seconds })
        ?.takeIf { it.isPositive() && it <= MAX_USAGE_LIMIT_RESET }

private fun Regex.longIn(text: String): Long? =
    find(text)?.groupValues?.get(1)?.toLongOrNull()

private fun Regex.instantIn(text: String): Instant? =
    find(text)?.groupValues?.get(1)?.let { runCatching { Instant.parse(it) }.getOrNull() }

private fun Instant.outageFor(duration: Duration, deadlineNamed: Boolean = false): ProviderOutage =
    ProviderOutage(plus(duration.toJavaDuration()), deadlineNamed)

private val DEFAULT_PROVIDER_OUTAGE = 30.minutes
private val TRANSIENT_OUTAGE = 2.minutes
