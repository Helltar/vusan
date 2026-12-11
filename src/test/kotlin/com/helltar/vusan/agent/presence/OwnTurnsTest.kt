package com.helltar.vusan.agent.presence

import com.helltar.vusan.agent.AgentResult
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.outbox.OutboxItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

class OwnTurnsTest {

    private val authors = mapOf(10 to 7L, 11 to 8L)

    private fun text(text: String, replyTo: Int? = null) = OutboxItem(BotOutput.Text(text), toPrivate = false, replyTo = replyTo)

    // a look gives such a person's lines no number; a turn with tools could reach them by message id
    @Test
    fun `nothing of an own turn lands on a message of someone who asked to be left alone`() = runBlocking {
        val result =
            AgentResult(
                outputs =
                    listOf(
                        text("under the one who asked", replyTo = 10),
                        OutboxItem(BotOutput.Reaction(messageId = 10, emoji = "🔥"), toPrivate = false),
                        text("under somebody else", replyTo = 11),
                        OutboxItem(BotOutput.Reaction(messageId = 11, emoji = "🔥"), toPrivate = false),
                        text("standing alone"),
                    ),
                comment = "a closing line",
            )

        val kept = result.withoutMessagesOf(setOf(7L)) { authors[it] }

        assertEquals(listOf(11, 11, null), kept.outputs.map { (it.output as? BotOutput.Reaction)?.messageId ?: it.replyTo })
        assertEquals("a closing line", kept.comment)
    }

    @Test
    fun `a message nobody is known to have written is left as it is`() = runBlocking {
        val result = AgentResult(outputs = listOf(text("under a message the log never saw", replyTo = 99)), comment = null)

        assertEquals(result, result.withoutMessagesOf(setOf(7L)) { authors[it] })
    }
}
