package com.helltar.vusan.telegram.callback

import com.helltar.vusan.telegram.InterfaceIcons
import com.helltar.vusan.i18n.Messages
import com.helltar.vusan.infra.Db
import com.helltar.vusan.request.Language
import com.helltar.vusan.request.testScope
import com.helltar.vusan.tasks.NewScheduledTask
import com.helltar.vusan.tasks.Recurrence
import com.helltar.vusan.tasks.TasksRepository
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CompletableFuture
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.runBlocking
import org.telegram.telegrambots.meta.api.methods.AnswerCallbackQuery
import org.telegram.telegrambots.meta.api.methods.send.SendMessage
import org.telegram.telegrambots.meta.api.objects.message.Message
import org.telegram.telegrambots.meta.api.objects.message.SendMessageResult
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException
import org.telegram.telegrambots.meta.generics.TelegramClient

class TaskTagHandlerTest {

    private lateinit var tempDir: Path
    private lateinit var repo: TasksRepository

    private val requests = mutableListOf<Any>()
    private var refuseReplies = false

    private val english = Messages.of(Language.ENGLISH)

    private val client: TelegramClient =
        Proxy.newProxyInstance(
            TelegramClient::class.java.classLoader,
            arrayOf(TelegramClient::class.java),
        ) { _, method, args ->
            val request = args.single()
            requests += request

            when (method.name) {
                "executeWithResultAsync" ->
                    if (refuseReplies)
                        CompletableFuture.failedFuture(TelegramApiRequestException("Bad Request: query is too old"))
                    else
                        CompletableFuture.completedFuture(SendMessageResult.callbackSuccess())

                "executeAsync" -> CompletableFuture.completedFuture(if (request is AnswerCallbackQuery) true else Message())
                else -> error("unexpected client call: ${method.name}")
            }
        } as TelegramClient

    private fun handler() = TaskTagHandler(client, repo, TaskMenuHandler(client, repo, maxTasksPerUser = 5, icons = InterfaceIcons()))

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("vusan-task-tag-test")
        runBlocking { Db.connect(tempDir.resolve("vusan.db").toString()) }
        repo = TasksRepository()
    }

    @AfterTest
    fun tearDown() {
        runBlocking { Db.disconnect() }
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `the button names the owner and carries the task`() {
        val button = taskTagKeyboard(ownerId = 100L, taskId = 7L, ownerName = "Ann").keyboard.single().single()

        assertEquals("⏰ Ann", button.text)
        assertEquals("tasktag:100:7", button.callbackData)
        assertTrue(handler().handles(button.callbackData))
    }

    @Test
    fun `an owner with no name to show is named by number`() {
        assertEquals("⏰ #100", taskTagKeyboard(ownerId = 100L, taskId = 7L, ownerName = "  ").keyboard.single().single().text)
    }

    // whatever the owner's name and the schedule, the last line, when it runs next, is never what gets cut
    @Test
    fun `a long name and schedule still leave the next run in the alert`() = runBlocking {
        val id =
            createTask(
                ownerId = 100L,
                chatId = -200L,
                recurrence = Recurrence.Cron("0,5,10,15,20,25,30,35,40,45,50,55 0,1,2,3,4,5,6,7,8,9,10,11 * * 1,2,3,4,5"),
                ownerName = "A".repeat(64),
            )

        handler().handleCallback("q1", "tasktag:100:$id", userId = 300L, chatId = -200L, Messages.of(Language.UKRAINIAN))

        val text = assertIs<AnswerCallbackQuery>(requests.single()).text
        assertTrue(text.length <= 200)
        assertContains(text, "Наступний запуск: ")
    }

    // the task menu's own prefix starts the same way; neither handler may take the other's presses
    @Test
    fun `a task menu press is not a tag press`() {
        assertEquals(false, handler().handles("tasks:100:refresh"))
    }

    @Test
    fun `anyone else is told whose task it is and when it runs next`() = runBlocking {
        val id = createTask(ownerId = 100L, chatId = -200L)

        handler().handleCallback("q1", "tasktag:100:$id", userId = 300L, chatId = -200L, english)

        val alert = assertIs<AnswerCallbackQuery>(requests.single())
        assertEquals(true, alert.showAlert)
        assertEquals("⏰ Task #$id · @ann\nRepeats: every 40m\nNext: 2026-12-14 15:23 · Europe/Kyiv", alert.text)
    }

    @Test
    fun `a paused task says so instead of a next run`() = runBlocking {
        val id = createTask(ownerId = 100L, chatId = -200L)
        repo.pauseForUser(testScope(100L, -200L).user, id)

        handler().handleCallback("q1", "tasktag:100:$id", userId = 300L, chatId = -200L, english)

        assertContains(assertIs<AnswerCallbackQuery>(requests.single()).text, "Paused")
    }

    @Test
    fun `the owner gets their task menu, for their eyes only`() = runBlocking {
        val id = createTask(ownerId = 100L, chatId = -200L)

        handler().handleCallback("q1", "tasktag:100:$id", userId = 100L, chatId = -200L, english)

        assertIs<SendMessage>(requests[0])
        assertNull(assertIs<AnswerCallbackQuery>(requests[1]).text)
    }

    // an older client may not show the menu; the alert still answers the press
    @Test
    fun `the owner whose menu is refused gets the alert`() = runBlocking {
        val id = createTask(ownerId = 100L, chatId = -200L)
        refuseReplies = true

        handler().handleCallback("q1", "tasktag:100:$id", userId = 100L, chatId = -200L, english)

        assertContains(assertIs<AnswerCallbackQuery>(requests.last()).text, "Task #$id")
    }

    @Test
    fun `a task that is gone says it has ended`() = runBlocking {
        handler().handleCallback("q1", "tasktag:100:99", userId = 300L, chatId = -200L, english)

        assertEquals(english.taskTagGoneAlert, assertIs<AnswerCallbackQuery>(requests.single()).text)
    }

    // the button travels with the post; in another chat it must not reveal the task
    @Test
    fun `a press in another chat finds no task`() = runBlocking {
        val id = createTask(ownerId = 100L, chatId = -200L)

        handler().handleCallback("q1", "tasktag:100:$id", userId = 300L, chatId = -999L, english)

        assertEquals(english.taskTagGoneAlert, assertIs<AnswerCallbackQuery>(requests.single()).text)
    }

    private suspend fun createTask(
        ownerId: Long,
        chatId: Long,
        recurrence: Recurrence = Recurrence.Every(40.minutes),
        ownerName: String = "ann",
    ): Long =
        repo.create(
            NewScheduledTask(
                scope = testScope(userId = ownerId, chatId = chatId),
                prompt = "post an article",
                title = "articles",
                recurrence = recurrence,
                timezone = ZoneId.of("Europe/Kyiv"),
                nextFireAt = Instant.parse("2026-12-14T13:23:00Z"),
                creatorThreadId = null,
                creatorMessageId = 1,
                creatorUsername = ownerName,
                creatorDisplayName = "Ann",
                chatIsPrivate = false,
                language = Language.ENGLISH,
            ),
        )
}
