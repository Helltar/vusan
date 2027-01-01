package com.helltar.vusan.tools.tasks

import com.helltar.vusan.request.Language
import com.helltar.vusan.infra.Db
import com.helltar.vusan.request.RequestContext
import com.helltar.vusan.request.requestContext
import com.helltar.vusan.request.testScope
import com.helltar.vusan.request.testUser
import com.helltar.vusan.tasks.NewScheduledTask
import com.helltar.vusan.tasks.Recurrence
import com.helltar.vusan.tasks.TasksRepository
import com.helltar.vusan.tools.toolFailure
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.runBlocking

class TaskToolsTest {

    private lateinit var tempDir: Path
    private lateinit var repo: TasksRepository

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("vusan-task-tools-test")
        runBlocking { Db.connect(tempDir.resolve("vusan.db").toString()) }
        repo = TasksRepository()
    }

    @AfterTest
    fun tearDown() {
        runBlocking { Db.disconnect() }
        tempDir.toFile().deleteRecursively()
    }

    // every anonymous admin of every group posts under one id: a task of that id would be anybody's
    @Test
    fun `a sender that is no single person gets no task`() = runBlocking {
        val anonymous = requestContext(chatId = -100L, userId = 1_087_968_824L, isPrivate = false)
        val context = anonymous.copy(sender = anonymous.sender.copy(isPerson = false))

        assertContains(toolFailure { tools(context).scheduleTask(prompt = "post the digest", schedule = "every 6h") }, "anonymous admin")
        assertTrue(repo.listForUser(context.user).isEmpty())
    }

    @Test
    fun `pause and resume tools use the same persisted task state as the menu`() = runBlocking {
        val future = Instant.now().plusSeconds(3_600)
        val id = createTask(chatId = 100L, title = "hydrate", nextFireAt = future)
        val tools = tools(requestContext(chatId = 100L, userId = 100L))

        assertContains(tools.pauseTask(id), "Paused task id=$id")
        assertTrue(assertNotNull(repo.findForUser(testUser(100), id)).paused)

        assertContains(tools.resumeTask(id), "Resumed task id=$id")
        val resumed = assertNotNull(repo.findForUser(testUser(100), id))
        assertFalse(resumed.paused)
        assertEquals(future.toEpochMilli(), resumed.nextFireAt.toEpochMilli())
    }

    @Test
    fun `edit tool changes selected fields and preserves schedule and pause`() = runBlocking {
        val future = Instant.now().plusSeconds(3_600)
        val id =
            createTask(
                chatId = 100L,
                title = "old title",
                recurrence = Recurrence.Every(1.hours),
                nextFireAt = future,
            )
        repo.pauseForUser(testUser(100), id)
        val tools = tools(requestContext(chatId = 100L, userId = 100L))

        val result =
            tools.editTask(
                id = id,
                prompt = "send the revised report",
                title = "",
            )

        assertContains(result, "Updated task id=$id")
        val edited = assertNotNull(repo.findForUser(testUser(100), id))
        assertEquals("send the revised report", edited.prompt)
        assertEquals(null, edited.title)
        assertEquals(Recurrence.Every(1.hours), edited.recurrence)
        assertEquals(future.toEpochMilli(), edited.nextFireAt.toEpochMilli())
        assertTrue(edited.paused)
    }

    @Test
    fun `edit tool replaces schedule and timezone`() = runBlocking {
        val beforeEdit = Instant.now()
        val id = createTask(chatId = 100L, title = "morning report")
        val tools = tools(requestContext(chatId = 100L, userId = 100L))

        val result =
            tools.editTask(
                id = id,
                schedule = "cron 30 8 * * *",
                timezone = "Europe/Kyiv",
            )

        assertContains(result, "Updated task id=$id")
        val edited = assertNotNull(repo.findForUser(testUser(100), id))
        assertEquals("Europe/Kyiv", edited.timezone.id)
        assertEquals("30 8 * * *", assertIs<Recurrence.Cron>(edited.recurrence).expression)
        assertTrue(edited.nextFireAt.isAfter(beforeEdit))
        assertFalse(edited.paused)
    }

    @Test
    fun `resume tool advances an elapsed recurring task`() = runBlocking {
        val beforeResume = Instant.now()
        val id =
            createTask(
                chatId = 100L,
                title = "hourly report",
                recurrence = Recurrence.Every(1.hours),
                nextFireAt = beforeResume.minusSeconds(10_800),
            )
        repo.pauseForUser(testUser(100), id)
        val tools = tools(requestContext(chatId = 100L, userId = 100L))

        assertContains(tools.resumeTask(id), "Resumed task id=$id")

        val resumed = assertNotNull(repo.findForUser(testUser(100), id))
        assertFalse(resumed.paused)
        assertTrue(resumed.nextFireAt.isAfter(beforeResume))
    }

    @Test
    fun `resume tool leaves an elapsed one-time task paused`() = runBlocking {
        val id =
            createTask(
                chatId = 100L,
                title = "old reminder",
                nextFireAt = Instant.now().minusSeconds(60),
            )
        repo.pauseForUser(testUser(100), id)
        val tools = tools(requestContext(chatId = 100L, userId = 100L))

        val result = tools.resumeTask(id)

        assertContains(result, "cannot be resumed")
        assertTrue(assertNotNull(repo.findForUser(testUser(100), id)).paused)
    }

    @Test
    fun `group task tools list and change only tasks from the current chat`() = runBlocking {
        val currentId = createTask(chatId = -200L, title = "group report")
        val otherId = createTask(chatId = -300L, title = "other group report")
        val tools =
            tools(
                requestContext(chatId = -200L, userId = 100L, isPrivate = false),
            )

        val listed = tools.listTasks()
        assertContains(listed, "group report")
        assertFalse(listed.contains("other group report"))

        assertContains(tools.pauseTask(otherId), "in this chat")
        assertFalse(assertNotNull(repo.findForUser(testUser(100), otherId)).paused)

        assertContains(tools.editTask(otherId, title = "leaked title"), "in this chat")
        assertEquals("other group report", assertNotNull(repo.findForUser(testUser(100), otherId)).title)

        assertContains(tools.pauseTask(currentId), "Paused task id=$currentId")
        assertTrue(assertNotNull(repo.findForUser(testUser(100), currentId)).paused)

        assertContains(tools.cancelTask(otherId), "in this chat")
        assertNotNull(repo.findForUser(testUser(100), otherId))
        Unit
    }

    @Test
    fun `a group task can deliver to its owner's private chat while staying in the group`() = runBlocking {
        val tools = tools(requestContext(chatId = -200L, userId = 100L, isPrivate = false))

        val result = tools.scheduleTask("send the outage chart", "every 30m", deliverPrivately = true)

        assertContains(result, "delivers to the user's private chat")
        val task = repo.listForUser(testUser(100)).single()
        assertTrue(task.deliverPrivately)
        assertFalse(task.chatIsPrivate)
        assertEquals(testScope(userId = 100, chatId = -200L), task.scope)
        assertContains(tools.listTasks(), "delivers=the user's private chat")
    }

    @Test
    fun `a task made in a private chat never carries the private delivery flag`() = runBlocking {
        val tools = tools(requestContext(chatId = 100L, userId = 100L))

        tools.scheduleTask("send the outage chart", "every 30m", deliverPrivately = true)

        val task = repo.listForUser(testUser(100)).single()
        assertFalse(task.deliverPrivately)
        assertContains(tools.editTask(task.id, deliverPrivately = true), "already has the requested values")
        assertFalse(tools.listTasks().contains("delivers="))
    }

    @Test
    fun `edit tool moves a group task's delivery to the private chat and back`() = runBlocking {
        val id = createTask(chatId = -200L, title = "group report")
        val tools = tools(requestContext(chatId = -200L, userId = 100L, isPrivate = false))

        assertContains(tools.editTask(id, deliverPrivately = true), "delivers=the user's private chat")
        val moved = assertNotNull(repo.findForUser(testUser(100), id))
        assertTrue(moved.deliverPrivately)
        assertEquals("run group report", moved.prompt)

        assertContains(tools.editTask(id, title = "renamed"), "delivers=the user's private chat")
        assertTrue(assertNotNull(repo.findForUser(testUser(100), id)).deliverPrivately)

        assertContains(tools.editTask(id, deliverPrivately = false), "delivers=its chat")
        assertFalse(assertNotNull(repo.findForUser(testUser(100), id)).deliverPrivately)
    }

    @Test
    fun `a group task posting for the chat keeps its owner unnotified`() = runBlocking {
        val tools = tools(requestContext(chatId = -200L, userId = 100L, isPrivate = false))

        assertContains(tools.scheduleTask("post an article", "every 40m", pingOwner = false), "without notifying the user")
        val task = repo.listForUser(testUser(100)).single()
        assertFalse(task.pingOwner)
        assertContains(tools.listTasks(), "notifies=no")

        assertContains(tools.editTask(task.id, pingOwner = true), "notifies=yes")
        assertTrue(assertNotNull(repo.findForUser(testUser(100), task.id)).pingOwner)
        assertFalse(tools.listTasks().contains("notifies="))
    }

    // a private chat notifies anyway, so the flag is neither kept nor reported there as if it held
    @Test
    fun `a private task never reads as unnotified`() = runBlocking {
        val tools = tools(requestContext(chatId = 100L, userId = 100L))

        assertFalse(tools.scheduleTask("water the plants", "every 1h", pingOwner = false).contains("without notifying"))
        val task = repo.listForUser(testUser(100)).single()
        assertTrue(task.pingOwner)
        assertFalse(tools.listTasks().contains("notifies="))
        assertContains(tools.editTask(task.id, pingOwner = false), "already has the requested values")
    }

    // a one-time task answers the message that set it up, which notifies the user whatever the flag says
    @Test
    fun `a one-time group task is not promised to stay quiet`() = runBlocking {
        val tools = tools(requestContext(chatId = -200L, userId = 100L, isPrivate = false))

        assertFalse(tools.scheduleTask("call mom", "once 2099-01-01T09:00", pingOwner = false).contains("without notifying"))
        assertFalse(tools.listTasks().contains("notifies="))
    }

    @Test
    fun `a check is kept with its task, listed, replaced and removed`() = runBlocking {
        val tools = tools(requestContext(chatId = 100L, userId = 100L))

        assertContains(tools.scheduleTask("send what changed", "every 15m", check = " python3 watch.py "), "with a check before each fire")
        val id = repo.listForUser(testUser(100)).single().id
        assertEquals("python3 watch.py", repo.findForUser(testUser(100), id)?.check)
        assertContains(tools.listTasks(), "check=\"python3 watch.py\"")

        assertContains(tools.editTask(id, title = "watch"), "check=set")
        tools.editTask(id, check = "python3 watch2.py")
        assertEquals("python3 watch2.py", repo.findForUser(testUser(100), id)?.check)

        assertContains(tools.editTask(id, check = ""), "check=none")
        assertNull(repo.findForUser(testUser(100), id)?.check)
    }

    // a one-time task whose check found nothing would be deleted without a word
    @Test
    fun `a one-time task takes no check`() = runBlocking {
        val tools = tools(requestContext(chatId = 100L, userId = 100L))

        assertContains(toolFailure { tools.scheduleTask("call mom", "once 2099-01-01T09:00", check = "true") }, "repeating schedule")

        tools.scheduleTask("send what changed", "every 1h", check = "python3 watch.py")
        val id = repo.listForUser(testUser(100)).single().id
        assertContains(toolFailure { tools.editTask(id, schedule = "once 2099-01-01T09:00") }, "repeating schedule")
        assertContains(tools.editTask(id, schedule = "once 2099-01-01T09:00", check = ""), "check=none")
    }

    // repeating, it would go on past the limit of tasks, and past a request to be left alone
    @Test
    fun `a follow-up of the bot's own cannot be made to repeat`() = runBlocking {
        val tools = tools(requestContext(chatId = 100L, userId = 100L))
        val id = createTask(chatId = 100L, title = "exam", selfInitiated = true)

        assertContains(toolFailure { tools.editTask(id, schedule = "every 1h") }, "fires once")
        assertContains(tools.editTask(id, schedule = "once 2099-01-01T09:00"), "Updated task id=$id")
        assertEquals(Recurrence.Once, repo.findForUser(testUser(100), id)?.recurrence)
    }

    @Test
    fun `without a sandbox a check is refused`() = runBlocking {
        val tools = tools(requestContext(chatId = 100L, userId = 100L), sandbox = false)

        assertContains(toolFailure { tools.scheduleTask("send what changed", "every 1h", check = "true") }, "sandbox")
        assertTrue(repo.listForUser(testUser(100)).isEmpty())
    }

    private fun tools(context: RequestContext, sandbox: Boolean = true) =
        TaskTools(repo = repo, context = context, maxTasksPerUser = 5, sandbox = sandbox)

    private suspend fun createTask(
        chatId: Long,
        title: String,
        recurrence: Recurrence = Recurrence.Once,
        nextFireAt: Instant = Instant.now().plusSeconds(3_600),
        selfInitiated: Boolean = false,
    ): Long =
        repo.create(
            NewScheduledTask(
                scope = testScope(userId = 100, chatId = chatId),
                prompt = "run $title",
                title = title,
                recurrence = recurrence,
                timezone = ZoneId.of("UTC"),
                nextFireAt = nextFireAt,
                creatorMessageId = 1,
                creatorThreadId = null,
                creatorUsername = "tester",
                creatorDisplayName = "Test User",
                chatIsPrivate = chatId > 0L,
                language = Language.ENGLISH,
                selfInitiated = selfInitiated,
            ),
        )
}
