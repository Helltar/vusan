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
import com.helltar.vusan.llm.ScriptedLlmClient
import com.helltar.vusan.llm.textReply
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.request.AccessPolicy
import com.helltar.vusan.request.ChatProfile
import com.helltar.vusan.request.UserRef
import com.helltar.vusan.request.testScope
import java.time.Instant
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import com.helltar.vusan.tasks.NewScheduledTask
import com.helltar.vusan.tasks.Recurrence
import com.helltar.vusan.tasks.TasksRepository
import com.helltar.vusan.tasks.destination

class TaskSchedulerFireTest {

    private val now = Instant.parse("2026-07-28T08:00:00Z")
    private val scope = testScope(userId = 100, chatId = -200)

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
        val delivery = RecordingDelivery(DeliveryOutcome.Unreachable)

        withAgentRunner(ScriptedLlmClient(textReply("here is the digest"))) { runner, _ ->
            val tasks = TasksRepository()
            val id = tasks.create(newTask)

            runScheduler(runner, tasks, delivery, AccessPolicy(allowed = setOf(scope.chat.id))) {
                eventually { tasks.isPausedForChatAccess(id) }
            }

            assertEquals(now, tasks.findForUser(scope.user, id)?.nextFireAt, "a paused task keeps its slot")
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

    private suspend fun runScheduler(
        runner: AgentRunner,
        tasks: TasksRepository,
        delivery: OutputDelivery,
        accessPolicy: AccessPolicy,
        until: suspend () -> Unit,
    ) = coroutineScope {
        val scheduler =
            TaskScheduler(
                repo = tasks,
                agentRunner = runner,
                delivery = delivery,
                chatProfiles = { ChatProfile.NONE },
                accessPolicy = accessPolicy,
                chatPosting = ChatPosting(),
                fileMemory = FileMemory(),
                clock = { now },
            )

        val job = scheduler.launchIn(this)

        try {
            until()
        } finally {
            job.cancel()
        }
    }

    private suspend fun eventually(condition: suspend () -> Boolean) =
        withTimeout(10.seconds) {
            while (!condition()) delay(10.milliseconds)
        }

    private class RecordingDelivery(private val outcome: DeliveryOutcome) : OutputDelivery {

        val turns = mutableListOf<TurnDelivery>()

        override suspend fun deliver(delivery: TurnDelivery): DeliveryOutcome {
            synchronized(turns) { turns += delivery }

            return outcome
        }

        override suspend fun deliverUnprompted(destination: Destination, outputs: List<BotOutput>, anchorMessageId: Int?) = outcome

        override suspend fun notify(destination: Destination, text: String) = outcome

        override suspend fun notifyPrivately(person: UserRef, text: String) = outcome
    }
}
