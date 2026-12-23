package com.helltar.vusan.agent

import com.helltar.vusan.i18n.EnglishMessages
import com.helltar.vusan.request.Language
import com.helltar.vusan.i18n.Messages
import com.helltar.vusan.llm.LlmException
import com.helltar.vusan.llm.isContextOverflow
import com.helltar.vusan.llm.llmFailure
import com.helltar.vusan.llm.providerError
import com.helltar.vusan.llm.providerOutage
import com.helltar.vusan.llm.usageLimitResetIn
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class ProviderErrorReplyTest {

    private val now = Instant.ofEpochSecond(1_000_000)

    // a spent ChatGPT subscription: a 429 whose body, not status, says it is a limit to wait out rather than
    // a rate limit to retry.
    private val usageLimitBody =
        """
        error.message=The usage limit has been reached
        error.plan_type=plus
        error.resets_at=1000900
        error.resets_in_seconds=600
        error.type=usage_limit_reached
        """.trimIndent()

    private fun error(status: Int?, body: String) = LlmException("OpenAI", status, body)

    @Test
    fun `a provider error is found wherever it sits in the cause chain`() {
        val failure = IllegalStateException("turn failed", error(429, usageLimitBody))

        assertEquals(429, failure.providerError()?.status)
        assertTrue("usage_limit_reached" in assertNotNull(failure.providerError()).message.orEmpty())
    }

    @Test
    fun `a plain failure carries no provider error`() {
        assertNull(IllegalStateException("no route to host").providerError())
    }

    @Test
    fun `a spent subscription is answered with the wait it reported`() {
        val reply = EnglishMessages.failureReply(error(429, usageLimitBody).llmFailure(now))

        assertEquals("Usage limit reached, resets in about 10min, try again then", reply)
    }

    @Test
    fun `a spent subscription without a reset time stays vague`() {
        val reply = EnglishMessages.failureReply(error(429, "insufficient_quota").llmFailure(now))

        assertEquals(EnglishMessages.subscriptionLimitReply(null), reply)
        assertTrue("try again later" in reply, reply)
    }

    @Test
    fun `every language answers a spent subscription both ways`() {
        Language.entries.forEach { language ->
            val messages = Messages.of(language)

            assertTrue(messages.subscriptionLimitReply(null).isNotBlank(), "$language")
            assertTrue(messages.subscriptionLimitReply(90.minutes).isNotBlank(), "$language")
        }
    }

    @Test
    fun `an ordinary rate limit and an overloaded server ask for a retry instead`() {
        assertEquals(EnglishMessages.overloadedReply, EnglishMessages.failureReply(error(429, "rate_limit_exceeded").llmFailure(now)))
        assertEquals(EnglishMessages.overloadedReply, EnglishMessages.failureReply(error(529, """{"type":"overloaded_error"}""").llmFailure(now)))
    }

    // a stream has answered 200 by the time it fails, so only the error it ends in says why
    @Test
    fun `a stream that failed on the way is an outage like any other`() {
        val overloaded = error(200, """{"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}""")
        val broken = error(200, """{"type":"error","error":{"type":"api_error","message":"Internal server error"}}""")
        val limited = error(200, """{"code":"rate_limit_exceeded","message":"slow down"}""")
        val unknown = error(200, """{"type":"error","error":{"type":"invalid_request_error"}}""")

        assertEquals(EnglishMessages.overloadedReply, EnglishMessages.failureReply(overloaded.llmFailure(now)))
        assertEquals(EnglishMessages.overloadedReply, EnglishMessages.failureReply(limited.llmFailure(now)))
        listOf(overloaded, broken, limited).forEach { assertNotNull(it.providerOutage(now)) }
        assertNull(unknown.providerOutage(now))
    }

    @Test
    fun `an expired key asks for a new sign-in`() {
        assertEquals(EnglishMessages.signInRequiredReply, EnglishMessages.failureReply(error(401, "token_expired").llmFailure(now)))
        assertEquals(EnglishMessages.signInRequiredReply, EnglishMessages.failureReply(error(401, "").llmFailure(now)))
    }

    // an unserved region or a model the key may not use is not a dead sign-in
    @Test
    fun `a forbidden request is not taken for a dead sign-in`() {
        val forbidden = error(403, """{"error":{"type":"permission_error"}}""")

        assertEquals(EnglishMessages.fallbackErrorReply, EnglishMessages.failureReply(forbidden.llmFailure(now)))
        assertNull(forbidden.providerOutage(now))
    }

    // a refusal is no outage: the streaming endpoint answers 200 with the refusal in the body, and only its
    // code says the turn is over.
    @Test
    fun `a request the provider refused on policy says so`() {
        val body =
            """{"type":"error","error":{"type":"invalid_request","code":"cyber_policy",""" +
                    """"message":"This request was flagged as a security risk. Try rephrasing it."}}"""

        assertEquals(EnglishMessages.contentPolicyReply, EnglishMessages.failureReply(error(200, body).llmFailure(now)))
    }

    @Test
    fun `a moderation refusal on any provider reads the same`() {
        assertEquals(EnglishMessages.contentPolicyReply, EnglishMessages.failureReply(error(400, "content_policy_violation").llmFailure(now)))
    }

    @Test
    fun `every language answers a policy refusal`() {
        Language.entries.forEach { language ->
            assertTrue(Messages.of(language).contentPolicyReply.isNotBlank(), "$language")
        }
    }

    @Test
    fun `an unrecognized provider error falls back`() {
        assertEquals(EnglishMessages.fallbackErrorReply, EnglishMessages.failureReply(error(500, "server_error").llmFailure(now)))
    }

    @Test
    fun `a context overflow is recognized by what the provider says`() {
        assertTrue(error(400, "This model's maximum context length is 128000 tokens").isContextOverflow())
        assertTrue(error(400, """{"error":{"message":"prompt is too long: 1050000 tokens"}}""").isContextOverflow())
        assertTrue(!error(400, "unknown parameter").isContextOverflow())
    }

    @Test
    fun `an outage is read off the status and the body`() {
        assertNull(error(400, "content_policy_violation").providerOutage(now), "a refusal repeats on any provider")
        assertNull(error(400, "unknown parameter").providerOutage(now), "a bad request is the bot's own")

        val spent = assertNotNull(error(429, usageLimitBody).providerOutage(now))
        assertEquals(now.plusSeconds(600), spent.until)
        assertTrue(spent.deadlineNamed)

        // xai's answer on 2026-10-22 once the account's credits ran out
        val paymentRequired = error(402, """{"code":"personal-team-blocked:spending-limit","error":"You have run out of credits or need a Grok subscription."}""")
        assertEquals(now.plusSeconds(1800), assertNotNull(paymentRequired.providerOutage(now)).until)
        assertEquals(EnglishMessages.subscriptionLimitReply(null), EnglishMessages.failureReply(paymentRequired.llmFailure(now)))
        assertNotNull(error(403, "You have run out of credits").providerOutage(now), "the same words behind a 403")

        val rateLimited = assertNotNull(error(429, "rate_limit_exceeded").providerOutage(now))
        assertEquals(now.plusSeconds(120), rateLimited.until)
        assertTrue(!rateLimited.deadlineNamed)

        val unanswered = assertNotNull(error(null, "connection reset").providerOutage(now))
        assertEquals(now.plusSeconds(120), unanswered.until)

        // the client already retried, so every attempt failed
        for (status in listOf(500, 502, 504)) {
            assertEquals(now.plusSeconds(120), assertNotNull(error(status, "server_error").providerOutage(now)).until)
        }

        val signedOut = assertNotNull(error(401, "token_expired").providerOutage(now))
        assertEquals(now.plusSeconds(1800), signedOut.until)

        val lapsedPlan =
            error(400, """{"detail":"The 'some-model' model is not supported when using Codex with a ChatGPT account."}""")
        val outOfPlan = assertNotNull(lapsedPlan.providerOutage(now), "a model the plan lost is not the bot's own error")
        assertEquals(now.plusSeconds(1800), outOfPlan.until)
        assertTrue(!outOfPlan.deadlineNamed)
    }

    // openrouter's documented shape for a key's limit and a budget over it, an ISO deadline in both places
    @Test
    fun `an openrouter key or budget limit is a spent allowance until the deadline it names`() {
        val keyLimit =
            error(
                403,
                """{"error":{"message":"Key limit exceeded (daily limit). $10.00 of $10.00 used; resets 1970-01-12T14:00:00.000Z.","code":403,""" +
                        """"metadata":{"limit_source":"openrouter_key_limit","resets_at":"1970-01-12T14:00:00.000Z"}}}""",
            )

        val spent = assertNotNull(keyLimit.providerOutage(now))
        assertEquals(now.plusSeconds(800), spent.until)
        assertTrue(spent.deadlineNamed)
        assertEquals(EnglishMessages.subscriptionLimitReply(800.seconds), EnglishMessages.failureReply(keyLimit.llmFailure(now)))

        val budget = error(403, """{"error":{"message":"Budget limit exceeded (monthly limit). Contact your org admin.","code":403}}""")
        assertEquals(now.plusSeconds(1800), assertNotNull(budget.providerOutage(now)).until, "no deadline, so the default wait")
    }

    @Test
    fun `the reset countdown wins over the deadline`() {
        assertEquals(600.seconds, usageLimitResetIn(usageLimitBody, now))
    }

    @Test
    fun `a json body spells the reset the same way`() {
        val body = """{"error":{"type":"usage_limit_reached","resets_in_seconds":7200,"resets_at":1000900}}"""

        assertEquals(7200.seconds, usageLimitResetIn(body, now))
    }

    @Test
    fun `an epoch deadline is read as the remaining wait`() {
        assertEquals(900.seconds, usageLimitResetIn("error.resets_at=1000900", now))
    }

    @Test
    fun `a deadline already in the past is no wait at all`() {
        assertNull(usageLimitResetIn("error.resets_at=999000", now))
    }

    @Test
    fun `an implausible deadline is ignored`() {
        // milliseconds misread as seconds would promise a wait of decades
        assertNull(usageLimitResetIn("error.resets_in_seconds=1700000000", now))
    }

    @Test
    fun `a reset the backend left empty yields no wait`() {
        val body = "error.resets_at=<null>\nerror.resets_in_seconds=<null>\nerror.type=usage_limit_reached"

        assertNull(usageLimitResetIn(body, now))
        assertEquals(EnglishMessages.subscriptionLimitReply(null), EnglishMessages.failureReply(error(429, body).llmFailure(now)))
    }

    @Test
    fun `a body that says nothing about the reset yields no wait`() {
        assertNull(usageLimitResetIn("usage_limit_reached", now))
    }
}
