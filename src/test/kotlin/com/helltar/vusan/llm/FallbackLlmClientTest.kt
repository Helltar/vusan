package com.helltar.vusan.llm

import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toJavaDuration

private val PRIMARY_MODEL = LlmModel("gpt-5.6-sol", 1_050_000)
private val FALLBACK_MODEL = LlmModel("claude-opus-5-5", 1_000_000)
private val FALLBACK_OPTIONS = RequestOptions(reasoningEffort = ReasoningEffort.HIGH)

private const val USAGE_LIMIT_BODY = """{"error":{"type":"usage_limit_reached","resets_in_seconds":7200}}"""

class FallbackLlmClientTest {

    private val start: Instant = Instant.parse("2026-09-17T10:00:00Z")

    private class TickingClock(var now: Instant) : Clock() {
        override fun instant(): Instant = now
        override fun getZone(): ZoneOffset = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
    }

    private class Scripted(private val reply: String, var failWith: Throwable? = null) : LlmClient {

        val calls = mutableListOf<Pair<ChatRequest, LlmModel>>()

        override suspend fun complete(model: LlmModel, request: ChatRequest): Reply {
            calls += request to model
            failWith?.let { throw it }

            return textReply(reply)
        }
    }

    private class Refusing : LlmClient {

        var calls = 0

        override suspend fun complete(model: LlmModel, request: ChatRequest): Reply {
            calls++

            return Reply(Message.Assistant(emptyList()), StopReason.REFUSAL, refusal = "cyber")
        }
    }

    @Test
    fun `a refusal is asked again of the fallback when the call allows it, and the primary stays in use`() = runBlocking {
        val primary = Refusing()
        val fallback = Scripted("from fallback")
        val client = FallbackLlmClient(primary, "a", fallback, "b", FALLBACK_MODEL, FALLBACK_OPTIONS, TickingClock(start))
        val allowing = ChatRequest(listOf(Message.User("hi")), options = RequestOptions(fallBackOnRefusal = true))

        assertEquals("from fallback", client.complete(PRIMARY_MODEL, allowing).message.text)
        assertEquals(FALLBACK_MODEL, fallback.calls.single().second)
        assertNull(client.fallbackInUse)

        client.complete(PRIMARY_MODEL, allowing)

        assertEquals(2, primary.calls)
    }

    @Test
    fun `a refusal reaches the caller when the call does not allow a second opinion`() = runBlocking {
        val fallback = Scripted("from fallback")
        val client = FallbackLlmClient(Refusing(), "a", fallback, "b", FALLBACK_MODEL, FALLBACK_OPTIONS, TickingClock(start))

        assertEquals(StopReason.REFUSAL, client.complete(PRIMARY_MODEL, request()).stopReason)
        assertTrue(fallback.calls.isEmpty())
    }

    private fun client(primary: Scripted, fallback: Scripted, clock: Clock) =
        FallbackLlmClient(primary, "subscription", fallback, "api key", FALLBACK_MODEL, FALLBACK_OPTIONS, clock)

    private fun request(cacheKey: String? = "vusan-abc") = ChatRequest(listOf(Message.User("hi")), options = RequestOptions(promptCacheKey = cacheKey))

    @Test
    fun `a spent subscription hands the same call to the fallback with its own model and options`() = runBlocking {
        val primary = Scripted("from primary", failWith = LlmException("Codex", 429, USAGE_LIMIT_BODY))
        val fallback = Scripted("from fallback")
        val client = client(primary, fallback, TickingClock(start))

        val reply = client.complete(PRIMARY_MODEL, request())

        assertEquals("from fallback", reply.message.text)
        assertEquals(FALLBACK_MODEL, fallback.calls.single().second)
        assertEquals(ReasoningEffort.HIGH, fallback.calls.single().first.options.reasoningEffort)
        assertNull(fallback.calls.single().first.options.promptCacheKey, "a fallback that keeps no key is not handed one")
    }

    @Test
    fun `a picture is not handed to a fallback that cannot see it`() = runBlocking {
        val primary = Scripted("from primary", failWith = LlmException("Codex", 429, USAGE_LIMIT_BODY))
        val fallback = Scripted("from fallback")
        val blind = FallbackLlmClient(primary, "a", fallback, "b", FALLBACK_MODEL.copy(seesImages = false), FALLBACK_OPTIONS, TickingClock(start))
        val picture = ChatRequest(listOf(Message.User(listOf(Part.Text("what is this"), Part.Image(ByteArray(1), "image/png")))))

        assertFailsWith<IllegalStateException> { blind.complete(PRIMARY_MODEL, picture) }
        assertTrue(fallback.calls.isEmpty())

        // the outage stands, and words alone still go to the fallback
        assertEquals("from fallback", blind.complete(PRIMARY_MODEL, request()).message.text)
    }

    @Test
    fun `the conversation's cache key travels to a fallback that keeps one`() = runBlocking {
        val primary = Scripted("x", failWith = LlmException("Codex", 429, USAGE_LIMIT_BODY))
        val fallback = Scripted("y")
        val client = FallbackLlmClient(primary, "a", fallback, "b", PRIMARY_MODEL, RequestOptions(promptCacheKey = "vusan"), TickingClock(start))

        client.complete(PRIMARY_MODEL, request("vusan-abc"))

        assertEquals("vusan-abc", fallback.calls.single().first.options.promptCacheKey)
    }

    @Test
    fun `a primary that takes no key still leaves each conversation its own on the fallback`() = runBlocking {
        val primary = Scripted("x", failWith = LlmException("Anthropic", 529, "overloaded_error"))
        val fallback = Scripted("y")
        val client = FallbackLlmClient(primary, "a", fallback, "b", PRIMARY_MODEL, RequestOptions(promptCacheKey = "vusan"), TickingClock(start))

        listOf("5@5", "6@6").forEach {
            client.complete(PRIMARY_MODEL, ChatRequest(listOf(Message.User("hi")), options = RequestOptions().forConversation(it)))
        }

        val keys = fallback.calls.map { it.first.options.promptCacheKey }
        assertEquals(listOf("5@5", "6@6").map { RequestOptions(promptCacheKey = "vusan").forConversation(it).promptCacheKey }, keys)
    }

    // a recap asks for no caching and a call may cap its own output; the fallback's options must undo neither
    @Test
    fun `what the caller asked of one call reaches the fallback`() = runBlocking {
        val primary = Scripted("x", failWith = LlmException("Codex", 429, USAGE_LIMIT_BODY))
        val fallback = Scripted("y")

        client(primary, fallback, TickingClock(start))
            .complete(PRIMARY_MODEL, ChatRequest(listOf(Message.User("hi")), options = RequestOptions(cachePrompt = false, maxOutputTokens = 300)))

        val options = fallback.calls.single().first.options
        assertFalse(options.cachePrompt)
        assertEquals(300, options.maxOutputTokens)
        assertEquals(ReasoningEffort.HIGH, options.reasoningEffort, "the effort stays the fallback's own")
    }

    @Test
    fun `the primary is left alone until the deadline it named, then probed once`() = runBlocking {
        val clock = TickingClock(start)
        val primary = Scripted("from primary", failWith = LlmException("Codex", 429, USAGE_LIMIT_BODY))
        val fallback = Scripted("from fallback")
        val client = client(primary, fallback, clock)

        client.complete(PRIMARY_MODEL, request())
        clock.now = start.plus(1.hours.toJavaDuration())
        client.complete(PRIMARY_MODEL, request())
        assertEquals(1, primary.calls.size, "the primary is not asked while it is out")
        assertEquals(2, fallback.calls.size)

        val inUse = assertNotNull(client.fallbackInUse)
        assertEquals(FALLBACK_MODEL.id, inUse.model)
        assertEquals(1.hours, inUse.primaryBackIn)

        primary.failWith = null
        clock.now = start.plus(2.hours.toJavaDuration()).plusSeconds(1)
        assertEquals("from primary", client.complete(PRIMARY_MODEL, request()).message.text)
        assertNull(client.fallbackInUse)
    }

    @Test
    fun `a moment's rate limit hands the call over and keeps the primary out for minutes, not hours`() = runBlocking {
        val clock = TickingClock(start)
        val primary = Scripted("from primary", failWith = LlmException("OpenAI", 429, "rate limit exceeded"))
        val fallback = Scripted("from fallback")
        val client = client(primary, fallback, clock)

        assertEquals("from fallback", client.complete(PRIMARY_MODEL, request()).message.text)
        assertNull(client.fallbackInUse?.primaryBackIn, "a deadline the provider did not name is not repeated to anybody")

        primary.failWith = null
        clock.now = start.plus(3.minutes.toJavaDuration())
        assertEquals("from primary", client.complete(PRIMARY_MODEL, request()).message.text)
    }

    // a timed-out call fails five minutes after it began, longer than the outage lasts
    @Test
    fun `an outage counts from the failure, not from when the call was made`() = runBlocking {
        val clock = TickingClock(start)
        var calls = 0

        val slow =
            object : LlmClient {
                override suspend fun complete(model: LlmModel, request: ChatRequest): Reply {
                    calls++
                    clock.now = clock.now.plusSeconds(300)
                    throw LlmException("OpenAI", null, "timed out")
                }
            }

        val client = FallbackLlmClient(slow, "a", Scripted("from fallback"), "b", FALLBACK_MODEL, FALLBACK_OPTIONS, clock)

        client.complete(PRIMARY_MODEL, request())
        client.complete(PRIMARY_MODEL, request())

        assertEquals(1, calls)
    }

    @Test
    fun `a call that never got an answer counts the same way`() = runBlocking {
        val primary = Scripted("x", failWith = LlmException("OpenAI", null, "connection reset"))
        val fallback = Scripted("from fallback")

        assertEquals("from fallback", client(primary, fallback, TickingClock(start)).complete(PRIMARY_MODEL, request()).message.text)
    }

    @Test
    fun `a content refusal is not an outage and reaches the caller`() = runBlocking {
        val primary = Scripted("x", failWith = LlmException("OpenAI", 400, """{"error":{"code":"content_policy_violation"}}"""))
        val fallback = Scripted("from fallback")
        val client = client(primary, fallback, TickingClock(start))

        assertFailsWith<LlmException> { client.complete(PRIMARY_MODEL, request()) }
        assertTrue(fallback.calls.isEmpty())
        assertFalse(client.fallbackInUse != null)
    }

    @Test
    fun `a refusal that fails the call is asked again of the fallback when the call allows it`() = runBlocking {
        val body = """{"type":"error","error":{"message":"Invalid prompt: your prompt was flagged","code":"invalid_prompt"}}"""
        val primary = Scripted("x", failWith = LlmException("Codex", 200, body))
        val fallback = Scripted("from fallback")
        val client = client(primary, fallback, TickingClock(start))
        val allowing = ChatRequest(listOf(Message.User("hi")), options = RequestOptions(fallBackOnRefusal = true))

        assertEquals("from fallback", client.complete(PRIMARY_MODEL, allowing).message.text)
        assertNull(client.fallbackInUse)

        client.complete(PRIMARY_MODEL, allowing)

        assertEquals(2, primary.calls.size)
    }

    @Test
    fun `a failure that is not the provider's reaches the caller too`() = runBlocking {
        val primary = Scripted("x", failWith = IllegalStateException("a bug"))
        val fallback = Scripted("from fallback")

        assertFailsWith<IllegalStateException> { client(primary, fallback, TickingClock(start)).complete(PRIMARY_MODEL, request()) }
        assertTrue(fallback.calls.isEmpty())
    }
}
