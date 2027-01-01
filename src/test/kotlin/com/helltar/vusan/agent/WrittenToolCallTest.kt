package com.helltar.vusan.agent

import com.helltar.vusan.llm.Message
import com.helltar.vusan.llm.Part
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WrittenToolCallTest {

    private val isTool = setOf("staySilent", "webSearch")::contains

    private fun toolIn(text: String): String? = text.writtenToolCallOrNull(isTool)?.tool

    private fun silenceReason(text: String): String? =
        Message.Assistant(text).withWrittenSilenceCalled(isTool).toolCalls.singleOrNull()
            ?.arguments?.getValue("reason")?.jsonPrimitive?.content

    @Test
    fun `finds a call in every shape models write one`() {
        listOf(
            "webSearch",
            "`webSearch`",
            "webSearch(query: cats)",
            """webSearch({"query": "cats"})""",
            """webSearch {"query": "cats"}""",
            "<tool_call>webSearch(query: cats)</tool_call>",
            """
            <tool_call>
            {"name": "webSearch", "arguments": {"query": "cats"}}
            </tool_call>
            """.trimIndent(),
            """
            <tool_call>
            <function=webSearch>
            <parameter=query>cats</parameter>
            </function>
            </tool_call>
            """.trimIndent(),
            """<xai:function_call name="webSearch"><parameter name="query">cats</parameter></xai:function_call>""",
            """
            <function_calls>
            <invoke name="webSearch">
            <parameter name="query">cats</parameter>
            </invoke>
            </function_calls>
            """.trimIndent(),
        ).forEach { assertEquals(WrittenToolCall("webSearch", start = 0), it.writtenToolCallOrNull(isTool), it) }
    }

    @Test
    fun `takes words that only mention a tool for words`() {
        listOf(
            "",
            "Cats sleep a lot.",
            "I looked it up with webSearch, and cats sleep a lot.",
            "webSearch is how I look things up",
            "someFunction(1, 2)",
            "<tool_call>someFunction(1, 2)</tool_call>",
            "A model wraps it in &lt;tool_call&gt;webSearch(…)&lt;/tool_call&gt;.",
        ).forEach { assertNull(toolIn(it), it) }
    }

    @Test
    fun `keeps the words before a call and drops the rest`() {
        assertEquals("Let me see.", "Let me see.\n\n<tool_call>webSearch(query: cats)</tool_call>".withoutWrittenToolCall(isTool))
        assertEquals("", "webSearch(query: cats)".withoutWrittenToolCall(isTool))
        assertEquals("Cats sleep a lot. ", "Cats sleep a lot. ".withoutWrittenToolCall(isTool))
    }

    @Test
    fun `reads the reason of a written silence whatever it is wrapped in`() {
        assertEquals("asked to be quiet", silenceReason("<tool_call>staySilent(reason:asked to be quiet)</tool_call>"))
        assertEquals("asked to be quiet", silenceReason("""staySilent("asked to be quiet")"""))
        assertEquals("asked to be quiet", silenceReason("""<tool_call>{"name": "staySilent", "arguments": {"reason": "asked to be quiet"}}</tool_call>"""))
        assertEquals("asked to be quiet", silenceReason("<function=staySilent><parameter=reason>asked to be quiet</parameter></function>"))
        assertEquals("no reason given", silenceReason("staySilent"))
        assertTrue(silenceReason("staySilent(reason: ${"so ".repeat(200)})").orEmpty().length <= 160, "no longer than the tool takes")
    }

    @Test
    fun `makes a call of nothing but a silence standing alone`() {
        listOf(
            "Fine. <tool_call>staySilent(reason: done)</tool_call>",
            "<tool_call>staySilent(reason: done)</tool_call> Actually, the price changed.",
            "<tool_call>staySilent(reason: done)</tool_call><tool_call>webSearch(query: cats)</tool_call>",
            "webSearch(query: cats)",
            "Cats sleep a lot.",
        ).forEach {
            val reply = Message.Assistant(it)
            assertSame(reply, reply.withWrittenSilenceCalled(isTool), it)
        }
    }

    // the endpoint wants its reasoning back ahead of the call, as it would have sent it
    @Test
    fun `keeps the reasoning ahead of the call it makes`() {
        val thinking = Part.Reasoning("https://api.example.com/v1/responses", buildJsonObject { put("type", "reasoning") })
        val called = Message.Assistant(listOf(thinking, Part.Text("staySilent"))).withWrittenSilenceCalled(isTool)

        assertEquals(thinking, called.parts.first())
        assertEquals(listOf("staySilent"), called.toolCalls.map { it.name })
        assertEquals("", called.text)
    }
}
