package com.helltar.vusan.telegram

import com.helltar.vusan.agent.ChatFloor
import com.helltar.vusan.agent.withAgentRunner
import com.helltar.vusan.llm.ScriptedLlmClient
import com.helltar.vusan.request.AccessPolicy
import com.helltar.vusan.request.ChatRef
import com.helltar.vusan.request.UserRef
import com.helltar.vusan.request.requestContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.telegram.telegrambots.meta.api.objects.message.Message
import tools.jackson.databind.json.JsonMapper

class MessageGateTest {

    private val mapper = JsonMapper()
    private val bot = BotProfile(userId = 99, usernames = listOf("robin_bot"), displayName = "Robin")

    private fun message(text: String, chat: String = """{"id": 10, "type": "private"}""", id: Int = 1, extra: String = ""): Message =
        mapper.readValue(
            """{"message_id": $id, "date": 1774000000, "chat": $chat, "from": {"id": 5, "is_bot": false, "first_name": "Ada"}, "text": "$text"$extra}""",
            Message::class.java,
        )

    private fun withGate(policy: AccessPolicy = AccessPolicy(allowed = setOf(5)), floor: ChatFloor = ChatFloor(), block: suspend (MessageGate) -> Unit) =
        withAgentRunner(ScriptedLlmClient()) { runner, _ -> block(MessageGate(policy, floor, ambient = null, agent = runner, botProfile = bot)) }

    @Test
    fun `a chat and a sender outside the allowlist are dropped before anything else`() =
        withGate(policy = AccessPolicy(allowed = setOf(7))) { gate ->
            assertFalse(gate.passesAllowlist(message("hello")))
        }

    // telegram delivers one message more than once; a second turn would repeat the answer
    @Test
    fun `a message is accepted once however often it arrives`() =
        withGate { gate ->
            val first = message("hello")

            assertEquals(Acceptance.ADDRESSED, gate.acceptance(first))
            assertNull(gate.acceptance(message("hello")))
            assertTrue(gate.accepts(message("another", id = 2)))
        }

    @Test
    fun `an untagged group message is not the bot's without ambient addressing`() =
        withGate { gate ->
            assertNull(gate.acceptance(message("anyone around?", chat = """{"id": -100, "type": "supergroup"}""")))
        }

    @Test
    fun `a person the floor has closed on is left unanswered before anything is claimed`() {
        val floor = ChatFloor()
        val group = """{"id": -100, "type": "supergroup"}"""

        withGate(floor = floor) { gate ->
            val mention = """, "entities": [{"type": "mention", "offset": 0, "length": 10}]"""
            assertTrue(gate.acceptsForTurn(message("@robin_bot hi", chat = group, id = 1, extra = mention)))

            val context = requestContext(chatId = -100, userId = 5, isPrivate = false)
            repeat(ChatFloor.ANSWERS_PER_STRETCH) { floor.admit(context) }

            assertTrue(floor.isClosed(ChatRef(-100), null, UserRef(5)))
            assertFalse(gate.acceptsForTurn(message("@robin_bot one more", chat = group, id = 2, extra = mention)))
        }
    }
}
