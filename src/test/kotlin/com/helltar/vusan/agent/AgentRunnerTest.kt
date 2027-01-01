package com.helltar.vusan.agent

import com.helltar.vusan.request.Language
import com.helltar.vusan.i18n.Messages
import com.helltar.vusan.llm.LlmException
import com.helltar.vusan.llm.ScriptedLlmClient
import com.helltar.vusan.llm.Part
import com.helltar.vusan.llm.textReply
import com.helltar.vusan.outbox.BotOutbox
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.llm.toolCallReply
import com.helltar.vusan.request.requestContext
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class AgentRunnerTest {

    private val dm = requestContext(chatId = 7, userId = 7)
    private val group = requestContext(chatId = -100, userId = 7, isPrivate = false)
    private val messages = Messages.of(Language.DEFAULT)
    private val silence = toolCallReply(Part.ToolCall("c1", "staySilent", buildJsonObject { put("reason", "nothing new") }))

    @Test
    fun `a turn returns its answer and stores the exchange`() =
        withAgentRunner(ScriptedLlmClient(textReply("hi there"))) { runner, conversation ->
            val result = runner.handle(agentRequest(dm, "hello"))

            assertEquals("hi there", result.comment)
            assertFalse(result.failed)
            assertEquals(listOf("hello", "hi there"), conversation.load(dm.scope).interactions.single().turns.map { it.content })
        }

    @Test
    fun `the next turn reads the exchange before it`() {
        val client = ScriptedLlmClient(textReply("the answer is four"), textReply("you are welcome"))

        withAgentRunner(client) { runner, _ ->
            runner.handle(agentRequest(dm, "what is two and two"))
            runner.handle(agentRequest(dm, "thanks"))

            val replayed = client.requests[1].messages.joinToString("\n") { it.toString() }
            assertContains(replayed, "the answer is four")
        }
    }

    @Test
    fun `a request that broke off stays in history with what became of it, so trying again has something to point at`() {
        val client = ScriptedLlmClient().apply { failWith = IllegalStateException("the provider broke") }

        withAgentRunner(client) { runner, conversation ->
            val result = runner.handle(agentRequest(dm))

            assertTrue(result.failed)
            assertFalse(result.failedForGood)
            assertFalse(result.comment.isNullOrBlank())

            val entry = conversation.load(dm.scope).interactions.single().turns.single()
            assertContains(entry.content, "hello")
            assertContains(entry.content, "<turn_outcome>")
        }
    }

    // the next message is read knowing the bot was asked to be quiet
    @Test
    fun `a silence chosen on a person's message stays in history`() =
        withAgentRunner(ScriptedLlmClient(silence)) { runner, conversation ->
            runner.handle(agentRequest(dm, "be quiet"))

            assertContains(conversation.load(dm.scope).interactions.single().turns.first().content, "be quiet")
        }

    // a task checking every half an hour filled its owner's whole history with "nothing new"
    @Test
    fun `a scheduled fire that chose silence leaves no trace in history`() =
        withAgentRunner(ScriptedLlmClient(silence)) { runner, conversation ->
            val fire = TurnInput.ScheduledFire("outages", "every 30m", "check the schedule", deliverPrivately = false, attempt = 1)
            val result = runner.handleQueued(AgentRequest(context = dm, input = fire))

            assertFalse(result.failed)
            assertTrue(result.outputs.isEmpty())
            assertTrue(conversation.load(dm.scope).interactions.isEmpty())
        }

    @Test
    fun `an answer the model broke off after is delivered with a word that it may be incomplete`() {
        val said = toolCallReply(Part.ToolCall("c1", "sendMessage", buildJsonObject { put("text", "the first half") }))

        // the script has no second reply, so the next call throws
        withAgentRunner(ScriptedLlmClient(said)) { runner, _ ->
            val result = runner.handle(agentRequest(dm))

            assertFalse(result.failed)
            val text = (result.outputs.single().output as BotOutput.Text).text
            assertContains(text, "the first half")
            assertContains(text, "may be incomplete")
        }
    }

    @Test
    fun `the word that an answer may be incomplete goes out past the limit of messages too`() {
        val calls =
            (1..BotOutbox.MAX_TEXT_MESSAGES).map { n ->
                Part.ToolCall("c$n", "sendMessage", buildJsonObject { put("text", "$n".repeat(BotOutbox.MAX_TEXT_MESSAGE_CHARS)) })
            }

        withAgentRunner(ScriptedLlmClient(toolCallReply(*calls.toTypedArray()))) { runner, _ ->
            val outputs = runner.handle(agentRequest(dm)).outputs

            assertEquals(BotOutbox.MAX_TEXT_MESSAGES + 1, outputs.size)
            assertContains((outputs.last().output as BotOutput.Text).text, "may be incomplete")
        }
    }

    // nobody waits for it to notice that it said nothing without meaning to
    @Test
    fun `a scheduled fire that ends blank has failed`() =
        withAgentRunner(ScriptedLlmClient(textReply(""), textReply(""))) { runner, conversation ->
            val fire = TurnInput.ScheduledFire("outages", "every 30m", "check the schedule", deliverPrivately = false, attempt = 1)
            val result = runner.handleQueued(AgentRequest(context = dm, input = fire))

            assertTrue(result.failed && !result.failedForGood)
            assertTrue(conversation.load(dm.scope).interactions.isEmpty())
        }

    // replayed, the refused words would have every later turn refused with them
    @Test
    fun `a request declined for its content is not stored`() {
        val client = ScriptedLlmClient().apply { failWith = LlmException("test", 400, "content_policy_violation") }

        withAgentRunner(client) { runner, conversation ->
            val result = runner.handle(agentRequest(dm))

            assertTrue(result.failed && result.failedForGood)
            assertTrue(conversation.load(dm.scope).interactions.isEmpty())
        }
    }

    @Test
    fun `a stopped turn stays in history as stopped`() {
        val client = GatedLlmClient()

        withAgentRunner(client) { runner, conversation ->
            coroutineScope {
                val turn = launch { runner.handle(agentRequest(dm, "build it")) }
                client.awaitCall()
                assertTrue(runner.stop(dm.scope))
                turn.join()
            }

            val entry = conversation.load(dm.scope).interactions.single().turns.single()
            assertContains(entry.content, "build it")
            assertContains(entry.content, "stopped")
        }
    }

    // a voice message takes seconds to hear, and what is written meanwhile comes after it
    @Test
    fun `a message still being listened to holds the line, and a stop reaches it`() {
        val client = GatedLlmClient()

        withAgentRunner(client) { runner, _ ->
            coroutineScope {
                val heard = CompletableDeferred<Unit>()

                val voice =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        runner.handle(agentRequest(dm, "")) {
                            heard.await()
                            it.copy(input = TurnInput.Said(TurnInput.Body.Text("first")))
                        }
                    }

                val text = async(start = CoroutineStart.UNDISPATCHED) { runner.handle(agentRequest(dm, "second")) }

                assertTrue(runner.hasTurnUnderWay(dm.scope))
                heard.complete(Unit)

                client.awaitCall().complete(Unit)
                voice.await()
                client.awaitCall().complete(Unit)
                text.await()

                assertContains(client.requests.first().messages.last().toString(), "first")

                val unheard = launch(start = CoroutineStart.UNDISPATCHED) { runner.handle(agentRequest(dm, "")) { awaitCancellation() } }
                assertTrue(runner.stop(dm.scope))
                unheard.join()
                assertEquals(2, client.requests.size)
            }
        }
    }

    // one running and three waiting; the fifth would be answered when nobody waits for it any more
    @Test
    fun `a conversation's queue is bounded, and an ambient arrival past it is turned away in silence`() {
        val client = GatedLlmClient()

        withAgentRunner(client) { runner, _ ->
            coroutineScope {
                val running = async { runner.handle(agentRequest(group, "first")) }
                val gate = client.awaitCall()

                val waiting = (1..QUEUED_PER_CONVERSATION).map { n ->
                    async(start = CoroutineStart.UNDISPATCHED) { runner.handle(agentRequest(group, "waiting $n")) }
                }

                assertEquals(messages.busyReply, runner.handle(agentRequest(group, "one too many")).comment)
                assertNull(runner.handle(agentRequest(group.copy(ambient = true), "not for the bot")).comment)

                gate.complete(Unit)
                running.await()
                repeat(waiting.size) { launch { client.awaitCall().complete(Unit) } }
                waiting.forEach { assertEquals("answered", it.await().comment) }
            }
        }
    }

    @Test
    fun `a stop cancels the running turn and the ones waiting behind it`() {
        val client = GatedLlmClient()

        withAgentRunner(client) { runner, conversation ->
            coroutineScope {
                val running = launch { runner.handle(agentRequest(dm, "first")) }
                client.awaitCall()
                val waiting = launch(start = CoroutineStart.UNDISPATCHED) { runner.handle(agentRequest(dm, "second")) }

                assertTrue(runner.hasTurnUnderWay(dm.scope))
                assertTrue(runner.stop(dm.scope))

                running.join()
                waiting.join()

                assertTrue(running.isCancelled)
                assertTrue(waiting.isCancelled)
                assertFalse(runner.hasTurnUnderWay(dm.scope))

                // the one that ran is remembered as stopped, and the one that never started is not
                assertContains(conversation.load(dm.scope).interactions.single().turns.single().content, "first")
            }
        }
    }

    // the person who pressed it waits for it like for a message; nobody saw a scheduled fire start
    @Test
    fun `a stop cancels a press still in line, and leaves a scheduled fire there`() {
        val client = GatedLlmClient()

        withAgentRunner(client) { runner, _ ->
            coroutineScope {
                val fire = TurnInput.ScheduledFire("outages", "every 30m", "check the schedule", deliverPrivately = false, attempt = 1)
                val running = launch { runner.handle(agentRequest(dm, "first")) }
                client.awaitCall()
                val press = launch(start = CoroutineStart.UNDISPATCHED) { runner.handlePress(agentRequest(dm, "PDF")) }
                val scheduled = async(start = CoroutineStart.UNDISPATCHED) { runner.handleQueued(AgentRequest(context = dm, input = fire)) }

                assertTrue(runner.stop(dm.scope))
                running.join()
                press.join()
                assertTrue(press.isCancelled)

                client.awaitCall().complete(Unit)
                assertEquals("answered", scheduled.await().comment)
                assertEquals(2, client.requests.size)
            }
        }
    }

    // `/forget` erases a whole chat without the turn lock, so the running turn must notice on its own
    @Test
    fun `a turn running while its chat is erased does not write the erased history back`() {
        val client = GatedLlmClient()

        withAgentRunner(client) { runner, conversation ->
            coroutineScope {
                val running = async { runner.handle(agentRequest(group, "remember this")) }
                val gate = client.awaitCall()

                conversation.clearChat(group.chatRef)
                gate.complete(Unit)

                assertEquals("answered", running.await().comment)
                assertTrue(conversation.load(group.scope).interactions.isEmpty())
            }
        }
    }

    @Test
    fun `answers that went to the private chat do not use up the group's floor`() {
        val client = ScriptedLlmClient(*Array(ChatFloor.ANSWERS_PER_STRETCH + 1) { textReply("in private") })

        withAgentRunner(client) { runner, _ ->
            val results = List(ChatFloor.ANSWERS_PER_STRETCH + 1) { runner.handle(agentRequest(group).copy(replyPrivately = true)) }

            assertTrue(results.all { it.comment == "in private" })
        }
    }

    @Test
    fun `a sender who has had the group to themselves for a stretch is left unanswered`() {
        val replies = (1..ChatFloor.ANSWERS_PER_STRETCH).map { textReply("answer $it") }.toTypedArray()

        withAgentRunner(ScriptedLlmClient(*replies)) { runner, _ ->
            repeat(ChatFloor.ANSWERS_PER_STRETCH) { runner.handle(agentRequest(group, "line $it")) }

            val closed = runner.handle(agentRequest(group, "one more"))

            assertNull(closed.comment)
            assertTrue(closed.outputs.isEmpty())
        }
    }

    private companion object {
        // how many messages may wait behind a conversation's running turn
        const val QUEUED_PER_CONVERSATION = 3
    }
}
