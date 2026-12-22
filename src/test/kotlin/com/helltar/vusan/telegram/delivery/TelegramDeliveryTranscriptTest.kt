package com.helltar.vusan.telegram.delivery

import com.helltar.vusan.delivery.Destination
import com.helltar.vusan.request.Language
import com.helltar.vusan.i18n.Messages
import com.helltar.vusan.outbox.AgentResult
import com.helltar.vusan.grouplog.GroupLogRepository
import com.helltar.vusan.infra.Db
import com.helltar.vusan.outbox.BotOutbox
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.request.requestContext
import com.helltar.vusan.request.testChat
import java.io.Serializable
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CompletableFuture
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.telegram.telegrambots.meta.api.methods.send.SendMessage
import org.telegram.telegrambots.meta.api.objects.ApiResponse
import org.telegram.telegrambots.meta.api.objects.chat.Chat
import org.telegram.telegrambots.meta.api.objects.message.Message
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException
import org.telegram.telegrambots.meta.generics.TelegramClient

class TelegramDeliveryTranscriptTest {

    private lateinit var tempDir: Path

    private val acceptingClient: TelegramClient =
        Proxy.newProxyInstance(
            TelegramClient::class.java.classLoader,
            arrayOf(TelegramClient::class.java),
        ) { _, method, args ->
            check(method.name == "executeAsync") { "unexpected client call: ${method.name}" }
            CompletableFuture.completedFuture(if (args.single() is SendMessage) Message() else true)
        } as TelegramClient

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("vusan-delivery-transcript-test")
        runBlocking { Db.connect(tempDir.resolve("vusan.db").toString()) }
    }

    @AfterTest
    fun tearDown() {
        runBlocking { Db.disconnect() }
        tempDir.toFile().deleteRecursively()
    }

    // a queued turn reads the transcript as soon as this one ends, before delivery recorded anything, so the
    // plan must already be there under its own time.
    @Test
    fun `a plan announced mid-turn is in the transcript from the moment it appeared, and only once`() = runBlocking {
        val groupLog = GroupLogRepository()
        val delivery = TelegramDelivery(acceptingClient, groupLog = groupLog)

        delivery.recordPostedMidTurn(
            requestContext(chatId = CHAT_ID, userId = 2, messageId = 77, isPrivate = false),
            "I will build the game",
        )

        assertEquals(listOf("I will build the game"), transcript(groupLog).map { it.text })

        val outbox =
            BotOutbox().apply {
                recordDelivered("I will build the game")
                enqueueText("here it is")
            }

        val message = groupMessage()
        delivery.answer(AgentResult(outputs = outbox.pending, comment = null), message.destination, message.messageId, message.from?.id, Messages.of(Language.ENGLISH))

        val lines = transcript(groupLog)

        assertEquals(listOf("I will build the game", "here it is"), lines.map { it.text })
        assertEquals(listOf(77, 77), lines.map { it.replyToMessageId })
    }

    // a forum's transcript names the topic each line was said in; a bot line without one reads as General
    @Test
    fun `the bot's lines are recorded in the forum topic they were said in`() = runBlocking {
        val groupLog = GroupLogRepository()
        val delivery = TelegramDelivery(acceptingClient, groupLog = groupLog)
        val inTopic = requestContext(chatId = CHAT_ID, userId = 2, messageId = 77, isPrivate = false)

        delivery.recordPostedMidTurn(inTopic.copy(chat = inTopic.chat.copy(threadId = 5)), "I will look into it")
        delivery.answer(
            AgentResult(outputs = BotOutbox().apply { enqueueText("found it") }.pending, comment = null),
            Destination(testChat(CHAT_ID), threadId = 5),
            anchorMessageId = 77,
            sender = 2,
            messages = Messages.of(Language.ENGLISH),
        )

        assertEquals(listOf(5, 5), transcript(groupLog).map { it.threadId })
    }

    @Test
    fun `what a turn says mid-run in a private chat stays out of the transcript`() = runBlocking {
        val groupLog = GroupLogRepository()

        TelegramDelivery(acceptingClient, groupLog = groupLog)
            .recordPostedMidTurn(requestContext(chatId = 2, userId = 2, isPrivate = true), "I will build the game")

        assertTrue(groupLog.recent(testChat(2), limit = 10, since = Instant.EPOCH).isEmpty())
    }

    @Test
    fun `only what the bot says on its own is marked unprompted`() = runBlocking {
        val groupLog = GroupLogRepository()
        val delivery = TelegramDelivery(acceptingClient, groupLog = groupLog)
        val message = groupMessage()

        delivery.send(message, AgentResult(outputs = emptyList(), comment = "the ferry leaves at nine"))
        delivery.deliverUnprompted(message.destination, listOf(BotOutput.Text("morning")), 77)

        assertEquals(
            listOf("the ferry leaves at nine" to false, "morning" to true),
            transcript(groupLog).map { it.text to it.unprompted },
        )
    }

    // a send refused after every fallback never reached the chat, so the transcript must not claim it, and
    // its caption goes out alone
    @Test
    fun `a send that fails after every fallback leaves no transcript row and sends its caption as text`() = runBlocking {
        val groupLog = GroupLogRepository()
        val client = RefusingClient()
        val outbox = BotOutbox().apply { enqueue(BotOutput.Photo(byteArrayOf(1), "chart.png")) }

        TelegramDelivery(client.proxy, groupLog = groupLog)
            .send(groupMessage(), AgentResult(outputs = outbox.pending, comment = "Here is the chart"))

        assertTrue(transcript(groupLog).isEmpty())
        // the caption's text fallback inside the photo chain, then the comment on its own
        assertEquals(2, client.requests.count { it == "SendMessage" })
    }

    private class RefusingClient {

        val requests = mutableListOf<String>()

        val proxy: TelegramClient =
            Proxy.newProxyInstance(
                TelegramClient::class.java.classLoader,
                arrayOf(TelegramClient::class.java),
            ) { _, method, args ->
                check(method.name == "executeAsync") { "unexpected client call: ${method.name}" }
                requests += args.single()::class.java.simpleName

                CompletableFuture.failedFuture<Any>(
                    TelegramApiRequestException(
                        "Error executing request",
                        ApiResponse.builder<Serializable>()
                            .ok(false)
                            .errorCode(400)
                            .errorDescription("Bad Request: message is too long")
                            .build(),
                    ),
                )
            } as TelegramClient
    }

    private suspend fun transcript(groupLog: GroupLogRepository) =
        groupLog.recent(testChat(CHAT_ID), limit = 10, since = Instant.EPOCH)

    private fun groupMessage() =
        Message().apply {
            messageId = 77
            chat = Chat.builder().id(CHAT_ID).type("supergroup").build()
        }

    private companion object {
        const val CHAT_ID = -7L
    }
}
