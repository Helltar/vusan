package com.helltar.vusan.config.llm

import com.helltar.vusan.infra.Http
import com.helltar.vusan.llm.ReasoningEffort
import com.helltar.vusan.llm.openai.OpenAiEndpoint
import com.helltar.vusan.llm.codex.CodexAuthStore
import com.helltar.vusan.llm.typesafe.SystemOneClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class AddressingRuntimeTest {

    private val asked = mutableListOf<String>()

    // a platform refusing `none` for the named models, as gpt-6.1-sol and gpt-6-astra do
    private fun platform(refusingNone: Set<String>) =
        Http.createClient(
            MockEngine { request ->
                val body = request.body.toByteArray().decodeToString()
                val model = Regex(""""model":"([^"]+)"""").find(body)?.groupValues?.get(1).orEmpty()
                asked += body

                when {
                    model in refusingNone && ("\"effort\":\"none\"" in body || "\"reasoning_effort\":\"none\"" in body) ->
                        respond("""{"error":{"message":"Unsupported value: 'none'","param":"reasoning.effort","code":"unsupported_value"}}""", HttpStatusCode.BadRequest, JSON)

                    // a streaming backend, as codex is, answers with events
                    "\"stream\":true" in body -> respond(OK_STREAM, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Text.EventStream.toString()))
                    else -> respond(OK_REPLY, HttpStatusCode.OK, JSON)
                }
            },
        )

    private fun effortOf(provider: LlmProviderConfig, codexAuth: CodexAuthStore? = null, refusingNone: Set<String> = emptySet()): ReasoningEffort? =
        runBlocking { resolveAddressingRuntime(provider, codexAuth, platform(refusingNone)).options.reasoningEffort }

    private fun openAi(model: String, effort: ReasoningEffort? = null) =
        LlmProviderConfig.OpenAi(apiKey = "key", model = model, reasoningEffort = effort, requestTimeout = TIMEOUT)

    private fun anthropic(model: String) = LlmProviderConfig.Anthropic(apiKey = "key", model = model, requestTimeout = TIMEOUT)

    // openai's models disagree on the floor and nothing lists it, so the model is asked once at startup
    @Test
    fun `an openai model is asked whether it takes none, and gets low when it refuses`() {
        assertEquals(ReasoningEffort.NONE, effortOf(openAi("gpt-6-luna"), refusingNone = setOf("gpt-6.1-sol")))
        assertEquals(ReasoningEffort.LOW, effortOf(openAi("gpt-6.1-sol"), refusingNone = setOf("gpt-6.1-sol")))
    }

    // no list names `none` (deepseek's and the plan's catalogs list levels, anthropic has no such effort), so
    // every model is asked, and one refusing gets its vendor's least listed effort
    @Test
    fun `none is asked of every model, and a refusal falls back to the least listed`() {
        val listed = setOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH)

        assertEquals(ReasoningEffort.LOW, effortOf(anthropic("claude-haiku-5-5").copy(efforts = listed)))
        assertTrue(asked.isEmpty(), "anthropic's client refuses none before any request")

        val compatible =
            LlmProviderConfig.OpenAiCompatible(
                baseUrl = "https://api.deepseek.com",
                apiKey = "key",
                model = "deepseek-flash",
                endpoint = OpenAiEndpoint.COMPLETIONS,
                requestTimeout = TIMEOUT,
            )

        assertEquals(ReasoningEffort.NONE, effortOf(compatible.copy(efforts = listed)), "a list without none does not rule it out")
        assertEquals(ReasoningEffort.LOW, effortOf(compatible.copy(efforts = listed), refusingNone = setOf("deepseek-flash")))
        assertEquals(ReasoningEffort.LOW, effortOf(compatible, refusingNone = setOf("deepseek-flash")), "nothing listed falls back to low")

        val auth = CodexAuthStore(Http.createClient(MockEngine { error("no refresh expected") }))
        val codex = LlmProviderConfig.Codex(model = "gpt-5.6-luna", efforts = listed, requestTimeout = TIMEOUT)

        assertEquals(ReasoningEffort.NONE, effortOf(codex, auth))
        assertEquals(ReasoningEffort.LOW, effortOf(codex, auth, refusingNone = setOf("gpt-5.6-luna")))
        assertNull(effortOf(codex.copy(efforts = emptySet()), auth, refusingNone = setOf("gpt-5.6-luna")), "a catalog that lists no choice leaves the default")
    }

    @Test
    fun `an effort the deployment set wins, and nothing is asked`() {
        assertEquals(ReasoningEffort.HIGH, effortOf(openAi("gpt-5.6-luna", effort = ReasoningEffort.HIGH)))
        assertTrue(asked.isEmpty())
    }

    // a wrong key or model id would otherwise fail every verdict where nobody looks
    @Test
    fun `a jev key or model typesafe refuses stops startup, a failing server does not`() {
        val judge = AddressingJudge.Jev(apiKey = "key", model = "jev-1.14.0")

        fun typeSafe(status: HttpStatusCode, reply: String) = SystemOneClient(HttpClient(MockEngine { respond(reply, status, JSON) }), apiKey = "key")

        runBlocking {
            typeSafe(HttpStatusCode.OK, """{"model":"jev-1.14.0","answers":{"greeting":{"type":"noul","noul":0.9}}}""").verified(judge)
            typeSafe(HttpStatusCode.InternalServerError, "down").verified(judge)
            typeSafe(HttpStatusCode.TooManyRequests, "slow down").verified(judge)

            assertFailsWith<IllegalStateException> { typeSafe(HttpStatusCode.Unauthorized, """{"detail":"Invalid API key"}""").verified(judge) }
            assertFailsWith<IllegalStateException> { typeSafe(HttpStatusCode.BadRequest, """{"detail":"Unknown model"}""").verified(judge) }
        }
    }

    private companion object {
        val TIMEOUT = 30.seconds
        val JSON = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

        const val OK_REPLY =
            """{"id":"r","object":"response","status":"completed","model":"m","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"ok"}]}],"usage":{"input_tokens":1,"output_tokens":1}}"""

        val OK_STREAM = """data: {"type":"response.completed","response":$OK_REPLY}""" + "\n\n"
    }
}
