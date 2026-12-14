package com.helltar.vusan.config.llm

import com.helltar.vusan.infra.Http
import com.helltar.vusan.llm.ChatRequest
import com.helltar.vusan.llm.Message
import com.helltar.vusan.llm.Part
import com.helltar.vusan.llm.ReasoningEffort
import com.helltar.vusan.llm.RequestOptions
import com.helltar.vusan.llm.ToolDefinition
import com.helltar.vusan.llm.ToolResult
import com.helltar.vusan.llm.anthropic.messageEventStream
import com.helltar.vusan.llm.openai.OpenAiEndpoint
import com.helltar.vusan.llm.codex.CODEX_BACKEND_BASE_URL
import com.helltar.vusan.llm.codex.CodexAuthStore
import com.helltar.vusan.llm.codex.codexRoutingHint
import io.ktor.client.*
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private const val RESPONSES_REPLY =
    """{"id":"r","object":"response","status":"completed","model":"gpt-5.6-sol","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"ok"}]}],"usage":{"input_tokens":1,"output_tokens":1}}"""

private const val COMPLETION_REPLY =
    """{"id":"c","object":"chat.completion","model":"m","choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"ok"}}],"usage":{"prompt_tokens":1,"completion_tokens":1}}"""

private const val ANTHROPIC_REPLY =
    """{"id":"m","type":"message","role":"assistant","model":"claude-opus-5-5","content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn","usage":{"input_tokens":1,"output_tokens":1}}"""

private const val CODEX_STREAM =
    """data: {"type":"response.output_item.done","item":{"type":"message","role":"assistant","content":[{"type":"output_text","text":"ok"}]}}""" + "\n\n" +
            """data: {"type":"response.completed","response":{"id":"r","status":"completed","model":"gpt-5.6-terra","output":[],"usage":{"input_tokens":1,"output_tokens":1}}}""" + "\n\n"

/**
 * What each provider's runtime puts on the wire, read off a mock engine: the resolver's choices matter only
 * as the request they produce.
 */
class LlmRuntimeTest {

    private class Wire(val url: String, val headers: Headers, val body: JsonObject)

    private val sent = mutableListOf<Wire>()

    private val tool = ToolDefinition("lookUp", "Looks up.", buildJsonObject { put("type", "object") })

    private fun http(reply: String, contentType: String = ContentType.Application.Json.toString()): HttpClient =
        HttpClient(
            MockEngine { request ->
                sent += Wire(request.url.toString(), request.headers, Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject)
                respond(reply, headers = headersOf(HttpHeaders.ContentType, contentType))
            },
        )

    private fun request(options: RequestOptions, tools: List<ToolDefinition> = listOf(tool)) =
        ChatRequest(listOf(Message.System("stable instructions"), Message.User("current request")), tools, options)

    private fun openAi(model: String = "gpt-5.6-sol", effort: ReasoningEffort? = null, window: Long? = null) =
        LlmProviderConfig.OpenAi(apiKey = "key", model = model, reasoningEffort = effort, requestTimeout = TIMEOUT, contextWindowTokens = window)

    private fun anthropic(model: String = "claude-opus-5-5", effort: ReasoningEffort? = null, window: Long? = null) =
        LlmProviderConfig.Anthropic(apiKey = "key", model = model, reasoningEffort = effort, requestTimeout = TIMEOUT, contextWindowTokens = window)

    private fun compatible(baseUrl: String = "https://example.test", endpoint: OpenAiEndpoint = OpenAiEndpoint.COMPLETIONS, effort: ReasoningEffort? = null, window: Long? = null) =
        LlmProviderConfig.OpenAiCompatible(baseUrl = baseUrl, apiKey = "key", model = "deepseek-chat", endpoint = endpoint, reasoningEffort = effort, requestTimeout = TIMEOUT, contextWindowTokens = window)

    private fun codex(effort: ReasoningEffort? = null, verbosity: String? = null, tier: ServiceTier? = null, vision: Boolean = true, window: Long? = null) =
        LlmProviderConfig.Codex(model = "gpt-5.6-terra", reasoningEffort = effort, serviceTier = tier, verbosity = verbosity, seesImages = vision, requestTimeout = TIMEOUT, contextWindowTokens = window)

    private fun openRouter(model: String, effort: ReasoningEffort? = null) =
        LlmProviderConfig.OpenRouter(apiKey = "key", model = model, reasoningEffort = effort, requestTimeout = TIMEOUT)

    private fun xai(effort: ReasoningEffort? = null, window: Long? = null) =
        LlmProviderConfig.Xai(apiKey = "key", model = "grok-4.7", reasoningEffort = effort, requestTimeout = TIMEOUT, contextWindowTokens = window)

    private fun deepSeek(model: String = "deepseek-flash", effort: ReasoningEffort? = null) =
        LlmProviderConfig.DeepSeek(apiKey = "key", model = model, reasoningEffort = effort, requestTimeout = TIMEOUT)

    private fun google(model: String = "gemini-4-neon", effort: ReasoningEffort? = null) =
        LlmProviderConfig.Google(apiKey = "key", model = model, reasoningEffort = effort, requestTimeout = TIMEOUT)

    private fun codexAuth() = CodexAuthStore(Http.createClient(MockEngine { error("no refresh expected") }))

    // --- openai ---

    @Test
    fun `an openai runtime speaks responses with its own cache key, stateless reasoning and the effort`() = runBlocking {
        val runtime = resolveLlmRuntime(openAi(effort = ReasoningEffort.XHIGH), http = http(RESPONSES_REPLY))

        assertEquals("OpenAI", runtime.providerLabel)
        assertEquals(1_050_000, runtime.model.contextWindowTokens)
        assertTrue(runtime.model.seesImages)
        assertEquals("xhigh", runtime.reasoningEffort)

        runtime.client.complete(runtime.model, request(runtime.chatOptions))

        val wire = sent.single()
        assertEquals("https://api.openai.com/v1/responses", wire.url)
        assertEquals("Bearer key", wire.headers["Authorization"])
        assertEquals("vusan", wire.body.getValue("prompt_cache_key").jsonPrimitive.content)
        assertEquals("xhigh", wire.body.getValue("reasoning").jsonObject.getValue("effort").jsonPrimitive.content)
        assertEquals(false, wire.body.getValue("store").jsonPrimitive.content.toBoolean())
        assertEquals("implicit", wire.body.getValue("prompt_cache_options").jsonObject.getValue("mode").jsonPrimitive.content)
    }

    @Test
    fun `the recap keeps its own key and asks for no caching`() = runBlocking {
        val runtime = resolveLlmRuntime(openAi(), http = http(RESPONSES_REPLY))

        runtime.client.complete(runtime.model, request(runtime.compactionOptions, tools = emptyList()))

        val body = sent.single().body
        assertEquals("vusan-recap", body.getValue("prompt_cache_key").jsonPrimitive.content)
        assertEquals("explicit", body.getValue("prompt_cache_options").jsonObject.getValue("mode").jsonPrimitive.content)
        assertFalse(body.getValue("input").jsonArray.any { item -> item.jsonObject.getValue("content").jsonArray.any { "prompt_cache_breakpoint" in it.jsonObject } })
    }

    @Test
    fun `a configured context window overrides the assumed one`() {
        assertEquals(200_000, resolveLlmRuntime(openAi(window = 200_000)).model.contextWindowTokens)
        assertEquals(50_000, resolveLlmRuntime(anthropic(window = 50_000)).model.contextWindowTokens)
        assertEquals(32_768, resolveLlmRuntime(compatible(window = 32_768)).model.contextWindowTokens)
    }

    @Test
    fun `each conversation gets a prompt cache key of its own`() {
        val base = resolveLlmRuntime(openAi()).chatOptions

        val one = base.forConversation("1@-100").promptCacheKey
        val again = base.forConversation("1@-100").promptCacheKey
        val other = base.forConversation("2@-100").promptCacheKey

        assertEquals(one, again)
        assertNotEquals(one, other)
        assertTrue(one.orEmpty().startsWith("vusan-"))
    }

    // --- anthropic ---

    @Test
    fun `an anthropic runtime asks for adaptive thinking, the effort, the ceiling and two breakpoints`() = runBlocking {
        val runtime = resolveLlmRuntime(anthropic(effort = ReasoningEffort.HIGH), http = http(messageEventStream(ANTHROPIC_REPLY), contentType = "text/event-stream"))

        assertEquals("Anthropic", runtime.providerLabel)
        assertEquals(1_000_000, runtime.model.contextWindowTokens)
        assertEquals(128_000, runtime.model.maxOutputTokens)
        assertNull(runtime.chatOptions.promptCacheKey)

        runtime.client.complete(runtime.model, request(runtime.chatOptions))

        val wire = sent.single()
        assertEquals("https://api.anthropic.com/v1/messages", wire.url)
        assertEquals("key", wire.headers["x-api-key"])
        assertEquals("thinking-binding-controls-2026-08-01", wire.headers["anthropic-beta"])
        assertEquals("adaptive", wire.body.getValue("thinking").jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals("high", wire.body.getValue("output_config").jsonObject.getValue("effort").jsonPrimitive.content)
        assertEquals(128_000, wire.body.getValue("max_tokens").jsonPrimitive.content.toInt())
        assertEquals("ephemeral", wire.body.getValue("cache_control").jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals("1h", wire.body.getValue("system").jsonArray.single().jsonObject.getValue("cache_control").jsonObject.getValue("ttl").jsonPrimitive.content)
        sent.clear()

        runtime.client.complete(runtime.model, request(runtime.compactionOptions, tools = emptyList()))
        assertNull(sent.single().body["cache_control"])
        assertEquals("high", sent.single().body.getValue("output_config").jsonObject.getValue("effort").jsonPrimitive.content)
    }

    @Test
    fun `what the vendor's list said about a model wins over the assumption`() {
        val runtime = resolveLlmRuntime(anthropic(window = 200_000).copy(maxOutputTokens = 64_000))

        assertEquals(200_000, runtime.model.contextWindowTokens)
        assertEquals(64_000, runtime.model.maxOutputTokens)
    }

    @Test
    fun `an effort anthropic does not take fails at startup rather than on the first turn`() {
        assertFailsWith<IllegalArgumentException> { resolveLlmRuntime(anthropic(effort = ReasoningEffort.NONE)) }
    }

    // --- openrouter ---

    // claude on openrouter's messages api is the anthropic client as is, plus the routing key
    @Test
    fun `a claude model on openrouter speaks messages with the key, adaptive thinking, the breakpoints and a session`() = runBlocking {
        val runtime = resolveLlmRuntime(openRouter("anthropic/claude-opus-5.5", ReasoningEffort.HIGH), http = http(messageEventStream(ANTHROPIC_REPLY), contentType = "text/event-stream"))

        assertEquals("OpenRouter", runtime.providerLabel)
        assertEquals(128_000, runtime.model.maxOutputTokens, "claude's ceiling, until the startup check says the model's own")

        runtime.client.complete(runtime.model, request(runtime.chatOptions.forConversation("1@-100")))

        val wire = sent.single()
        assertEquals("https://openrouter.ai/api/v1/messages", wire.url)
        assertEquals("key", wire.headers["x-api-key"])
        assertEquals("adaptive", wire.body.getValue("thinking").jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals("high", wire.body.getValue("output_config").jsonObject.getValue("effort").jsonPrimitive.content)
        assertEquals("1h", wire.body.getValue("system").jsonArray.single().jsonObject.getValue("cache_control").jsonObject.getValue("ttl").jsonPrimitive.content)
        assertTrue(wire.body.getValue("session_id").jsonPrimitive.content.startsWith("vusan-"))
        assertNull(wire.body["prompt_cache_key"])
        sent.clear()

        runtime.client.complete(runtime.model, request(runtime.compactionOptions, tools = emptyList()))
        assertEquals("vusan-recap", sent.single().body.getValue("session_id").jsonPrimitive.content)
    }

    @Test
    fun `an effort claude does not take fails at startup on openrouter too`() {
        assertFailsWith<IllegalArgumentException> { resolveLlmRuntime(openRouter("anthropic/claude-opus-5.5", ReasoningEffort.NONE)) }
    }

    // other models stream openrouter's responses api; the gpt-5.6 breakpoint goes without the implicit mode
    // (refused by openrouter) and the lifetime (refused by azure)
    @Test
    fun `any other model on openrouter streams responses with stateless reasoning, the breakpoint and a session`() = runBlocking {
        val runtime = resolveLlmRuntime(openRouter("openai/gpt-5.6-luna", ReasoningEffort.LOW), http = http(CODEX_STREAM, contentType = "text/event-stream"))

        assertNull(runtime.model.contextWindowTokens, "nobody stated one until the startup check reads the list")
        assertFalse(runtime.model.seesImages)

        val reply = runtime.client.complete(runtime.model, request(runtime.chatOptions.forConversation("1@-100")))

        assertEquals("ok", reply.message.text)
        val wire = sent.single()
        assertEquals("https://openrouter.ai/api/v1/responses", wire.url)
        assertEquals("Bearer key", wire.headers["Authorization"])
        assertEquals(true, wire.body.getValue("stream").jsonPrimitive.content.toBoolean())
        assertEquals(false, wire.body.getValue("store").jsonPrimitive.content.toBoolean())
        assertEquals("reasoning.encrypted_content", wire.body.getValue("include").jsonArray.single().jsonPrimitive.content)
        assertEquals("low", wire.body.getValue("reasoning").jsonObject.getValue("effort").jsonPrimitive.content)
        val key = wire.body.getValue("prompt_cache_key").jsonPrimitive.content
        assertTrue(key.startsWith("vusan-"))
        assertEquals(key, wire.body.getValue("session_id").jsonPrimitive.content)
        assertNull(wire.body["prompt_cache_options"])
        val developer = wire.body.getValue("input").jsonArray.first().jsonObject.getValue("content").jsonArray.single().jsonObject
        assertEquals("explicit", developer.getValue("prompt_cache_breakpoint").jsonObject.getValue("mode").jsonPrimitive.content)
        assertNull(developer.getValue("prompt_cache_breakpoint").jsonObject["ttl"])
        sent.clear()

        runtime.client.complete(runtime.model, request(runtime.compactionOptions, tools = emptyList()))
        assertEquals("explicit", sent.single().body.getValue("prompt_cache_options").jsonObject.getValue("mode").jsonPrimitive.content)
    }

    // --- openai-compatible ---

    @Test
    fun `a compatible runtime speaks completions under its base url, no openai extras`() = runBlocking {
        val runtime = resolveLlmRuntime(compatible(effort = ReasoningEffort.HIGH), http = http(COMPLETION_REPLY))

        assertEquals("OpenAI-compatible (https://example.test, completions)", runtime.providerLabel)
        assertNull(runtime.model.contextWindowTokens, "a server whose window nobody declared leaves it unknown")
        assertFalse(runtime.model.seesImages)

        runtime.client.complete(runtime.model, request(runtime.chatOptions))

        val wire = sent.single()
        assertEquals("https://example.test/v1/chat/completions", wire.url)
        assertNull(wire.body["parallel_tool_calls"], "left to the server's default")
        assertEquals("high", wire.body.getValue("reasoning_effort").jsonPrimitive.content)
        assertNull(wire.body["prompt_cache_key"])
        assertNull(wire.body["store"])
        assertNull(wire.body["prompt_cache_options"])
    }

    // xai's responses api: the key routes to the server holding the prefix, and caching is automatic, so no
    // openai cache options
    @Test
    fun `an xai runtime speaks responses with the key, stateless reasoning and no cache options`() = runBlocking {
        val runtime = resolveLlmRuntime(xai(effort = ReasoningEffort.LOW), http = http(RESPONSES_REPLY))

        assertEquals("xAI", runtime.providerLabel)
        assertNull(runtime.model.contextWindowTokens, "the startup check says the model's own")
        assertTrue(runtime.model.seesImages)

        runtime.client.complete(runtime.model, request(runtime.chatOptions.forConversation("1@-100")))

        val wire = sent.single()
        assertEquals("https://api.x.ai/v1/responses", wire.url)
        assertEquals("Bearer key", wire.headers["Authorization"])
        assertTrue(wire.body.getValue("prompt_cache_key").jsonPrimitive.content.startsWith("vusan-"))
        assertEquals("low", wire.body.getValue("reasoning").jsonObject.getValue("effort").jsonPrimitive.content)
        assertEquals(false, wire.body.getValue("store").jsonPrimitive.content.toBoolean())
        assertEquals("reasoning.encrypted_content", wire.body.getValue("include").jsonArray.single().jsonPrimitive.content)
        assertNull(wire.body["prompt_cache_options"])
        assertNull(wire.body["parallel_tool_calls"], "left to the default, on")
        assertFalse(wire.body.getValue("input").jsonArray.any { item -> item.jsonObject.getValue("content").jsonArray.any { "prompt_cache_breakpoint" in it.jsonObject } })
    }

    @Test
    fun `the xai recap keeps a key of its own`() = runBlocking {
        val runtime = resolveLlmRuntime(xai(window = 500_000), http = http(RESPONSES_REPLY))

        runtime.client.complete(runtime.model, request(runtime.compactionOptions, tools = emptyList()))

        assertEquals(500_000, runtime.model.contextWindowTokens)
        assertEquals("vusan-recap", sent.single().body.getValue("prompt_cache_key").jsonPrimitive.content)
    }

    // deepseek reads `max_tokens`, ignores `max_completion_tokens`, and refuses a turn's call without its
    // thinking
    @Test
    fun `a deepseek runtime speaks completions at its documented base url, its thinking echoed and the old ceiling`() = runBlocking {
        val runtime = resolveLlmRuntime(deepSeek(effort = ReasoningEffort.NONE), http = http(COMPLETION_REPLY))

        assertEquals("DeepSeek", runtime.providerLabel)
        assertFalse(runtime.model.seesImages, "a model nobody said sees is taken as blind")

        runtime.client.complete(runtime.model, request(runtime.chatOptions.copy(maxOutputTokens = 40)))
        val foreign = Message.Assistant(listOf(Part.ToolCall("call-x", "lookUp", buildJsonObject { put("q", "x") })))
        runtime.client.complete(runtime.model, ChatRequest(listOf(Message.User("hi"), foreign, Message.ToolResults(listOf(ToolResult("call-x", "lookUp", "found")))), listOf(tool)))

        val wire = sent.first()
        assertEquals("https://api.deepseek.com/chat/completions", wire.url)
        assertEquals("Bearer key", wire.headers["Authorization"])
        assertEquals("none", wire.body.getValue("reasoning_effort").jsonPrimitive.content)
        assertEquals(40, wire.body.getValue("max_tokens").jsonPrimitive.content.toInt())
        assertNull(wire.body["max_completion_tokens"])
        assertNull(wire.body["prompt_cache_key"])
        assertEquals("", sent.last().body.getValue("messages").jsonArray[1].jsonObject.getValue("reasoning_content").jsonPrimitive.content)
    }

    @Test
    fun `a compatible runtime targets the responses endpoint on request`() = runBlocking {
        val runtime = resolveLlmRuntime(compatible(endpoint = OpenAiEndpoint.RESPONSES), http = http(RESPONSES_REPLY))

        runtime.client.complete(runtime.model, request(runtime.chatOptions))

        assertEquals("https://example.test/v1/responses", sent.single().url)
        assertNull(sent.single().body["include"], "a third-party server may not know the field")
    }

    @Test
    fun `the official api behind the compatible provider gets the openai extras`() = runBlocking {
        val runtime = resolveLlmRuntime(compatible(baseUrl = "https://api.openai.com/", endpoint = OpenAiEndpoint.RESPONSES), http = http(RESPONSES_REPLY))

        runtime.client.complete(runtime.model, request(runtime.chatOptions))

        assertEquals("https://api.openai.com/v1/responses", sent.single().url)
        assertEquals("vusan", sent.single().body.getValue("prompt_cache_key").jsonPrimitive.content)
        assertEquals(false, sent.single().body.getValue("store").jsonPrimitive.content.toBoolean())
    }

    // --- codex ---

    @Test
    fun `a codex runtime streams the responses api without an api key and with the catalog's options`() = runBlocking {
        val runtime =
            resolveLlmRuntime(
                codex(effort = ReasoningEffort.XHIGH, verbosity = "low", tier = ServiceTier.PRIORITY, vision = false, window = 272_000),
                codexAuth = codexAuth(),
                http = http(CODEX_STREAM, contentType = "text/event-stream"),
            )

        assertEquals("ChatGPT subscription (Codex)", runtime.providerLabel)
        assertEquals(272_000, runtime.model.contextWindowTokens)
        assertFalse(runtime.model.seesImages)
        assertEquals("priority", runtime.serviceTier)

        val reply = runtime.client.complete(runtime.model, request(runtime.chatOptions))

        assertEquals("ok", reply.message.text)
        val wire = sent.single()
        assertEquals("$CODEX_BACKEND_BASE_URL/responses", wire.url)
        assertNull(wire.headers["Authorization"], "the plugin signs the request, not the client; the test client has no plugin")
        assertEquals(true, wire.body.getValue("stream").jsonPrimitive.content.toBoolean())
        assertEquals(false, wire.body.getValue("store").jsonPrimitive.content.toBoolean())
        assertEquals("xhigh", wire.body.getValue("reasoning").jsonObject.getValue("effort").jsonPrimitive.content)
        assertEquals("low", wire.body.getValue("text").jsonObject.getValue("verbosity").jsonPrimitive.content)
        assertEquals("priority", wire.body.getValue("service_tier").jsonPrimitive.content)
        assertEquals("vusan", wire.body.getValue("prompt_cache_key").jsonPrimitive.content)
        assertEquals(true, wire.body.getValue("parallel_tool_calls").jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `a codex runtime needs the signed-in account`() {
        assertFailsWith<IllegalArgumentException> { resolveLlmRuntime(codex()) }
    }

    @Test
    fun `a codex runtime whose catalog could not be read assumes the plan's window`() {
        assertEquals(272_000, resolveLlmRuntime(codex(), codexAuth = codexAuth()).model.contextWindowTokens)
    }

    // the models measured 2026-10-24: a mid-conversation tool offer where this says so, listed up front
    // --- google ---

    // gemini 4 thinks up to `xhigh`; `max` is no level google has
    @Test
    fun `a google runtime takes every thinking level google has and stops on one it lacks`() {
        assertEquals(ReasoningEffort.XHIGH, resolveLlmRuntime(google(effort = ReasoningEffort.XHIGH)).chatOptions.reasoningEffort)
        assertEquals("Google", resolveLlmRuntime(google()).providerLabel)
        assertFailsWith<IllegalArgumentException> { resolveLlmRuntime(google(effort = ReasoningEffort.MAX)) }
    }

    // elsewhere
    @Test
    fun `which models take a tool offered partway through`() {
        assertTrue(resolveLlmRuntime(openAi()).model.offersToolsMidConversation)
        assertTrue(resolveLlmRuntime(anthropic()).model.offersToolsMidConversation)
        assertFalse(resolveLlmRuntime(anthropic(model = "claude-sonnet-4-6")).model.offersToolsMidConversation)
        assertTrue(resolveLlmRuntime(openRouter("anthropic/claude-haiku-5.5")).model.offersToolsMidConversation)
        assertFalse(resolveLlmRuntime(openRouter("anthropic/claude-opus-4.7:nitro")).model.offersToolsMidConversation)
        assertTrue(resolveLlmRuntime(openRouter("openai/gpt-5.6-luna")).model.offersToolsMidConversation)
        assertFalse(resolveLlmRuntime(openRouter("x-ai/grok-4.7")).model.offersToolsMidConversation)
        assertFalse(resolveLlmRuntime(compatible()).model.offersToolsMidConversation)
        assertFalse(resolveLlmRuntime(xai()).model.offersToolsMidConversation)
        assertTrue(resolveLlmRuntime(codex(), codexAuth = codexAuth()).model.offersToolsMidConversation)
        assertFalse(resolveLlmRuntime(google()).model.offersToolsMidConversation)
    }

    // the routes measured 2026-10-27: where this says so, a turn continues the last request
    @Test
    fun `which routes read back only what a request repeats`() {
        assertTrue(resolveLlmRuntime(codex(), codexAuth = codexAuth()).model.cachesOnlyRepeatedPrefix)
        assertTrue(resolveLlmRuntime(deepSeek()).model.cachesOnlyRepeatedPrefix)
        assertTrue(resolveLlmRuntime(xai()).model.cachesOnlyRepeatedPrefix)
        assertTrue(resolveLlmRuntime(deepSeek("deepseek-v4-pro")).model.cachesOnlyRepeatedPrefix)
        assertTrue(resolveLlmRuntime(openRouter("x-ai/grok-4.7")).model.cachesOnlyRepeatedPrefix)
        assertFalse(resolveLlmRuntime(compatible()).model.cachesOnlyRepeatedPrefix)
        assertFalse(resolveLlmRuntime(openRouter("deepseek/deepseek-v4.1-flash")).model.cachesOnlyRepeatedPrefix)
        assertFalse(resolveLlmRuntime(openRouter("openai/gpt-5.6-luna")).model.cachesOnlyRepeatedPrefix)
        assertFalse(resolveLlmRuntime(openAi()).model.cachesOnlyRepeatedPrefix)
        assertFalse(resolveLlmRuntime(anthropic()).model.cachesOnlyRepeatedPrefix)
        assertFalse(resolveLlmRuntime(google()).model.cachesOnlyRepeatedPrefix)
    }

    @Test
    fun `every claude model since the ones before tool offers takes them, whatever its id looks like`() {
        listOf("claude-opus-4-6", "claude-sonnet-4-6", "claude-opus-4-7", "claude-sonnet-5", "claude-sonnet-5-20260630", "anthropic/claude-sonnet-4.6", "anthropic/claude-sonnet-5:batch")
            .forEach { assertFalse(claudeOffersToolsMidConversation(it), it) }

        listOf("claude-opus-4-8", "claude-opus-5", "claude-sonnet-5-5", "claude-haiku-5-5", "claude-fable-5-1", "anthropic/claude-sonnet-5.5", "anthropic/claude-opus-5.5:batch")
            .forEach { assertTrue(claudeOffersToolsMidConversation(it), it) }
    }

    @Test
    fun `codex chat and compaction prompts use separate cache keys`() {
        val runtime = resolveLlmRuntime(codex(), codexAuth = codexAuth())

        assertEquals("vusan", runtime.chatOptions.promptCacheKey)
        assertEquals("vusan-recap", runtime.compactionOptions.promptCacheKey)
        assertFalse(runtime.compactionOptions.cachePrompt)
    }

    @Test
    fun `a configured serving tier reaches the routing hint`() {
        assertEquals("model=gpt-5.6-terra", codexRoutingHint("gpt-5.6-terra", null))
        assertEquals("model=gpt-5.6-terra;tier=priority", codexRoutingHint("gpt-5.6-terra", "priority"))
    }

    private companion object {
        val TIMEOUT = 120.seconds
    }
}
