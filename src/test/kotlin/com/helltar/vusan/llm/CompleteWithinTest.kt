package com.helltar.vusan.llm

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.runBlocking

class CompleteWithinTest {

    private val model = LlmModel("test", contextWindowTokens = 16_384)
    private val request = ChatRequest(listOf(Message.System("summarize"), Message.User("the day")))

    @Test
    fun `an answer within the limit is kept as it came, in one call`() = runBlocking {
        val client = ScriptedLlmClient(textReply("a".repeat(10)))

        val reply = client.completeWithin(model, request, askedChars = 8, maxChars = 10, what = "test")

        assertEquals("a".repeat(10), reply.message.text)
        assertEquals(1, client.requests.size)
    }

    // a cut drops whatever was written last, so the model is asked to write it again instead
    @Test
    fun `an answer over the limit is written again shorter rather than cut`() = runBlocking {
        val client = ScriptedLlmClient(textReply("b".repeat(15)), textReply("short"))

        val reply = client.completeWithin(model, request, askedChars = 8, maxChars = 10, what = "test")

        assertEquals("short", reply.message.text)
        val rewrite = client.requests[1].messages
        assertEquals(request.messages, rewrite.take(2))
        assertEquals("b".repeat(15), assertIs<Message.Assistant>(rewrite[2]).text)
        val ask = assertIs<Message.User>(rewrite[3]).text
        assertContains(ask, "15 characters")
        assertContains(ask, "at most 8 characters")
    }

    // a model asked for a length lands above it more often than on it, so one rewrite is not the last word
    @Test
    fun `a rewrite still over the limit is handed back once more`() = runBlocking {
        val client = ScriptedLlmClient(textReply("c".repeat(15)), textReply("d".repeat(12)), textReply("fits"))

        val reply = client.completeWithin(model, request, askedChars = 8, maxChars = 10, what = "test")

        assertEquals("fits", reply.message.text)
        val second = client.requests[2].messages
        assertEquals("d".repeat(12), assertIs<Message.Assistant>(second[4]).text)
        val ask = assertIs<Message.User>(second[5]).text
        assertContains(ask, "12 characters")
        assertContains(ask, "at most 8 characters")
    }

    // the words of a refusal would take the place of the recap or the diary entry they refuse to write
    @Test
    fun `what the model says when it declines is not the text`() = runBlocking {
        val refusal = Reply(Message.Assistant("I cannot help with that"), StopReason.REFUSAL)

        assertEquals("", ScriptedLlmClient(refusal).completeWithin(model, request, askedChars = 8, maxChars = 100, what = "test").message.text)
    }

    @Test
    fun `the second rewrite still over the limit is cut, and only then`() = runBlocking {
        val client = ScriptedLlmClient(textReply("c".repeat(15)), textReply("d".repeat(12)), textReply("f".repeat(11)))

        val reply = client.completeWithin(model, request, askedChars = 8, maxChars = 10, what = "test")

        assertEquals(3, client.requests.size)
        assertEquals(10, reply.message.text.length)
        assertContains(reply.message.text, "fff")
    }

    @Test
    fun `an empty rewrite falls back to the first answer, cut`() = runBlocking {
        val client = ScriptedLlmClient(textReply("e".repeat(15)), textReply(" "))

        val reply = client.completeWithin(model, request, askedChars = 8, maxChars = 10, what = "test")

        assertEquals(2, client.requests.size)
        assertEquals(10, reply.message.text.length)
        assertContains(reply.message.text, "eee")
    }
}
