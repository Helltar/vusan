package com.helltar.vusan.tasks

import com.helltar.vusan.config.testConfig
import com.helltar.vusan.i18n.Language
import com.helltar.vusan.infra.Db
import com.helltar.vusan.request.ConversationScope
import com.helltar.vusan.request.Platform
import com.helltar.vusan.request.testChat
import com.helltar.vusan.request.testScope
import com.helltar.vusan.request.testUser
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Instant
import java.time.ZoneId
import kotlin.time.Duration.Companion.hours
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class TasksRepositoryTest {

    private lateinit var tempDir: Path
    private lateinit var repo: TasksRepository

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("vusan-tasks-test")
        runBlocking { Db.connect(testConfig(tempDir.resolve("vusan.db").toString())) }
        repo = TasksRepository()
    }

    @AfterTest
    fun tearDown() {
        runBlocking { Db.disconnect() }
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `paused tasks stay listed and counted but are not due`() = runBlocking {
        val id = createTask(Instant.parse("2026-07-28T08:00:00Z"))

        assertEquals(listOf(id), repo.findDue(Instant.parse("2026-07-28T09:00:00Z")).map { it.id })

        assertTrue(repo.pauseForUser(testUser(100), id))

        assertTrue(repo.findDue(Instant.parse("2026-07-28T09:00:00Z")).isEmpty())
        assertEquals(1, repo.countForUser(testUser(100)))
        assertEquals(listOf(id), repo.listForUser(testUser(100)).map { it.id })
    }

    @Test
    fun `editing a title does not overwrite a concurrent reschedule`() = runBlocking {
        val id = createTask(Instant.parse("2026-07-28T08:00:00Z"))
        val original = assertNotNull(repo.findForUser(testUser(100), id))
        val schedulerNextFire = Instant.parse("2026-07-29T08:00:00Z")

        assertTrue(repo.reschedule(id, firedAt = original.nextFireAt, nextFireAt = schedulerNextFire))
        assertTrue(repo.editForUser(testUser(100), original, original.copy(title = "renamed")))

        val stored = assertNotNull(repo.findForUser(testUser(100), id))
        assertEquals("renamed", stored.title)
        assertEquals(schedulerNextFire, stored.nextFireAt)
    }

    // the other half of the race: a fire takes a whole turn, and its starting schedule is not the one to
    // write back if the owner retimed it meanwhile.
    @Test
    fun `a fire does not move a task its owner retimed while it ran`() = runBlocking {
        val firedAt = Instant.parse("2026-07-28T08:00:00Z")
        val id = createTask(firedAt)
        val original = assertNotNull(repo.findForUser(testUser(100), id))
        val chosenByUser = Instant.parse("2026-08-01T06:00:00Z")

        assertTrue(repo.editForUser(testUser(100), original, original.copy(nextFireAt = chosenByUser)))

        assertFalse(repo.reschedule(id, firedAt = firedAt, nextFireAt = Instant.parse("2026-07-29T08:00:00Z")))
        assertFalse(repo.deleteFinished(id, firedAt = firedAt))

        val stored = assertNotNull(repo.findForUser(testUser(100), id))
        assertEquals(chosenByUser, stored.nextFireAt)
    }

    @Test
    fun `a task that has fired for the last time is gone, not switched off`() = runBlocking {
        val firedAt = Instant.parse("2026-07-28T08:00:00Z")
        val id = createTask(firedAt)

        assertTrue(repo.deleteFinished(id, firedAt = firedAt))

        assertEquals(emptyList(), repo.listForUser(testUser(100)).map { it.id })
        assertEquals(0, repo.countForUser(testUser(100)))
        assertNull(repo.findDue(id, firedAt.plusSeconds(60)))
    }

    @Test
    fun `a task read again before it fires is gone once it is no longer due`() = runBlocking {
        val now = Instant.parse("2026-07-28T09:00:00Z")
        val id = createTask(Instant.parse("2026-07-28T08:00:00Z"))

        assertNotNull(repo.findDue(id, now))

        // whatever the owner did while earlier tasks fired: paused, retimed, deleted
        assertTrue(repo.pauseForUser(testUser(100), id))
        assertNull(repo.findDue(id, now))

        assertTrue(repo.resumeForUser(testUser(100), id, nextFireAt = now.plusSeconds(3600)))
        assertNull(repo.findDue(id, now))

        assertTrue(repo.deleteForUser(testUser(100), id))
        assertNull(repo.findDue(id, now))
    }

    @Test
    fun `losing a chat parks every task scheduled there and nothing else`() = runBlocking {
        val due = Instant.parse("2026-07-28T09:00:00Z")
        val lostChat = -500L

        val first = createTask(Instant.parse("2026-07-28T08:00:00Z"), chatId = lostChat)
        val second = createTask(Instant.parse("2026-07-28T08:30:00Z"), chatId = lostChat)
        val elsewhere = createTask(Instant.parse("2026-07-28T08:45:00Z"), chatId = -600L)

        assertTrue(repo.pauseForChatAccess(testChat(lostChat)).isEmpty())
        assertEquals(listOf(elsewhere), repo.findDue(due).map { it.id })

        assertTrue(assertNotNull(repo.findForUser(testUser(100), first)).paused)
        assertTrue(assertNotNull(repo.findForUser(testUser(100), second)).paused)
    }

    @Test
    fun `regaining access restores only suspended tasks with a remaining slot`() = runBlocking {
        val scope = testScope(userId = 100, chatId = -500)
        val template = newTask(scope, "digest")
        val returnedAt = template.nextFireAt.plusSeconds(5400)
        val future = returnedAt.plusSeconds(1800)
        val recurring = repo.create(template.copy(recurrence = Recurrence.Every(1.hours), deliverPrivately = true))
        val upcoming = repo.create(template.copy(nextFireAt = future))
        val expired = repo.create(template)
        val manual = repo.create(template.copy(nextFireAt = future, deliverPrivately = true))
        assertTrue(repo.pauseForUser(scope.user, manual))

        assertEquals(listOf(recurring), repo.pauseForChatAccess(scope.chat).map { it.id })
        assertTrue(repo.pauseForChatAccess(scope.chat).isEmpty())
        assertTrue(repo.findDue(returnedAt).isEmpty())

        repo.resumeAfterChatAccess(scope.chat, returnedAt)

        val tasks = repo.listForUser(scope.user).associateBy { it.id }
        assertEquals(setOf(recurring, upcoming), tasks.values.filterNot { it.paused }.map { it.id }.toSet())
        assertEquals(future, tasks.getValue(recurring).nextFireAt)
        assertEquals(future, tasks.getValue(upcoming).nextFireAt)
        assertFalse(repo.isPausedForChatAccess(recurring))
        assertFalse(repo.isPausedForChatAccess(expired))
    }

    // a fire can outlast the membership update that pauses its chat: a one-time task that went out is done,
    // and a recurring one moves past the slot it served, so regaining access neither keeps nor repeats them.
    @Test
    fun `a fire that ends after its chat was paused still completes its schedule`() = runBlocking {
        val scope = testScope(userId = 100, chatId = -500)
        val template = newTask(scope, "digest").copy(deliverPrivately = true)
        val firedAt = template.nextFireAt
        val nextSlot = firedAt.plusSeconds(3600)
        val once = repo.create(template)
        val recurring = repo.create(template.copy(recurrence = Recurrence.Every(1.hours)))

        repo.pauseForChatAccess(scope.chat)

        assertTrue(repo.deleteFinished(once, firedAt))
        assertTrue(repo.reschedule(recurring, firedAt, nextSlot))

        repo.resumeAfterChatAccess(scope.chat, firedAt.plusSeconds(60))

        val stored = assertNotNull(repo.findForUser(scope.user, recurring))
        assertEquals(listOf(recurring), repo.listForUser(scope.user).map { it.id })
        assertFalse(stored.paused)
        assertEquals(nextSlot, stored.nextFireAt)
    }

    // a task is an owner's quota and someone's chat, so an unqualified id would let one platform's owner
    // pause, edit and delete another's tasks.
    @Test
    fun `a task belongs to one platform's owner and chat`() = runBlocking {
        val repo = TasksRepository()
        val onTelegram = testScope(userId = 100, chatId = -200, platform = Platform.TELEGRAM)
        val onDiscord = testScope(userId = 100, chatId = -200, platform = Platform.DISCORD)

        val id = repo.create(newTask(onTelegram, "telegram digest"))
        repo.create(newTask(onDiscord, "discord digest"))

        assertNull(repo.findForUser(onDiscord.user, id))
        assertFalse(repo.pauseForUser(onDiscord.user, id))
        assertFalse(repo.deleteForUser(onDiscord.user, id))
        assertNotNull(repo.findForUser(onTelegram.user, id))

        assertEquals(listOf("telegram digest"), repo.listForUser(onTelegram.user).map { it.title })
        assertEquals(listOf("discord digest"), repo.listForUser(onDiscord.user).map { it.title })

        // the same chat number on another platform is a different room, and parking it leaves this one
        // running
        repo.pauseForChatAccess(onDiscord.chat)
        assertTrue(repo.listForUser(onDiscord.user).single().paused)
        assertFalse(assertNotNull(repo.findForUser(onTelegram.user, id)).paused)
    }

    @Test
    fun `a task keeps its language as a code`() = runBlocking {
        val id = repo.create(newTask(testScope(userId = 100, chatId = -200), "digest").copy(language = Language.UKRAINIAN))

        assertEquals(Language.UKRAINIAN, assertNotNull(repo.findForUser(testUser(100), id)).language)

        val stored =
            DriverManager.getConnection("jdbc:sqlite:${tempDir.resolve("vusan.db")}").use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT language FROM scheduled_tasks WHERE id = $id").use { it.getString(1) }
                }
            }

        assertEquals("uk", stored)
    }

    private fun newTask(scope: ConversationScope, title: String) =
        NewScheduledTask(
            scope = scope,
            prompt = "run $title",
            title = title,
            recurrence = Recurrence.Once,
            timezone = ZoneId.of("UTC"),
            nextFireAt = Instant.parse("2026-07-28T12:00:00Z"),
            creatorMessageId = "1",
            creatorThreadId = null,
            creatorUsername = "tester",
            creatorDisplayName = "Test User",
            chatIsPrivate = false,
            language = Language.ENGLISH,
        )

    private suspend fun createTask(nextFireAt: Instant, chatId: Long = 100L): Long =
        repo.create(
            NewScheduledTask(
                scope = testScope(userId = 100, chatId = chatId),
                prompt = "send reminder",
                title = "reminder",
                recurrence = Recurrence.Once,
                timezone = ZoneId.of("UTC"),
                nextFireAt = nextFireAt,
                creatorThreadId = null,
                creatorMessageId = "1",
                creatorUsername = "tester",
                creatorDisplayName = "Test User",
                chatIsPrivate = true,
                language = Language.ENGLISH,
            ),
        )
}
