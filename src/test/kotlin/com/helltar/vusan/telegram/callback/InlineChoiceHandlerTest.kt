package com.helltar.vusan.telegram.callback

import com.helltar.vusan.request.Language
import com.helltar.vusan.i18n.Messages
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.request.AttachedFile
import com.helltar.vusan.request.AttachedFileKind
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.telegram.telegrambots.meta.api.methods.AnswerCallbackQuery
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText
import org.telegram.telegrambots.meta.api.objects.message.Message
import org.telegram.telegrambots.meta.generics.TelegramClient

class InlineChoiceHandlerTest {

    private val messages = Messages.of(Language.ENGLISH)

    @Test
    fun `owner selection removes buttons and returns the selected option`() = runBlocking {
        val client = RecordingClient()
        val handler = InlineChoiceHandler(client.proxy) { _ -> 3L }
        val keyboard = inlineChoiceKeyboard(choice())

        val selection =
            handler.handleCallback(
                callbackQueryId = "query",
                callbackData = "choice:42:3:1:5",
                userId = 42L,
                chatId = -7L,
                messageId = 9,
                question = "Which format?",
                keyboard = keyboard,
                messages = messages,
            )

        assertEquals(InlineChoiceSelection("Which format?", "DOCX", originMessageId = 5), selection)

        val edit = assertIs<EditMessageText>(client.requests.first())
        assertEquals("Which format?\n\n✅ Selected: DOCX", edit.text)
        assertNotNull(edit.replyMarkup)
        assertTrue(edit.replyMarkup.keyboard.isEmpty())
        assertIs<AnswerCallbackQuery>(client.requests.last())
        Unit
    }

    // the answer lands under the message that started the exchange, not the bot's question, and a task set up
    // by the selection anchors to the same message.
    @Test
    fun `a question asked without a message of its own carries no origin`() = runBlocking {
        val client = RecordingClient()
        val handler = InlineChoiceHandler(client.proxy) { _ -> 3L }
        val keyboard = inlineChoiceKeyboard(choice(originMessageId = null))

        val selection =
            handler.handleCallback(
                callbackQueryId = "query",
                callbackData = "choice:42:3:0:0",
                userId = 42L,
                chatId = -7L,
                messageId = 9,
                question = "Which format?",
                keyboard = keyboard,
                messages = messages,
            )

        assertEquals(InlineChoiceSelection("Which format?", "PDF"), selection)
    }

    @Test
    fun `same choice message can only be consumed once`() = runBlocking {
        val client = RecordingClient()
        val handler = InlineChoiceHandler(client.proxy) { _ -> 3L }
        val keyboard = inlineChoiceKeyboard(choice())

        val first =
            handler.handleCallback("first", "choice:42:3:0:5", 42L, -7L, 9, "Which format?", keyboard, messages)

        client.requests.clear()

        val second =
            handler.handleCallback("second", "choice:42:3:1:5", 42L, -7L, 9, "Which format?", keyboard, messages)

        assertNotNull(first)
        assertNull(second)
        val answer = assertIs<AnswerCallbackQuery>(client.requests.single())
        assertEquals(true, answer.showAlert)
        assertContains(assertNotNull(answer.text), "no longer available")
    }

    @Test
    fun `another user cannot answer the choice`() = runBlocking {
        val client = RecordingClient()
        val handler = InlineChoiceHandler(client.proxy) { _ -> 3L }

        val selection =
            handler.handleCallback(
                callbackQueryId = "query",
                callbackData = "choice:42:3:0:5",
                userId = 99L,
                chatId = -7L,
                messageId = 9,
                question = "Which format?",
                keyboard = inlineChoiceKeyboard(choice()),
                messages = messages,
            )

        assertNull(selection)
        assertFalse(client.requests.any { it is EditMessageText })
        val answer = assertIs<AnswerCallbackQuery>(client.requests.single())
        assertEquals(true, answer.showAlert)
        assertContains(assertNotNull(answer.text), "someone else")
    }

    @Test
    fun `choice from a cleared history is unavailable`() = runBlocking {
        val client = RecordingClient()
        var currentRevision = 3L
        val handler = InlineChoiceHandler(client.proxy) { _ -> currentRevision }
        val keyboard = inlineChoiceKeyboard(choice())
        currentRevision = 4L

        val selection =
            handler.handleCallback(
                callbackQueryId = "query",
                callbackData = "choice:42:3:0:5",
                userId = 42L,
                chatId = -7L,
                messageId = 9,
                question = "Which format?",
                keyboard = keyboard,
                messages = messages,
            )

        assertNull(selection)
        assertFalse(client.requests.any { it is EditMessageText })
        val answer = assertIs<AnswerCallbackQuery>(client.requests.single())
        assertEquals(true, answer.showAlert)
        assertContains(assertNotNull(answer.text), "no longer available")
    }

    // telegram caps callback_data at 64 bytes, and the origin message id is a fourth field. each at its
    // widest: a user id up to 52 significant bits, a 32-bit message id, a one-digit option index, and a
    // revision growing by one per `/clear`.
    @Test
    fun `callback data of the widest possible choice still fits telegram's limit`() {
        val keyboard =
            inlineChoiceKeyboard(
                BotOutput.InlineChoice(
                    question = "Which format?",
                    options = List(10) { "option $it" },
                    ownerId = 4503599627370495,
                    historyRevision = 999_999_999L,
                    originMessageId = Int.MAX_VALUE,
                ),
            )

        keyboard.keyboard.flatten().forEach {
            val bytes = it.callbackData.toByteArray().size
            assertTrue(bytes <= 64, "callback data is $bytes bytes: ${it.callbackData}")
        }
    }

    // the selection turn has no message of its own, so a photo the question was about reaches it only through
    // the parked slot.
    @Test
    fun `an attachment parked with a question survives until the selection`() {
        val handler = InlineChoiceHandler(RecordingClient().proxy) { _ -> 3L }

        handler.parkAttachment(chatId = -7L, userId = 42L, originMessageId = 5, file = photo())

        assertEquals("photo.jpg", handler.parkedAttachment(chatId = -7L, userId = 42L, originMessageId = 5)?.name)
        assertNull(handler.parkedAttachment(chatId = -7L, userId = 99L, originMessageId = 5))
        assertNull(handler.parkedAttachment(chatId = -8L, userId = 42L, originMessageId = 5))
    }

    // the earlier buttons still work, and would otherwise edit the later photo
    @Test
    fun `each question keeps the attachment it was about`() {
        val handler = InlineChoiceHandler(RecordingClient().proxy) { _ -> 3L }

        handler.parkAttachment(chatId = -7L, userId = 42L, originMessageId = 5, file = photo("first.jpg"))
        handler.parkAttachment(chatId = -7L, userId = 42L, originMessageId = 6, file = photo("second.jpg"))

        assertEquals("first.jpg", handler.parkedAttachment(chatId = -7L, userId = 42L, originMessageId = 5)?.name)
        assertEquals("second.jpg", handler.parkedAttachment(chatId = -7L, userId = 42L, originMessageId = 6)?.name)
    }

    @Test
    fun `a turn without a question clears the attachment of one that names no message`() {
        val handler = InlineChoiceHandler(RecordingClient().proxy) { _ -> 3L }

        handler.parkAttachment(chatId = -7L, userId = 42L, originMessageId = null, file = photo())
        handler.parkAttachment(chatId = -7L, userId = 42L, originMessageId = null, file = null)

        assertNull(handler.parkedAttachment(chatId = -7L, userId = 42L, originMessageId = null))
    }

    private fun photo(name: String = "photo.jpg") =
        AttachedFile(
            name = name,
            fileSizeBytes = 1000L,
            mimeType = "image/jpeg",
            kind = AttachedFileKind.IMAGE,
            loadBytes = { error("bytes are never read here") },
        )

    private fun choice(originMessageId: Int? = 5) =
        BotOutput.InlineChoice(
            question = "Which format?",
            options = listOf("PDF", "DOCX"),
            ownerId = 42,
            historyRevision = 3L,
            originMessageId = originMessageId,
        )

    private class RecordingClient {
        val requests = mutableListOf<Any>()

        val proxy: TelegramClient =
            Proxy.newProxyInstance(
                TelegramClient::class.java.classLoader,
                arrayOf(TelegramClient::class.java),
            ) { _, method, args ->
                check(method.name == "executeAsync") { "unexpected client call: ${method.name}" }
                handle(args.single())
            } as TelegramClient

        private fun handle(request: Any): CompletableFuture<Any> {
            requests += request

            return CompletableFuture.completedFuture(if (request is AnswerCallbackQuery) true else Message())
        }
    }
}
