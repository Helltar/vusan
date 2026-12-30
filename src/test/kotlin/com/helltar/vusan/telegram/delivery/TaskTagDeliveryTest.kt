package com.helltar.vusan.telegram.delivery

import com.helltar.vusan.delivery.Attribution
import com.helltar.vusan.delivery.DeliveryOutcome
import com.helltar.vusan.delivery.Destination
import com.helltar.vusan.delivery.Standalone
import com.helltar.vusan.delivery.TurnDelivery
import com.helltar.vusan.outbox.AgentResult
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.outbox.OutboxItem
import com.helltar.vusan.request.Language
import com.helltar.vusan.request.testChat
import com.helltar.vusan.request.testUser
import com.helltar.vusan.telegram.FAKE_CLIENT_CALLS
import com.helltar.vusan.telegram.answering
import java.io.Serializable
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.telegram.telegrambots.meta.api.methods.send.SendDocument
import org.telegram.telegrambots.meta.api.methods.send.SendMediaGroup
import org.telegram.telegrambots.meta.api.methods.send.SendMessage
import org.telegram.telegrambots.meta.api.methods.send.SendPhoto
import org.telegram.telegrambots.meta.api.methods.send.SendSticker
import org.telegram.telegrambots.meta.api.objects.ApiResponse
import org.telegram.telegrambots.meta.api.objects.message.Message
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup
import org.telegram.telegrambots.meta.api.objects.replykeyboard.ReplyKeyboard
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException
import org.telegram.telegrambots.meta.generics.TelegramClient

// how a group task's answer says whose it is: a button under it, a ping nobody sees, a message of its own for
// whatever found no place, and for a follow-up a plain mention once its message is gone.
class TaskTagDeliveryTest {

    private val ping = "<a href=\"tg://user?id=100\">\u2060</a>"

    private val recurring =
        Attribution(
            person = testUser(100),
            displayName = "Helltar",
            username = "helltar",
            anchorMessageId = null,
            standalone = Standalone.Tag(taskId = 7L, title = null, ping = true),
        )

    @Test
    fun `a recurring answer carries the owner's button and a hidden ping on its words`() = runBlocking {
        val client = RecordingClient()

        deliver(client, AgentResult(outputs = emptyList(), comment = "Fresh article"), recurring)

        val sent = client.sent.single()
        assertEquals("${ping}Fresh article", sent.text)
        assertEquals("⏰ Helltar", sent.button)
        assertEquals("tasktag:100:7", sent.callbackData)
        assertNull(sent.replyTo)
    }

    @Test
    fun `a task for the chat carries the button and pings nobody`() = runBlocking {
        val client = RecordingClient()

        deliver(client, AgentResult(outputs = emptyList(), comment = "Fresh article"), recurring.withPing(false))

        assertEquals("Fresh article", client.sent.single().text)
        assertEquals("⏰ Helltar", client.sent.single().button)
    }

    @Test
    fun `the button goes under the last message and the ping on the first words`() = runBlocking {
        val client = RecordingClient()
        val outputs = listOf(BotOutput.Text("one"), BotOutput.Text("two")).map { OutboxItem(it, toPrivate = false) }

        deliver(client, AgentResult(outputs = outputs, comment = null), recurring)

        assertEquals(listOf("${ping}one", "two"), client.sent.map { it.text })
        assertEquals(listOf(null, "⏰ Helltar"), client.sent.map { it.button })
    }

    @Test
    fun `one photo carries both on its caption`() = runBlocking {
        val client = RecordingClient()
        val photo = OutboxItem(BotOutput.Photo(byteArrayOf(1), "a.png"), toPrivate = false)

        deliver(client, AgentResult(outputs = listOf(photo), comment = "Look"), recurring)

        val sent = client.sent.single()
        assertEquals("SendPhoto", sent.kind)
        assertEquals("${ping}Look", sent.text)
        assertEquals("⏰ Helltar", sent.button)
    }

    // an album takes no caption here and no buttons at all, so the words after it carry both
    @Test
    fun `the words after an album carry the tag`() = runBlocking {
        val client = RecordingClient()

        deliver(client, AgentResult(outputs = listOf(album()), comment = "Three pictures"), recurring)

        assertEquals(listOf("SendMediaGroup", "SendMessage"), client.sent.map { it.kind })
        assertEquals("${ping}Three pictures", client.sent.last().text)
        assertEquals("⏰ Helltar", client.sent.last().button)
    }

    @Test
    fun `an album with no words gets a message of its own named after the task`() = runBlocking {
        val client = RecordingClient()
        val titled = recurring.copy(standalone = Standalone.Tag(taskId = 7L, title = "Cats & <dogs>", ping = true))

        deliver(client, AgentResult(outputs = listOf(album()), comment = null), titled)

        assertEquals(listOf("SendMediaGroup", "SendMessage"), client.sent.map { it.kind })
        assertEquals("${ping}Cats &amp; &lt;dogs&gt;", client.sent.last().text)
        assertEquals("⏰ Helltar", client.sent.last().button)
    }

    // a sticker has no words for the ping, so the button moves with it onto a message of its own
    @Test
    fun `a sticker alone is followed by the tag message`() = runBlocking {
        val client = RecordingClient()
        val sticker = OutboxItem(BotOutput.Sticker("file-id", catalogId = 1L), toPrivate = false)

        deliver(client, AgentResult(outputs = listOf(sticker), comment = null), recurring)

        assertEquals(listOf("SendSticker", "SendMessage"), client.sent.map { it.kind })
        assertNull(client.sent.first().button)
        assertEquals("${ping}Scheduled task", client.sent.last().text)
    }

    @Test
    fun `a fire that chose silence sends nothing at all`() = runBlocking {
        val client = RecordingClient()

        deliver(client, AgentResult(outputs = emptyList(), comment = null), recurring)

        assertTrue(client.sent.isEmpty())
    }

    @Test
    fun `a one-time answer under its message carries no button`() = runBlocking {
        val client = RecordingClient()
        val once = recurring.copy(anchorMessageId = 12, standalone = Standalone.Tag(7L, null, ping = false))

        deliver(client, AgentResult(outputs = emptyList(), comment = "Call mom"), once)

        val sent = client.sent.single()
        assertEquals(12, sent.replyTo)
        assertNull(sent.button)
    }

    @Test
    fun `a one-time answer whose message is gone stands alone with its tag`() = runBlocking {
        val client = RecordingClient(missingReply = true)
        val once = recurring.copy(anchorMessageId = 12)

        deliver(client, AgentResult(outputs = emptyList(), comment = "Call mom"), once)

        val sent = client.sent.single()
        assertNull(sent.replyTo)
        assertEquals("${ping}Call mom", sent.text)
        assertEquals("⏰ Helltar", sent.button)
    }

    @Test
    fun `a follow-up whose message is gone is followed by a plain mention`() = runBlocking {
        val client = RecordingClient(missingReply = true)
        val followUp = recurring.copy(anchorMessageId = 12, standalone = Standalone.Mention)

        deliver(client, AgentResult(outputs = emptyList(), comment = "How did the exam go?"), followUp)

        assertEquals(listOf("How did the exam go?", "@helltar"), client.sent.map { it.text })
        assertTrue(client.sent.all { it.button == null })
    }

    @Test
    fun `a follow-up under its message mentions nobody`() = runBlocking {
        val client = RecordingClient()
        val followUp = recurring.copy(anchorMessageId = 12, standalone = Standalone.Mention)

        deliver(client, AgentResult(outputs = emptyList(), comment = "How did the exam go?"), followUp)

        assertEquals(listOf("How did the exam go?"), client.sent.map { it.text })
    }

    // the whole answer went to the owner's private chat: the group has nothing for a tag to stand under
    @Test
    fun `an answer sent only privately leaves the group alone`() = runBlocking {
        val client = RecordingClient()
        val private = OutboxItem(BotOutput.Text("just for you"), toPrivate = true)

        deliver(client, AgentResult(outputs = listOf(private), comment = null, commentToPrivate = true), recurring)

        assertEquals(listOf("100"), client.sent.map { it.chatId })
        assertNull(client.sent.single().button)
    }

    @Test
    fun `a follow-up sent only privately mentions nobody in the group`() = runBlocking {
        val client = RecordingClient()
        val followUp = recurring.copy(standalone = Standalone.Mention)
        val private = OutboxItem(BotOutput.Text("how did it go?"), toPrivate = true)

        deliver(client, AgentResult(outputs = listOf(private), comment = null), followUp)

        assertEquals(listOf("100"), client.sent.map { it.chatId })
    }

    @Test
    fun `a reaction alone gets no tag message`() = runBlocking {
        val client = RecordingClient()
        val reaction = OutboxItem(BotOutput.Reaction(messageId = 5, emoji = "👍"), toPrivate = false)

        deliver(client, AgentResult(outputs = listOf(reaction), comment = null), recurring)

        assertTrue(client.sent.isEmpty())
    }

    // words telegram refuses as HTML go as a file, where a mention notifies nobody: the button stays on the file,
    // and the ping comes after it in a message of its own
    @Test
    fun `words refused as HTML lose no ping and never show its markup`() = runBlocking {
        val client = RecordingClient(refuse = { it.text?.contains("<b>oops") == true && it.parseMode.equals("html", ignoreCase = true) }, refusal = "Bad Request: can't parse entities")

        deliver(client, AgentResult(outputs = emptyList(), comment = "broken <b>oops"), recurring)

        assertEquals(listOf("SendDocument", "SendMessage"), client.sent.map { it.kind })
        assertEquals("⏰ Helltar", client.sent.first().button)
        assertEquals("${ping}Scheduled task", client.sent.last().text)
        assertNull(client.sent.last().button)
        assertTrue(client.sent.none { it.parseMode == null && it.text?.contains("tg://user") == true })
    }

    @Test
    fun `a failed first message hands its ping on without a second button`() = runBlocking {
        val client = RecordingClient(refuse = { it.text?.endsWith("one") == true })
        val outputs = listOf(BotOutput.Text("one"), BotOutput.Text("two")).map { OutboxItem(it, toPrivate = false) }

        deliver(client, AgentResult(outputs = outputs, comment = null), recurring)

        assertEquals(listOf("two", "${ping}Scheduled task"), client.sent.map { it.text })
        assertEquals(listOf("⏰ Helltar", null), client.sent.map { it.button })
    }

    // a photo refused in every shape, with no caption to send instead, did not arrive, and its button with it
    @Test
    fun `a button meant for media that never arrived goes on a message of its own`() = runBlocking {
        val client = RecordingClient(refuse = { it.kind == "SendPhoto" || it.kind == "SendDocument" })
        val outputs =
            listOf(BotOutput.Text("intro"), BotOutput.Photo(byteArrayOf(1), "a.png")).map { OutboxItem(it, toPrivate = false) }

        deliver(client, AgentResult(outputs = outputs, comment = null), recurring.withPing(false))

        assertEquals(listOf("intro", "Scheduled task"), client.sent.map { it.text })
        assertEquals(listOf(null, "⏰ Helltar"), client.sent.map { it.button })
    }

    @Test
    fun `a one-time answer replying elsewhere stays untagged while its message exists`() = runBlocking {
        val client = RecordingClient()
        val once = recurring.copy(anchorMessageId = 12)
        val outputs =
            listOf(
                OutboxItem(BotOutput.Text("for you"), toPrivate = false),
                OutboxItem(BotOutput.Text("for Bob"), toPrivate = false, replyTo = 99),
            )

        deliver(client, AgentResult(outputs = outputs, comment = null), once)

        assertEquals(listOf(12, 99), client.sent.map { it.replyTo })
        assertTrue(client.sent.all { it.button == null && it.text?.contains("tg://user") == false })
    }

    @Test
    fun `a chat that refuses the tag message is reported unreachable`() = runBlocking {
        val client = RecordingClient(refuse = { it.kind == "SendMessage" }, refusal = "Forbidden: bot was kicked from the supergroup chat")

        val outcome = deliver(client, AgentResult(outputs = listOf(album()), comment = null), recurring)

        assertEquals(DeliveryOutcome.Unreachable(begun = true), outcome)
    }

    // the mention is parsed as HTML, so the link is HTML, and a display name is user text
    @Test
    fun `a follow-up for someone without a username links their account`() = runBlocking {
        val client = RecordingClient()
        val followUp = recurring.copy(displayName = "Ann & <b>Bob</b>", username = null, standalone = Standalone.Mention)

        deliver(client, AgentResult(outputs = emptyList(), comment = "How did it go?"), followUp)

        assertEquals("""<a href="tg://user?id=100">Ann &amp; &lt;b&gt;Bob&lt;/b&gt;</a>""", client.sent.last().text)
        assertFalse(client.sent.last().text.orEmpty().startsWith("@"))
    }

    private fun Attribution.withPing(ping: Boolean) =
        copy(standalone = (standalone as Standalone.Tag).copy(ping = ping))

    private fun album() =
        OutboxItem(
            BotOutput.PhotoGroup(listOf(BotOutput.Photo(byteArrayOf(1), "a.png"), BotOutput.Photo(byteArrayOf(2), "b.png"))),
            toPrivate = false,
        )

    private suspend fun deliver(client: RecordingClient, result: AgentResult, attribution: Attribution): DeliveryOutcome =
        TelegramDelivery(client.proxy).deliver(
            TurnDelivery(
                result = result,
                destination = Destination(testChat(-7)),
                recipient = testUser(100),
                language = Language.ENGLISH,
                attribution = attribution,
            ),
        )

    private data class Sent(
        val kind: String,
        val text: String?,
        val replyTo: Int?,
        val markup: ReplyKeyboard?,
        val chatId: String? = null,
        val parseMode: String? = null,
    ) {

        private val firstButton
            get() = (markup as? InlineKeyboardMarkup)?.keyboard?.singleOrNull()?.singleOrNull()

        val button: String?
            get() = firstButton?.text

        val callbackData: String?
            get() = firstButton?.callbackData
    }

    // every send that arrives is recorded; with [missingReply] any reply is refused as telegram refuses one to a
    // deleted message, and a send [refuse] picks is refused with [refusal]. chat actions are not sends.
    private class RecordingClient(
        private val missingReply: Boolean = false,
        private val refuse: (Sent) -> Boolean = { false },
        private val refusal: String = "Bad Request: refused",
    ) {

        val sent = mutableListOf<Sent>()

        val proxy: TelegramClient =
            Proxy.newProxyInstance(
                TelegramClient::class.java.classLoader,
                arrayOf(TelegramClient::class.java),
            ) { _, method, args ->
                check(method.name in FAKE_CLIENT_CALLS) { "unexpected client call: ${method.name}" }
                handle(args.single()).answering(method)
            } as TelegramClient

        private fun handle(request: Any): CompletableFuture<Any> {
            val record =
                when (request) {
                    is SendMessage ->
                        Sent("SendMessage", request.text, request.replyParameters?.messageId, request.replyMarkup, request.chatId, request.parseMode)
                    is SendPhoto ->
                        Sent("SendPhoto", request.caption, request.replyParameters?.messageId, request.replyMarkup, request.chatId, request.parseMode)
                    is SendDocument ->
                        Sent("SendDocument", request.caption, request.replyParameters?.messageId, request.replyMarkup, request.chatId, request.parseMode)
                    is SendMediaGroup -> Sent("SendMediaGroup", null, request.replyParameters?.messageId, null, request.chatId)
                    is SendSticker -> Sent("SendSticker", null, request.replyParameters?.messageId, request.replyMarkup, request.chatId)
                    else -> return CompletableFuture.completedFuture(true)
                }

            if (missingReply && record.replyTo != null) return refused("Bad Request: message to be replied not found")
            if (refuse(record)) return refused(refusal)

            sent += record

            return CompletableFuture.completedFuture(if (request is SendMediaGroup) listOf(Message()) else Message())
        }

        private fun refused(description: String): CompletableFuture<Any> =
            CompletableFuture.failedFuture(
                TelegramApiRequestException(
                    "Error executing request",
                    ApiResponse.builder<Serializable>()
                        .ok(false)
                        .errorCode(if (description.startsWith("Forbidden")) 403 else 400)
                        .errorDescription(description)
                        .build(),
                ),
            )
    }
}
