package com.helltar.vusan.telegram

import com.helltar.vusan.agent.AgentRunner
import com.helltar.vusan.agent.ChatFloor
import com.helltar.vusan.agent.GatedLlmClient
import com.helltar.vusan.agent.withAgentRunner
import com.helltar.vusan.common.FileMemory
import com.helltar.vusan.conversation.ConversationRepository
import com.helltar.vusan.i18n.Messages
import com.helltar.vusan.llm.LlmClient
import com.helltar.vusan.llm.ScriptedLlmClient
import com.helltar.vusan.llm.textReply
import com.helltar.vusan.request.AccessPolicy
import com.helltar.vusan.request.Language
import com.helltar.vusan.request.UserRef
import com.helltar.vusan.request.testScope
import com.helltar.vusan.tasks.TasksRepository
import com.helltar.vusan.telegram.callback.CallbackRouter
import com.helltar.vusan.telegram.callback.InlineChoiceHandler
import com.helltar.vusan.telegram.callback.OwnViewHandler
import com.helltar.vusan.telegram.callback.TaskMenuHandler
import com.helltar.vusan.telegram.callback.TurnStopHandler
import com.helltar.vusan.telegram.delivery.TelegramDelivery
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.telegram.telegrambots.meta.api.objects.CallbackQuery
import org.telegram.telegrambots.meta.api.objects.message.Message
import tools.jackson.databind.json.JsonMapper

/** What a message or a press comes to, through the production dispatcher, router, turns and delivery. */
class InboundPathTest {

    private val mapper = JsonMapper()
    private val bot = BotProfile(userId = 99, usernames = listOf("robin_bot"), displayName = "Robin")
    private val messages = Messages.of(Language.ENGLISH)

    private class Inbound(
        val dispatcher: MessageDispatcher,
        val router: CallbackRouter,
        val calls: List<RecordedCall>,
        val runner: AgentRunner,
        val conversation: ConversationRepository,
    ) {

        val texts: List<String>
            get() = synchronized(calls) { calls.filter { it.method.equals("sendMessage", ignoreCase = true) }.map { it.body["text"].asString() } }
    }

    private fun withInbound(client: LlmClient, policy: AccessPolicy = AccessPolicy(allowed = setOf(5, -100)), block: suspend (Inbound) -> Unit) {
        val floor = ChatFloor()

        withAgentRunner(client, floor = floor) { runner, conversation ->
            val calls = mutableListOf<RecordedCall>()
            val telegram = recordingTelegramClient(calls, ::answerTo)
            val delivery = TelegramDelivery(telegram)
            val icons = InterfaceIcons()
            val taskMenu = TaskMenuHandler(telegram, TasksRepository(), maxTasksPerUser = 5, icons = icons)
            val choices = InlineChoiceHandler(telegram, conversation::revision)
            val ownViews = OwnViewHandler(telegram, taskMenu)
            val turns = AgentTurns(telegram, runner, delivery, choices, ChatProfiles(telegram, bot.userId), null, FileMemory(), icons = icons)
            val gate = MessageGate(policy, floor, ambient = null, agent = runner, botProfile = bot)
            val commands = TelegramCommands(delivery, runner, taskMenu, ownViews, accessPolicy = policy)

            block(
                Inbound(
                    MessageDispatcher(telegram, delivery, gate, turns, commands, voiceTranscriber = null),
                    CallbackRouter(telegram, taskMenu, choices, TurnStopHandler(telegram, runner), ownViews, turns, policy),
                    calls,
                    runner,
                    conversation,
                ),
            )
        }
    }

    private fun answerTo(method: String): Any =
        when (method.lowercase()) {
            "sendmessage" -> Message()
            // a chat nothing could be read about counts as unrestricted
            "getchat", "getchatmember" -> error("not answered")
            else -> true
        }

    private fun message(fields: String, id: Int = 1, chat: String = PRIVATE): Message =
        mapper.readValue(
            """{"message_id": $id, "date": 1774000000, "chat": $chat, "from": {"id": 5, "is_bot": false, "first_name": "Ada", "language_code": "en"}, $fields}""",
            Message::class.java,
        )

    private fun command(text: String, id: Int = 1, chat: String = PRIVATE): Message =
        message(""""text": "$text", "entities": [{"type": "bot_command", "offset": 0, "length": ${text.substringBefore(' ').length}}]""", id, chat)

    private fun press(data: String, user: Long = 5, chat: String = PRIVATE): CallbackQuery =
        mapper.readValue(
            """{"id": "q", "chat_instance": "c", "data": "$data", "from": {"id": $user, "is_bot": false, "first_name": "Ada", "language_code": "en"},
                "message": {"message_id": 7, "date": 1774000000, "chat": $chat, "text": "Which one?",
                            "reply_markup": {"inline_keyboard": [[{"text": "PDF", "callback_data": "$data"}]]}}}""",
            CallbackQuery::class.java,
        )

    @Test
    fun `a message is answered once, however often it arrives`() {
        val client = ScriptedLlmClient(textReply("four"))

        withInbound(client) { inbound ->
            repeat(2) { inbound.dispatcher.dispatch(message(""""text": "what is two and two""""), bot) }

            assertEquals(listOf("four"), inbound.texts)
            assertEquals(1, client.requests.size)
        }
    }

    @Test
    fun `a run of lines is one request`() {
        val client = ScriptedLlmClient(textReply("noted"))

        withInbound(client) { inbound ->
            inbound.dispatcher.handleTextBatch(listOf(message(""""text": "buy milk"""", id = 1), message(""""text": "and bread"""", id = 2)), bot)

            val asked = client.requests.single().messages.last().toString()
            assertContains(asked, "buy milk")
            assertContains(asked, "and bread")
        }
    }

    @Test
    fun `a redelivered line is left out of the run it comes in with`() {
        val client = ScriptedLlmClient(textReply("bought"), textReply("noted"))
        val answered = message(""""text": "buy milk"""", id = 1)

        withInbound(client) { inbound ->
            inbound.dispatcher.dispatch(answered, bot)
            inbound.dispatcher.handleTextBatch(listOf(answered, message(""""text": "and bread"""", id = 2)), bot)
            inbound.dispatcher.handleTextBatch(listOf(answered, message(""""text": "and bread"""", id = 2)), bot)

            assertEquals(2, client.requests.size)
            val asked = client.requests.last().messages.last().toString()
            assertContains(asked, "and bread")
            assertFalse("buy milk" in asked)
        }
    }

    // `/sandbox` without a sandbox server is no command here, so somebody has to answer it
    @Test
    fun `a command this deployment does not have reaches the agent, and one for another bot does not`() {
        val client = ScriptedLlmClient(textReply("no sandbox here"))

        withInbound(client) { inbound ->
            inbound.dispatcher.dispatch(command("/sandbox"), bot)
            inbound.dispatcher.dispatch(command("/sandbox@other_bot", id = 2), bot)

            assertEquals(listOf("no sandbox here"), inbound.texts)
            assertEquals(1, client.requests.size)
        }
    }

    @Test
    fun `a stop reaches the turn under way without asking the model`() {
        val client = GatedLlmClient()

        withInbound(client) { inbound ->
            coroutineScope {
                val turn = launch { inbound.dispatcher.dispatch(message(""""text": "build it""""), bot) }
                client.awaitCall()

                inbound.dispatcher.dispatch(command("/stop", id = 2), bot)
                turn.join()
            }

            assertContains(inbound.texts, messages.turnStoppedNotice)
            assertEquals(1, client.requests.size)
        }
    }

    @Test
    fun `a voice message nobody can hear is answered, not ignored`() {
        val client = ScriptedLlmClient()

        withInbound(client) { inbound ->
            inbound.dispatcher.dispatch(message(""""voice": {"file_id": "v", "file_unique_id": "u", "duration": 3}"""), bot)

            assertEquals(listOf(messages.voiceUnsupportedReply), inbound.texts)
            assertTrue(client.requests.isEmpty())
        }
    }

    @Test
    fun `a chosen option is its owner's next turn, and nobody else's`() {
        val client = ScriptedLlmClient(textReply("a pdf it is"))

        withInbound(client) { inbound ->
            inbound.router.route(press("choice:5:0:0:3", user = 6, chat = GROUP))
            assertTrue(client.requests.isEmpty())

            inbound.router.route(press("choice:5:0:0:3", chat = GROUP))

            assertEquals(listOf("a pdf it is"), inbound.texts)
            assertContains(inbound.conversation.load(testScope(userId = 5, chatId = -100)).interactions.single().turns.first().content, "PDF")
        }
    }

    // telegram spins the button until its query is answered, whatever comes of it
    @Test
    fun `every press is answered, a stranger's and an unknown one included`() {
        val client = ScriptedLlmClient()

        withInbound(client, policy = AccessPolicy(allowed = setOf(7), owner = UserRef(7))) { inbound ->
            listOf("choice:5:0:0:3", "stop:5", "from-an-older-build").forEach { inbound.router.route(press(it)) }

            assertEquals(3, inbound.calls.count { it.method.equals("answerCallbackQuery", ignoreCase = true) })
            assertTrue(client.requests.isEmpty())
        }
    }

    private companion object {
        const val PRIVATE = """{"id": 5, "type": "private"}"""
        const val GROUP = """{"id": -100, "type": "supergroup", "title": "Harbor"}"""
    }
}
