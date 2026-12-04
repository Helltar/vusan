package com.helltar.vusan.telegram.callback

import com.helltar.vusan.agent.ChatErasure
import com.helltar.vusan.agent.conversation.ConversationRepository
import com.helltar.vusan.agent.grouplog.GroupLogEntry
import com.helltar.vusan.agent.grouplog.GroupLogRepository
import com.helltar.vusan.agent.grouplog.LogFilter
import com.helltar.vusan.agent.memory.MemoryRepository
import com.helltar.vusan.config.testConfig
import com.helltar.vusan.i18n.Language
import com.helltar.vusan.i18n.Messages
import com.helltar.vusan.infra.Db
import com.helltar.vusan.request.testChat
import com.helltar.vusan.telegram.FAKE_CLIENT_CALLS
import com.helltar.vusan.telegram.answering
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CompletableFuture
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.telegram.telegrambots.meta.api.methods.AnswerCallbackQuery
import org.telegram.telegrambots.meta.api.methods.groupadministration.GetChat
import org.telegram.telegrambots.meta.api.methods.send.SendMessage
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText
import org.telegram.telegrambots.meta.api.objects.message.Message
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException
import org.telegram.telegrambots.meta.generics.TelegramClient

class ForgetMenuHandlerTest {

    private lateinit var tempDir: Path

    private val groupLog = GroupLogRepository(ZoneOffset.UTC)
    private val erasure = ChatErasure(groupLog, MemoryRepository(), ConversationRepository()) {}
    private val messages = Messages.of(Language.ENGLISH)
    private val client = RecordingClient()
    private val menu = ForgetMenuHandler(client.proxy, erasure, ZoneOffset.UTC)

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("vusan-forget-menu-test")
        runBlocking { Db.connect(testConfig(tempDir.resolve("vusan.db").toString())) }
    }

    @AfterTest
    fun tearDown() {
        runBlocking { Db.disconnect() }
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `with nothing recorded the menu says so`() = runBlocking {
        menu.sendMenu(OWNER_CHAT, messages)

        assertEquals(listOf(messages.forgetMenuEmpty), client.texts)
    }

    @Test
    fun `the menu lists each group by title, falling back to its id, with its message count`() = runBlocking {
        record("1")
        record("2")

        menu.sendMenu(OWNER_CHAT, messages)

        assertEquals(messages.forgetMenuTitle, client.texts.single())
        assertEquals(listOf("-1001234567890 · 2", messages.forgetCancelButton), client.buttons.last().map { it.first })
        assertEquals("forget:pick:-1001234567890", client.buttons.last().first().second)
    }

    @Test
    fun `a group is picked, its scope chosen and confirmed, and then it is gone`() = runBlocking {
        record("1")

        press("forget:pick:-1001234567890")
        assertContains(client.texts.last(), "1 messages, from 2026-08-04 to 2026-08-04")
        assertEquals(listOf("forget:log:-1001234567890", "forget:all:-1001234567890", "forget:cancel"), client.buttons.last().map { it.second })

        press("forget:all:-1001234567890")
        assertEquals(messages.forgetConfirmation("-1001234567890", everything = true), client.texts.last())

        press("forget:yes-all:-1001234567890")
        assertContains(client.texts.last(), "Forgot «-1001234567890»: 1 messages")
        assertTrue(groupLog.page(LogFilter.wholeChat(GROUP), 10).isEmpty())
        assertEquals(listOf<String?>(null, null, null), client.alerts)
    }

    @Test
    fun `cancel forgets nothing`() = runBlocking {
        record("1")

        press("forget:cancel")

        assertEquals(messages.forgetCancelledReply, client.texts.last())
        assertEquals(1, groupLog.page(LogFilter.wholeChat(GROUP), 10).size)
    }

    @Test
    fun `a press this menu cannot read is answered with an alert`() = runBlocking {
        press("forget:pick:-42")
        press("forget:wipe:-1001234567890")

        assertEquals(listOf<String?>(messages.forgetUnavailableAlert, messages.forgetUnavailableAlert), client.alerts)
    }

    private suspend fun press(data: String) {
        menu.handleCallback("query", data, OWNER_CHAT, MENU_MESSAGE, messages)
    }

    private suspend fun record(messageId: String) {
        groupLog.record(GroupLogEntry(GROUP, messageId, "text", Instant.parse("2026-08-04T12:00:00Z"), senderId = "1", text = "hello"))
    }

    private class RecordingClient {

        val texts = mutableListOf<String>()
        val buttons = mutableListOf<List<Pair<String, String>>>()
        val alerts = mutableListOf<String?>()

        val proxy: TelegramClient =
            Proxy.newProxyInstance(TelegramClient::class.java.classLoader, arrayOf(TelegramClient::class.java)) { _, method, args ->
                check(method.name in FAKE_CLIENT_CALLS) { "unexpected client call: ${method.name}" }
                handle(args.single()).answering(method)
            } as TelegramClient

        private fun handle(request: Any): CompletableFuture<Any> =
            when (request) {
                // the bot left the group, or never read its title: the menu names it by its id
                is GetChat -> CompletableFuture.failedFuture(TelegramApiRequestException("Bad Request: chat not found"))

                is SendMessage -> {
                    texts += request.text
                    record(request.replyMarkup as? InlineKeyboardMarkup)
                    CompletableFuture.completedFuture(Message())
                }

                is EditMessageText -> {
                    texts += request.text
                    record(request.replyMarkup)
                    CompletableFuture.completedFuture(Message())
                }

                is AnswerCallbackQuery -> {
                    alerts += request.text
                    CompletableFuture.completedFuture(true)
                }

                else -> error("unexpected request: ${request.javaClass.simpleName}")
            }

        private fun record(keyboard: InlineKeyboardMarkup?) {
            keyboard?.let { buttons += it.keyboard.flatten().map { button -> button.text to button.callbackData } }
        }
    }

    private companion object {
        const val OWNER_CHAT = 7L
        const val MENU_MESSAGE = 99
        val GROUP = testChat(-1001234567890)
    }
}
