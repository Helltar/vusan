package com.helltar.vusan.agent

import com.helltar.vusan.conversation.ChatRole
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.outbox.OutboxItem
import com.helltar.vusan.tools.message.MessageTools
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AgentHistoryPersistenceTest {

    @Test
    fun `rich messages are stored as assistant text`() {
        val outputs = listOf(OutboxItem(BotOutput.RichMessage("# title\n\nbody"), toPrivate = false))

        assertEquals("# title\n\nbody", assistantTextForHistory(outputs, comment = null))
    }

    @Test
    fun `delivery tool pair is skipped when its content is in assistant history`() {
        val event = toolEvent(toolName = MessageTools::sendRichMessage.name, id = "rich")

        val turns = buildTurns("request", listOf(event), "# answer")

        assertEquals(listOf(ChatRole.USER, ChatRole.ASSISTANT), turns.map { it.role })
        assertEquals(listOf("request", "# answer"), turns.map { it.content })
    }

    @Test
    fun `tool heavy turns keep only the newest bounded complete pairs`() {
        val events = (1..10).map { toolEvent(toolName = "search", id = "call-$it") }

        val turns = buildTurns("request", events, "answer")

        assertEquals(8, turns.count { it.role == ChatRole.TOOL_CALL })
        assertEquals(8, turns.count { it.role == ChatRole.TOOL_RESULT })
        assertEquals("call-3", turns.first { it.role == ChatRole.TOOL_CALL }.toolCallId)
        assertEquals("call-10", turns.last { it.role == ChatRole.TOOL_RESULT }.toolCallId)
    }

    private fun toolEvent(toolName: String, id: String): ToolEvent =
        ToolEvent(
            toolCallId = id,
            toolName = toolName,
            args = """{"query":"test"}""",
            output = "result",
            isError = false,
        )

    // trailing chatter after a queued message is a duplicate and is dropped.
    @Test
    fun `a queued message silences the closing assistant text`() {
        val outputs = listOf(OutboxItem(BotOutput.Text("here it is"), toPrivate = false))

        assertNull(extractFinalComment("here it is", outputs))
    }

    // a sticker is the whole reply; the closing line saying what was sent must not follow it into the chat.
    @Test
    fun `a queued sticker silences the closing assistant text`() {
        val outputs = listOf(OutboxItem(BotOutput.Sticker("file", catalogId = 7), toPrivate = false))

        assertNull(extractFinalComment("I sent a sticker of a cat and nothing else.", outputs))
    }

    // an announcement is the promise: the closing text is what the user waited for, and dropping it would end
    // the turn on "I will build the game".
    @Test
    fun `an announcement does not silence the closing assistant text`() {
        val shown = OutboxItem(BotOutput.Text("I will build the game"), toPrivate = false, delivered = true, announcement = true)

        // nobody watches a scheduled run or a private reply, so there it waits in the queue
        listOf(shown, shown.copy(delivered = false)).forEach {
            assertEquals("here it is", extractFinalComment("here it is", listOf(it)))
        }
    }
}
