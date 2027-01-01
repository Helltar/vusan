package com.helltar.vusan.scheduler

import com.helltar.vusan.agent.AgentRunner
import com.helltar.vusan.agent.GatedLlmClient
import com.helltar.vusan.agent.withAgentRunner
import com.helltar.vusan.common.FileMemory
import com.helltar.vusan.delivery.ChatPosting
import com.helltar.vusan.delivery.DeliveryOutcome
import com.helltar.vusan.delivery.Destination
import com.helltar.vusan.delivery.OutputDelivery
import com.helltar.vusan.delivery.TurnDelivery
import com.helltar.vusan.request.Language
import com.helltar.vusan.llm.ChatRequest
import com.helltar.vusan.llm.LlmClient
import com.helltar.vusan.llm.LlmException
import com.helltar.vusan.llm.LlmModel
import com.helltar.vusan.llm.ScriptedLlmClient
import com.helltar.vusan.llm.Part
import com.helltar.vusan.llm.Reply
import com.helltar.vusan.llm.textReply
import com.helltar.vusan.llm.toolCallReply
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.request.AccessPolicy
import com.helltar.vusan.request.ChatMembership
import com.helltar.vusan.request.ChatProfile
import com.helltar.vusan.request.ChatRef
import com.helltar.vusan.request.UserRef
import com.helltar.vusan.request.testScope
import com.helltar.vusan.infra.Http
import com.helltar.vusan.tools.sandbox.SandboxClient
import com.helltar.vusan.tools.sandbox.outputPage
import com.helltar.vusan.tools.sandbox.sandboxInfo
import com.helltar.vusan.tools.sandbox.serverInfo
import com.helltar.vusan.tools.sandbox.started
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.net.ConnectException
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import com.helltar.vusan.tasks.NewScheduledTask
import com.helltar.vusan.tasks.Recurrence
import com.helltar.vusan.tasks.TasksRepository
import com.helltar.vusan.tasks.destination

class TaskSchedulerFireTest {

    private val now = Instant.parse("2026-07-28T08:00:00Z")
    private val scope = testScope(userId = 100, chatId = -200)
    private val quiet = toolCallReply(Part.ToolCall("c1", "staySilent", buildJsonObject { put("reason", "nothing to say") }))

    private val newTask =
        NewScheduledTask(
            scope = scope,
            prompt = "post the news digest",
            title = "digest",
            recurrence = Recurrence.Every(6.hours),
            timezone = ZoneId.of("Europe/Kyiv"),
            nextFireAt = now,
            creatorMessageId = null,
            creatorThreadId = null,
            creatorUsername = null,
            creatorDisplayName = null,
            chatIsPrivate = false,
            language = Language.ENGLISH,
        )

    @Test
    fun `a due task runs a turn, delivers it where it was set, and moves to its next slot`() {
        val client = ScriptedLlmClient(textReply("here is the digest"))
        val delivery = RecordingDelivery(DeliveryOutcome.Handled)

        withAgentRunner(client) { runner, _ ->
            val tasks = TasksRepository()
            val id = tasks.create(newTask)

            runScheduler(runner, tasks, delivery, AccessPolicy(allowed = setOf(scope.chat.id))) {
                eventually { tasks.findForUser(scope.user, id)?.nextFireAt == now.plusSeconds(6 * 3600) }
            }

            val delivered = delivery.turns.single()
            assertEquals(Destination(scope.chat), delivered.destination)
            assertEquals(scope.user, delivered.recipient)
            assertEquals("here is the digest", delivered.result.comment)
        }
    }

    @Test
    fun `one person's long fire does not hold up another's task`() {
        val client = GatedLlmClient("the digest")
        val delivery = RecordingDelivery(DeliveryOutcome.Handled)
        val other = testScope(userId = 101, chatId = -201)

        withAgentRunner(client) { runner, _ ->
            val tasks = TasksRepository()
            tasks.create(newTask)
            tasks.create(newTask.copy(scope = other, nextFireAt = now.plusMillis(-1)))

            runScheduler(runner, tasks, delivery, AccessPolicy(allowed = setOf(scope.chat.id, other.chat.id))) {
                withTimeout(5.seconds) {
                    // both are at the model at once, though neither has been answered
                    val gates = List(2) { client.awaitCall() }
                    gates.forEach { it.complete(Unit) }
                }

                eventually { synchronized(delivery.turns) { delivery.turns.size } == 2 }
            }
        }
    }

    // every later task would run a whole turn only to fail at the send
    @Test
    fun `a chat that turned out unreachable has its tasks paused`() {
        val delivery = RecordingDelivery(DeliveryOutcome.Unreachable())

        withAgentRunner(ScriptedLlmClient(textReply("here is the digest"))) { runner, _ ->
            val tasks = TasksRepository()
            val id = tasks.create(newTask)

            runScheduler(runner, tasks, delivery, AccessPolicy(allowed = setOf(scope.chat.id))) {
                eventually { tasks.isPausedForChatAccess(id) }
            }

            assertEquals(now.plusSeconds(6 * 3600), tasks.findForUser(scope.user, id)?.nextFireAt, "it moved on before the delivery")
        }
    }

    // no membership update says so: it was lost, or the group was opened to its members again
    @Test
    fun `a group found to take messages again has its tasks resumed`() {
        val delivery = RecordingDelivery(DeliveryOutcome.Handled)

        withAgentRunner(ScriptedLlmClient()) { runner, _ ->
            val tasks = TasksRepository()
            val id = tasks.create(newTask)
            tasks.pauseForChatAccess(scope.chat)

            val membership = TestMembership(canPost = { true })
            runScheduler(scheduler(runner, tasks, delivery, AccessPolicy(allowed = setOf(scope.chat.id)), membership = membership)) {
                eventually { tasks.findForUser(scope.user, id)?.paused == false }
            }

            assertEquals(now.plusSeconds(6 * 3600), tasks.findForUser(scope.user, id)?.nextFireAt)
        }
    }

    @Test
    fun `a membership update that comes during the recheck outweighs its answer`() {
        val delivery = RecordingDelivery(DeliveryOutcome.Handled)

        withAgentRunner(ScriptedLlmClient()) { runner, _ ->
            val tasks = TasksRepository()
            val id = tasks.create(newTask)
            tasks.pauseForChatAccess(scope.chat)

            val asked = CompletableDeferred<Unit>()
            val answered = CompletableDeferred<Unit>()
            val membership =
                object : ChatMembership {
                    override suspend fun hasLeft(chat: ChatRef, user: UserRef) = false

                    override suspend fun canPost(chat: ChatRef): Boolean {
                        asked.complete(Unit)
                        answered.await()

                        return true
                    }
                }
            val scheduler = scheduler(runner, tasks, delivery, AccessPolicy(allowed = setOf(scope.chat.id)), membership = membership)

            runScheduler(scheduler) {
                asked.await()
                scheduler.chatPostingChanged(scope.chat, canPost = false)
                answered.complete(Unit)
                delay(200.milliseconds)
            }

            assertTrue(tasks.isPausedForChatAccess(id))
        }
    }

    // telegram may go on saying yes about a chat that refuses every send
    @Test
    fun `a chat that refuses a send after a recheck is left alone for hours and its owners are told once`() {
        val client = ScriptedLlmClient(textReply("first"), textReply("second"), textReply("third"))
        val delivery = RecordingDelivery(DeliveryOutcome.Unreachable())

        withAgentRunner(client) { runner, _ ->
            val tasks = TasksRepository()
            val id = tasks.create(newTask.copy(recurrence = Recurrence.Every(1.hours)))
            tasks.create(newTask.copy(deliverPrivately = true, nextFireAt = now.plusSeconds(7 * 24 * 3600)))

            var time = now
            val scheduler =
                scheduler(
                    runner, tasks, delivery, AccessPolicy(allowed = setOf(scope.chat.id)),
                    clock = { time }, membership = TestMembership(canPost = { true }),
                )

            suspend fun fireAndPark(turns: Int) =
                runScheduler(scheduler) { eventually { delivery.turns.size == turns && tasks.isPausedForChatAccess(id) } }

            fireAndPark(turns = 1)
            assertEquals(1, delivery.privateNotices.size)

            // the recheck brings the tasks back, and the next slot is refused again
            runScheduler(scheduler) { eventually { !tasks.isPausedForChatAccess(id) } }
            time = now.plusSeconds(3600)
            fireAndPark(turns = 2)

            time = now.plusSeconds(3 * 3600)
            runScheduler(scheduler) { delay(200.milliseconds) }
            assertTrue(tasks.isPausedForChatAccess(id), "asked again too soon")

            time = now.plusSeconds(8 * 3600)
            runScheduler(scheduler) { eventually { !tasks.isPausedForChatAccess(id) } }

            assertEquals(2, delivery.turns.size)
            assertEquals(1, delivery.privateNotices.size)
        }
    }

    // the recheck was right that time, so a later refusal is news: the group is asked about again within the hour
    @Test
    fun `a chat that took an answer after a recheck is not held back at its next refusal`() {
        val delivery = RecordingDelivery(DeliveryOutcome.Unreachable())

        withAgentRunner(ScriptedLlmClient(textReply("first"), textReply("second"), textReply("third"))) { runner, _ ->
            val tasks = TasksRepository()
            val id = tasks.create(newTask.copy(recurrence = Recurrence.Every(1.hours)))
            var time = now
            val scheduler =
                scheduler(
                    runner, tasks, delivery, AccessPolicy(allowed = setOf(scope.chat.id)),
                    clock = { time }, membership = TestMembership(canPost = { true }),
                )

            runScheduler(scheduler) { eventually { tasks.isPausedForChatAccess(id) } }
            runScheduler(scheduler) { eventually { !tasks.isPausedForChatAccess(id) } }

            delivery.outcome = DeliveryOutcome.Handled
            time = now.plusSeconds(3600)
            runScheduler(scheduler) { eventually { delivery.turns.size == 2 } }
            delay(200.milliseconds)

            delivery.outcome = DeliveryOutcome.Unreachable()
            time = now.plusSeconds(2 * 3600)
            runScheduler(scheduler) { eventually { delivery.turns.size == 3 && tasks.isPausedForChatAccess(id) } }

            time = now.plusSeconds(3 * 3600)
            runScheduler(scheduler) { eventually { !tasks.isPausedForChatAccess(id) } }
        }
    }

    // nothing was sent, so nothing shows that the recheck was right
    @Test
    fun `a quiet check after a recheck leaves the chat held back at its next refusal`() {
        val delivery = RecordingDelivery(DeliveryOutcome.Unreachable())
        var printed = "news"

        withAgentRunner(ScriptedLlmClient(textReply("first"), textReply("second"))) { runner, _ ->
            val tasks = TasksRepository()
            val id = tasks.create(newTask.copy(recurrence = Recurrence.Every(1.hours), check = "python3 watch.py"))
            var time = now
            val scheduler =
                scheduler(
                    runner, tasks, delivery, AccessPolicy(allowed = setOf(scope.chat.id)),
                    sandbox = sandboxRunning { 0 to printed }, clock = { time }, membership = TestMembership(canPost = { true }),
                )

            runScheduler(scheduler) { eventually { tasks.isPausedForChatAccess(id) } }
            runScheduler(scheduler) { eventually { !tasks.isPausedForChatAccess(id) } }

            printed = ""
            time = now.plusSeconds(3600)
            runScheduler(scheduler) { eventually { tasks.findForUser(scope.user, id)?.nextFireAt == now.plusSeconds(2 * 3600) } }

            printed = "news"
            time = now.plusSeconds(2 * 3600)
            runScheduler(scheduler) { eventually { delivery.turns.size == 2 && tasks.isPausedForChatAccess(id) } }

            time = now.plusSeconds(3 * 3600)
            runScheduler(scheduler) { delay(200.milliseconds) }
            assertTrue(tasks.isPausedForChatAccess(id))
        }
    }

    @Test
    fun `a one-time task whose answer the chat refused is not run again after the return, only reported if nobody saw it`() {
        for ((begun, reported) in listOf(true to 0, false to 1)) {
            val delivery = RecordingDelivery(DeliveryOutcome.Unreachable(begun))

            withAgentRunner(ScriptedLlmClient(textReply("the reminder"))) { runner, _ ->
                val tasks = TasksRepository()
                val id = tasks.create(newTask.copy(recurrence = Recurrence.Once))
                val scheduler = scheduler(runner, tasks, delivery, AccessPolicy(allowed = setOf(scope.chat.id)))

                runScheduler(scheduler) {
                    eventually { if (begun) tasks.findForUser(scope.user, id) == null else tasks.isPausedForChatAccess(id) }
                }

                scheduler.chatPostingChanged(scope.chat, canPost = true)
                runScheduler(scheduler) { if (begun) delay(200.milliseconds) else eventually { delivery.notices.isNotEmpty() } }

                assertEquals(1, delivery.turns.size)
                assertEquals(reported, delivery.notices.size)
            }
        }
    }

    // both elapsed while the bot was out of the group: the person hears of the task they set, not of the bot's own idea
    @Test
    fun `one-time tasks that elapsed without access are gone after the return and only the person's is reported`() {
        val client = ScriptedLlmClient()
        val delivery = RecordingDelivery(DeliveryOutcome.Handled)

        withAgentRunner(client) { runner, _ ->
            val tasks = TasksRepository()
            val elapsed = newTask.copy(recurrence = Recurrence.Once, nextFireAt = now.minusSeconds(7200))
            tasks.create(elapsed)
            tasks.create(elapsed.copy(selfInitiated = true, title = "exam"))
            tasks.pauseForChatAccess(scope.chat)

            val scheduler = scheduler(runner, tasks, delivery, AccessPolicy(allowed = setOf(scope.chat.id)))
            scheduler.chatPostingChanged(scope.chat, canPost = true)
            runScheduler(scheduler) { eventually { tasks.listForUser(scope.user).isEmpty() } }

            assertContains(delivery.notices.single(), "digest")
            assertTrue(client.requests.isEmpty())
        }
    }

    // the task fires on its owner's behalf, so the allowlist binds it as it binds them
    @Test
    fun `a recurring task whose chat lost access moves on without running`() {
        val client = ScriptedLlmClient()
        val delivery = RecordingDelivery(DeliveryOutcome.Handled)

        withAgentRunner(client) { runner, _ ->
            val tasks = TasksRepository()
            val id = tasks.create(newTask)

            runScheduler(runner, tasks, delivery, AccessPolicy()) {
                eventually { tasks.findForUser(scope.user, id)?.nextFireAt != now }
            }

            assertTrue(client.requests.isEmpty())
            assertTrue(delivery.turns.isEmpty())
        }
    }

    // the allowlist admits a listed group's every member, and somebody removed from it is one no more
    @Test
    fun `a task whose owner left the group is paused without running, and they are told in private`() {
        val client = ScriptedLlmClient()
        val delivery = RecordingDelivery(DeliveryOutcome.Handled)

        withAgentRunner(client) { runner, _ ->
            val tasks = TasksRepository()
            val id = tasks.create(newTask)

            runScheduler(runner, tasks, delivery, AccessPolicy(allowed = setOf(scope.chat.id)), hasLeft = true) {
                eventually { delivery.privateNotices.isNotEmpty() }
            }

            assertTrue(tasks.findForUser(scope.user, id)!!.paused)
            assertTrue(client.requests.isEmpty())
            assertEquals(scope.user, delivery.privateNotices.single())
        }
    }

    // a restart halfway through a delivery would otherwise run the task again from the start
    @Test
    fun `a recurring task has moved on by the time its answer goes out`() {
        withAgentRunner(ScriptedLlmClient(textReply("here is the digest"))) { runner, _ ->
            val tasks = TasksRepository()
            val id = tasks.create(newTask)
            var slotAtDelivery: Instant? = null
            val delivery = RecordingDelivery(DeliveryOutcome.Handled) { slotAtDelivery = tasks.findForUser(scope.user, id)?.nextFireAt }

            runScheduler(runner, tasks, delivery, AccessPolicy(allowed = setOf(scope.chat.id))) { eventually { slotAtDelivery != null } }

            assertEquals(now.plusSeconds(6 * 3600), slotAtDelivery)
        }
    }

    @Test
    fun `a failure another attempt would meet again is not tried again`() {
        val client = ScriptedLlmClient().apply { failWith = LlmException("test", 401, "invalid_api_key") }
        val delivery = RecordingDelivery(DeliveryOutcome.Handled)

        withAgentRunner(client) { runner, _ ->
            val tasks = TasksRepository()
            val id = tasks.create(newTask)

            runScheduler(runner, tasks, delivery, AccessPolicy(allowed = setOf(scope.chat.id))) {
                eventually { tasks.findForUser(scope.user, id)?.nextFireAt != now }
            }

            assertEquals(1, client.requests.size)
            assertTrue(delivery.turns.isEmpty())
            eventually { delivery.notices.isNotEmpty() }
            assertContains(delivery.notices.single(), "couldn't finish it")
        }
    }

    @Test
    fun `a check that prints nothing moves the task on without a turn`() {
        val client = ScriptedLlmClient()
        val delivery = RecordingDelivery(DeliveryOutcome.Handled)

        withAgentRunner(client) { runner, _ ->
            val tasks = TasksRepository()
            val id = tasks.create(newTask.copy(check = "python3 watch.py"))

            runScheduler(runner, tasks, delivery, AccessPolicy(allowed = setOf(scope.chat.id)), sandbox = sandboxPrinting("")) {
                eventually { tasks.findForUser(scope.user, id)?.nextFireAt == now.plusSeconds(6 * 3600) }
            }

            assertTrue(client.requests.isEmpty())
            assertTrue(delivery.turns.isEmpty() && delivery.notices.isEmpty())
        }
    }

    @Test
    fun `what a check prints starts the turn and reaches it`() {
        val client = ScriptedLlmClient(textReply("the price fell"))
        val delivery = RecordingDelivery(DeliveryOutcome.Handled)

        withAgentRunner(client) { runner, _ ->
            val tasks = TasksRepository()
            tasks.create(newTask.copy(check = "python3 watch.py"))

            runScheduler(runner, tasks, delivery, AccessPolicy(allowed = setOf(scope.chat.id)), sandbox = sandboxPrinting("price: 10")) {
                eventually { synchronized(delivery.turns) { delivery.turns.isNotEmpty() } }
            }

            assertContains(client.requests.single().messages.last().toString(), "price: 10")
            assertEquals("the price fell", delivery.turns.single().result.comment)
        }
    }

    @Test
    fun `a check repaired with nothing new to tell ends quietly`() {
        val client = ScriptedLlmClient(quiet)
        val delivery = RecordingDelivery(DeliveryOutcome.Handled)

        withAgentRunner(client) { runner, conversation ->
            val tasks = TasksRepository()
            val id = tasks.create(newTask.copy(check = "python3 watch.py"))

            // one conversation's tasks go in order, so once this one has moved the first is wholly done
            val after = tasks.create(newTask.copy(check = "python3 watch.py", nextFireAt = now.plusMillis(1)))

            val sandbox = sandboxRunning { if (client.requests.isEmpty()) 1 to "KeyError: price" else 0 to "" }
            val scheduler = scheduler(runner, tasks, delivery, AccessPolicy(allowed = setOf(scope.chat.id)), sandbox = sandbox, clock = { now.plusMillis(1) })
            runScheduler(scheduler) { eventually { tasks.findForUser(scope.user, after)?.nextFireAt != now.plusMillis(1) } }

            assertEquals(now.plusSeconds(6 * 3600), tasks.findForUser(scope.user, id)?.nextFireAt)

            val asked = client.requests.single().messages.last().toString()
            assertContains(asked, "KeyError: price")
            assertContains(asked, "`python3 watch.py`, failed: exit code 1.")
            assertFalse("has now failed" in asked, "the first failure has no earlier ones to tell of")
            assertTrue(delivery.notices.isEmpty())
            assertTrue(delivery.turns.all { it.result.outputs.isEmpty() && it.result.comment == null })
            assertTrue(conversation.load(scope).interactions.isEmpty(), "nobody asked, so it is not part of the conversation")
        }
    }

    @Test
    fun `news a quiet repair left behind is posted at once, not at the next fire`() {
        val client = ScriptedLlmClient(quiet, textReply("the price fell"))
        val delivery = RecordingDelivery(DeliveryOutcome.Handled)

        withAgentRunner(client) { runner, _ ->
            val tasks = TasksRepository()
            val id = tasks.create(newTask.copy(check = "python3 watch.py"))

            val sandbox = sandboxRunning { if (client.requests.isEmpty()) 1 to "KeyError" else 0 to "price: 10" }
            runScheduler(runner, tasks, delivery, AccessPolicy(allowed = setOf(scope.chat.id)), sandbox = sandbox) {
                eventually { synchronized(delivery.turns) { delivery.turns.any { it.result.comment != null } } }
            }

            assertContains(client.requests[1].messages.last().toString(), "price: 10")
            assertEquals("the price fell", delivery.turns.last().result.comment)
            assertTrue(delivery.notices.isEmpty())
            assertEquals(now.plusSeconds(6 * 3600), tasks.findForUser(scope.user, id)?.nextFireAt)
        }
    }

    // a turn that gives up quietly would leave its owner to take the silence for no news
    @Test
    fun `a check that stays broken is told of at every fire, also when the turn says nothing`() {
        val client = ScriptedLlmClient(quiet, quiet, quiet)
        val delivery = RecordingDelivery(DeliveryOutcome.Handled)
        val exitCodes = listOf(1, 1, 0, 1)
        var fire = 0

        withAgentRunner(client) { runner, _ ->
            val tasks = TasksRepository()
            val id = tasks.create(newTask.copy(check = "python3 watch.py"))

            var time = now
            val scheduler =
                scheduler(
                    runner,
                    tasks,
                    delivery,
                    AccessPolicy(allowed = setOf(scope.chat.id)),
                    sandbox = sandboxRunning { exitCodes[fire] to "" },
                    clock = { time },
                )

            repeat(exitCodes.size) {
                fire = it
                time = fireOnce(scheduler, tasks, id, time) { delivery.notices.size == exitCodes.take(it + 1).sum() }
            }

            val asked = client.requests.map { it.messages.last().toString() }
            assertEquals(3, asked.size)
            assertFalse("has now failed" in asked[0])
            assertContains(asked[1], "It has now failed 2 times in a row, since 2026-07-28T11:00 Europe/Kyiv")
            assertFalse("has now failed" in asked[2], "a check that passed ends the count")

            assertEquals(3, delivery.notices.size)
            assertContains(delivery.notices[1], "its check has been failing since 2026-07-28T11:00 Europe/Kyiv")
        }
    }

    @Test
    fun `a check broken three fires in a row pauses its task, which counts from the start once resumed`() {
        val client = ScriptedLlmClient(quiet, quiet, quiet, quiet)
        val delivery = RecordingDelivery(DeliveryOutcome.Handled)

        withAgentRunner(client) { runner, _ ->
            val tasks = TasksRepository()
            val id = tasks.create(newTask.copy(check = "python3 watch.py"))

            var time = now
            val scheduler =
                scheduler(
                    runner,
                    tasks,
                    delivery,
                    AccessPolicy(allowed = setOf(scope.chat.id)),
                    sandbox = sandboxRunning { 1 to "403" },
                    clock = { time },
                )

            repeat(3) { time = fireOnce(scheduler, tasks, id, time) { delivery.notices.size == it + 1 } }

            assertEquals(true, tasks.findForUser(scope.user, id)?.paused)
            assertContains(delivery.notices[1], "its check has been failing since")
            assertContains(delivery.notices[2], "is paused after 3 failures in a row")

            tasks.resumeForUser(scope.user, id, time)
            fireOnce(scheduler, tasks, id, time) { delivery.notices.size == 4 }

            assertEquals(false, tasks.findForUser(scope.user, id)?.paused)
            assertFalse("has now failed" in client.requests[3].messages.last().toString())
        }
    }

    // each rewrite is a new command, and counted by the command alone the pause would never come
    @Test
    fun `a check rewritten at every fire and still broken is paused after three all the same`() {
        val tasks = TasksRepository()

        // what the turn's `editTask` comes to
        val client =
            object : LlmClient {
                override suspend fun complete(model: LlmModel, request: ChatRequest): Reply {
                    val task = tasks.listForUser(scope.user).single()
                    tasks.editForUser(scope.user, task, task.copy(check = "${task.check}, rewritten"))

                    return quiet
                }
            }
        val delivery = RecordingDelivery(DeliveryOutcome.Handled)

        withAgentRunner(client) { runner, _ ->
            val id = tasks.create(newTask.copy(check = "v1"))

            var time = now
            val scheduler =
                scheduler(
                    runner, tasks, delivery, AccessPolicy(allowed = setOf(scope.chat.id)),
                    sandbox = sandboxRunning { 1 to "403" }, clock = { time },
                )

            repeat(3) { time = fireOnce(scheduler, tasks, id, time) { delivery.notices.size == it + 1 } }

            val task = tasks.findForUser(scope.user, id)
            assertEquals("v1, rewritten, rewritten, rewritten", task?.check)
            assertEquals(true, task?.paused)
            assertContains(delivery.notices.last(), "is paused after 3 failures in a row")
        }
    }

    @Test
    fun `a task the model declines three times is paused, one that met an outage is not`() {
        fun pausedAfterThree(error: LlmException): Pair<Boolean?, List<String>> {
            val client = ScriptedLlmClient().apply { failWith = error }
            val delivery = RecordingDelivery(DeliveryOutcome.Handled)
            var paused: Boolean? = null

            withAgentRunner(client) { runner, _ ->
                val tasks = TasksRepository()
                val id = tasks.create(newTask)

                var time = now
                val scheduler = scheduler(runner, tasks, delivery, AccessPolicy(allowed = setOf(scope.chat.id)), clock = { time })
                repeat(3) { time = fireOnce(scheduler, tasks, id, time) { delivery.notices.size == it + 1 } }

                paused = tasks.findForUser(scope.user, id)?.paused
            }

            return paused to delivery.notices
        }

        val (declinedPaused, declinedNotices) = pausedAfterThree(LlmException("test", 400, "content_policy_violation"))
        assertEquals(true, declinedPaused)
        assertContains(declinedNotices.last(), "is paused after 3 failures in a row")

        val (outagePaused, outageNotices) = pausedAfterThree(LlmException("test", 401, "invalid_api_key"))
        assertEquals(false, outagePaused)
        assertContains(outageNotices.last(), "couldn't finish it")
    }

    // told at every fire, it would push the person's own conversation out
    @Test
    fun `a turn that says the check is broken needs no notice, and only the first is kept in the history`() {
        fun says(text: String) = toolCallReply(Part.ToolCall("c1", "sendMessage", buildJsonObject { put("text", text) }))
        val client = ScriptedLlmClient(quiet, says("the site refuses me"), textReply(""), says("it still does"), textReply(""))
        val delivery = RecordingDelivery(DeliveryOutcome.Handled)

        withAgentRunner(client) { runner, conversation ->
            val tasks = TasksRepository()
            val id = tasks.create(newTask.copy(check = "python3 watch.py"))

            var time = now
            val checks = AtomicInteger()
            val scheduler =
                scheduler(
                    runner,
                    tasks,
                    delivery,
                    AccessPolicy(allowed = setOf(scope.chat.id)),
                    sandbox = sandboxRunning(onStart = { checks.incrementAndGet() }) { 1 to "403" },
                    clock = { time },
                )

            time = fireOnce(scheduler, tasks, id, time) { delivery.notices.size == 1 }
            // each fire runs the check before its turn and after it, and has remembered the telling by the second
            time = fireOnce(scheduler, tasks, id, time) { checks.get() == 4 }
            fireOnce(scheduler, tasks, id, time) { delivery.notices.size == 2 }

            assertContains(delivery.notices.last(), "is paused after 3 failures in a row")
            assertEquals(2, delivery.turns.count { it.result.outputs.isNotEmpty() })
            assertContains(conversation.load(scope).interactions.single().turns.last().content, "the site refuses me")
        }
    }

    @Test
    fun `a sandbox away with the owner's private chat closed pauses the task and tells its chat`() {
        val client = ScriptedLlmClient()
        val delivery = RecordingDelivery(DeliveryOutcome.PrivateChatClosed)

        withAgentRunner(client) { runner, _ ->
            val tasks = TasksRepository()
            val id = tasks.create(newTask.copy(check = "python3 watch.py", deliverPrivately = true))

            val away = SandboxClient(Http.createClient(MockEngine { throw ConnectException("away") }), "http://sandbox", "test-token")
            runScheduler(runner, tasks, delivery, AccessPolicy(allowed = setOf(scope.chat.id)), sandbox = away) {
                eventually { delivery.notices.isNotEmpty() }
            }

            assertEquals(true, tasks.findForUser(scope.user, id)?.paused)
            assertContains(delivery.notices.single(), "is paused: I can't write to its owner privately")
        }
    }

    // there is nothing in the script to repair, and no sandbox to repair it in
    @Test
    fun `a sandbox that does not answer skips the slot and tells the chat, each time`() {
        val client = ScriptedLlmClient()
        val delivery = RecordingDelivery(DeliveryOutcome.Handled)

        withAgentRunner(client) { runner, _ ->
            val tasks = TasksRepository()
            val id = tasks.create(newTask.copy(check = "python3 watch.py"))

            val away = SandboxClient(Http.createClient(MockEngine { throw ConnectException("away") }), "http://sandbox", "test-token")
            var time = now
            val scheduler = scheduler(runner, tasks, delivery, AccessPolicy(allowed = setOf(scope.chat.id)), sandbox = away, clock = { time })

            repeat(2) { time = fireOnce(scheduler, tasks, id, time) }

            assertTrue(client.requests.isEmpty() && delivery.turns.isEmpty())
            assertEquals(2, delivery.notices.size)
            assertTrue(delivery.notices.all { "the sandbox is unavailable" in it })
        }
    }

    private fun sandboxPrinting(output: String): SandboxClient = sandboxRunning { 0 to output }

    // [run] answers with the exit code and what the command printed
    private fun sandboxRunning(onStart: () -> Unit = {}, run: () -> Pair<Int, String>): SandboxClient {
        val engine =
            MockEngine { request ->
                val (exitCode, output) = run()
                val exec =
                    """{"id":"9b7f0d2c4e6a418d93f5c0b1a2d3e4f5","status":"finished","outcome":{"type":"exited","exitCode":$exitCode},""" +
                            """"startedAt":"2026-09-13T12:00:00Z","finishedAt":"2026-09-13T12:00:01Z","outputEnd":${output.length},""" +
                            """"outputTruncated":false,"stdinOpen":false}"""
                val frames = if (output.isEmpty()) "[]" else """[{"kind":"stdout","text":"$output","end":${output.length}}]"""
                val path = request.url.encodedPath
                if (path.endsWith("/execs")) onStart()
                val body =
                    when {
                        path.endsWith("/output") -> outputPage(frames, nextOffset = output.length.toLong(), complete = true, exec = exec)
                        path.endsWith("/execs") -> started(exec)
                        path == "/v1/sandboxes" -> sandboxInfo("100")
                        path == "/v1/info" -> serverInfo()
                        else -> error("Unexpected request $path")
                    }

                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }

        return SandboxClient(Http.createClient(engine), "http://sandbox", "test-token")
    }

    private suspend fun runScheduler(
        runner: AgentRunner,
        tasks: TasksRepository,
        delivery: OutputDelivery,
        accessPolicy: AccessPolicy,
        hasLeft: Boolean = false,
        sandbox: SandboxClient? = null,
        until: suspend () -> Unit,
    ) = runScheduler(scheduler(runner, tasks, delivery, accessPolicy, hasLeft, sandbox), until)

    private suspend fun runScheduler(scheduler: TaskScheduler, until: suspend () -> Unit) = coroutineScope {
        val job = scheduler.launchIn(this)

        try {
            until()
        } finally {
            job.cancelAndJoin()
        }
    }

    // a tick comes at once on a launch and only half a minute later after that, so each slot is a launch of its own;
    // answers with the slot the task moved to
    private suspend fun fireOnce(
        scheduler: TaskScheduler,
        tasks: TasksRepository,
        id: Long,
        at: Instant,
        settled: () -> Boolean = { true },
    ): Instant {
        val nextSlot = at.plusSeconds(6 * 3600)
        runScheduler(scheduler) { eventually { settled() && tasks.findForUser(scope.user, id)?.nextFireAt == nextSlot } }

        return nextSlot
    }

    private fun scheduler(
        runner: AgentRunner,
        tasks: TasksRepository,
        delivery: OutputDelivery,
        accessPolicy: AccessPolicy,
        hasLeft: Boolean = false,
        sandbox: SandboxClient? = null,
        clock: () -> Instant = { now },
        membership: ChatMembership = TestMembership(hasLeft),
    ) =
        TaskScheduler(
            repo = tasks,
            agentRunner = runner,
            delivery = delivery,
            chatProfiles = { ChatProfile.NONE },
            accessPolicy = accessPolicy,
            membership = membership,
            chatPosting = ChatPosting(),
            fileMemory = FileMemory(),
            sandboxClient = sandbox,
            clock = clock,
        )

    private suspend fun eventually(condition: suspend () -> Boolean) =
        withTimeout(10.seconds) {
            while (!condition()) delay(10.milliseconds)
        }

    private class TestMembership(private val hasLeft: Boolean = false, private val canPost: () -> Boolean = { false }) : ChatMembership {
        override suspend fun hasLeft(chat: ChatRef, user: UserRef) = hasLeft
        override suspend fun canPost(chat: ChatRef) = canPost.invoke()
    }

    private class RecordingDelivery(@Volatile var outcome: DeliveryOutcome, private val onDeliver: suspend () -> Unit = {}) : OutputDelivery {

        val turns = mutableListOf<TurnDelivery>()
        val privateNotices = mutableListOf<UserRef>()
        val notices = mutableListOf<String>()

        override suspend fun deliver(delivery: TurnDelivery): DeliveryOutcome {
            onDeliver()
            synchronized(turns) { turns += delivery }

            return outcome
        }

        override suspend fun deliverUnprompted(destination: Destination, outputs: List<BotOutput>, anchorMessageId: Int?) = outcome

        override suspend fun notify(destination: Destination, text: String): DeliveryOutcome {
            notices += text

            return outcome
        }

        override suspend fun notifyPrivately(person: UserRef, text: String): DeliveryOutcome {
            privateNotices += person

            return outcome
        }
    }
}
