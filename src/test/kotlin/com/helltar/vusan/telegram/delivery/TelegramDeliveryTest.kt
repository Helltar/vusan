package com.helltar.vusan.telegram.delivery

import com.helltar.vusan.outbox.AgentResult
import com.helltar.vusan.tools.ToolActivity
import com.helltar.vusan.request.Language
import com.helltar.vusan.i18n.Messages
import com.helltar.vusan.outbox.BotOutbox
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.outbox.OutboxItem
import java.io.Serializable
import java.lang.reflect.Proxy
import java.net.SocketTimeoutException
import java.util.concurrent.CompletableFuture
import com.helltar.vusan.delivery.Attribution
import com.helltar.vusan.delivery.AttributionReason
import com.helltar.vusan.delivery.DeliveryOutcome
import com.helltar.vusan.delivery.Destination
import com.helltar.vusan.delivery.TurnDelivery
import com.helltar.vusan.request.testChat
import com.helltar.vusan.request.testUser
import com.helltar.vusan.telegram.FAKE_CLIENT_CALLS
import com.helltar.vusan.telegram.answering
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.telegram.telegrambots.meta.api.methods.ActionType
import org.telegram.telegrambots.meta.api.methods.send.SendMessage
import org.telegram.telegrambots.meta.api.methods.send.SendPhoto
import org.telegram.telegrambots.meta.api.methods.send.SendVideo
import org.telegram.telegrambots.meta.api.objects.ApiResponse
import org.telegram.telegrambots.meta.api.objects.chat.Chat
import org.telegram.telegrambots.meta.api.objects.message.Message
import org.telegram.telegrambots.meta.api.objects.User
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException
import org.telegram.telegrambots.meta.generics.TelegramClient

class TelegramDeliveryTest {

    private val oneByte = ByteArray(1)

    @Test
    fun `maps each output kind to its matching chat action`() {
        assertEquals(ActionType.TYPING, botActionFor(BotOutput.Text("hi")))
        assertEquals(
            ActionType.TYPING,
            botActionFor(
                BotOutput.InlineChoice(
                    question = "Choose",
                    options = listOf("A", "B"),
                    ownerId = 1,
                    historyRevision = 0L,
                ),
            ),
        )
        assertEquals(ActionType.UPLOAD_PHOTO, botActionFor(BotOutput.Photo(oneByte, "p.png")))
        assertEquals(
            ActionType.UPLOAD_PHOTO,
            botActionFor(BotOutput.PhotoGroup(listOf(BotOutput.Photo(oneByte, "a.png"), BotOutput.Photo(oneByte, "b.png")))),
        )
        assertEquals(ActionType.UPLOAD_DOCUMENT, botActionFor(BotOutput.Document(oneByte, "d.txt")))
        assertEquals(ActionType.UPLOAD_VIDEO, botActionFor(BotOutput.Video(oneByte, "v.mp4")))
        assertEquals(ActionType.UPLOAD_VIDEO, botActionFor(BotOutput.Animation(url = "https://example.com/a.gif")))
        assertEquals(ActionType.RECORD_VIDEO_NOTE, botActionFor(BotOutput.VideoNote(oneByte)))
        assertEquals(ActionType.RECORD_VOICE, botActionFor(BotOutput.Voice(oneByte)))
        assertEquals(
            ActionType.UPLOAD_DOCUMENT,
            botActionFor(BotOutput.Audio(oneByte, "s.mp3", title = "t", performer = "p")),
        )
    }

    @Test
    fun `reactions get no chat action`() {
        assertNull(botActionFor(BotOutput.Reaction(messageId = 1, emoji = "👍")))
    }

    @Test
    fun `a sticker telegram will not accept is reported to the catalog`() = runBlocking {
        val rejected = mutableListOf<Long>()
        val client = RejectingClient("Bad Request: wrong remote file identifier specified")

        deliverSticker(TelegramDelivery(client.proxy, onStickerRejected = { rejected += it }))

        assertEquals(listOf(42L), rejected)
    }

    @Test
    fun `a sticker refused for reasons of its own is not blamed on the catalog`() = runBlocking {
        val rejected = mutableListOf<Long>()
        // admins restricting stickers rejects every one; the catalog is shared by all chats, so this must not
        // mark the sticker broken.
        val client = RejectingClient("Bad Request: not enough rights to send stickers to the chat")

        deliverSticker(TelegramDelivery(client.proxy, onStickerRejected = { rejected += it }))

        assertTrue(rejected.isEmpty(), "a chat-level refusal was mistaken for a dead file_id")
    }

    @Test
    fun `a scheduled send into a chat the bot was removed from reports the chat as gone`() = runBlocking {
        val client = RejectingClient("Forbidden: bot was kicked from the supergroup chat")

        val outcome =
            TelegramDelivery(client.proxy).deliver(
                TurnDelivery(
                    result = AgentResult(outputs = emptyList(), comment = "The weekly summary is ready."),
                    destination = Destination(testChat(-1)),
                    recipient = testUser(2),
                    language = Language.ENGLISH,
                ),
            )

        assertTrue(outcome.isUnreachable, "a kicked bot must not keep firing tasks into that chat")
    }

    @Test
    fun `a scheduled send to a closed private chat is reported and announced nowhere`() = runBlocking {
        val client = ClosedPrivateChatClient(userId = 2)

        val outbox =
            BotOutbox().apply {
                useDirectMessages()
                enqueueText("The outage chart changed.")
            }

        val outcome =
            TelegramDelivery(client.proxy).deliver(
                TurnDelivery(
                    result = AgentResult(outputs = outbox.pending, comment = null, commentToPrivate = true),
                    destination = Destination(testChat(-1)),
                    recipient = testUser(2),
                    language = Language.ENGLISH,
                ),
            )

        assertEquals(DeliveryOutcome.PrivateChatClosed, outcome)
        assertFalse(outcome.isUnreachable, "the group itself still takes messages")
        assertTrue(client.sentElsewhere.isEmpty(), "what to tell the group is the scheduler's to decide")
    }

    @Test
    fun `a notice to a closed private chat is reported, and one that arrives is handled`() = runBlocking {
        val closed = ClosedPrivateChatClient(userId = 2)
        val delivery = TelegramDelivery(closed.proxy)

        assertEquals(DeliveryOutcome.PrivateChatClosed, delivery.notifyPrivately(testUser(2), "Skipped task #7."))
        assertEquals(DeliveryOutcome.Handled, delivery.notifyPrivately(testUser(3), "Skipped task #7."))
        assertEquals(listOf("3" to "Skipped task #7."), closed.sentElsewhere)
    }

    @Test
    fun `a send rejected for its own content leaves the chat usable`() = runBlocking {
        val client = RejectingClient("Bad Request: message is too long")

        val outcome =
            TelegramDelivery(client.proxy).deliver(
                TurnDelivery(
                    result = AgentResult(outputs = emptyList(), comment = "The weekly summary is ready."),
                    destination = Destination(testChat(-1)),
                    recipient = testUser(2),
                    language = Language.ENGLISH,
                ),
            )

        assertFalse(outcome.isUnreachable, "one rejected message must not park the chat's tasks")
    }

    @Test
    fun `nothing else is attempted once the chat turns out to be gone`() = runBlocking {
        val client = RejectingClient("Forbidden: bot was kicked from the supergroup chat")
        val outbox =
            BotOutbox().apply {
                enqueue(BotOutput.Photo(oneByte, "first.png"))
                enqueue(BotOutput.Photo(oneByte, "second.png"))
                enqueue(BotOutput.Photo(oneByte, "third.png"))
            }

        val outcome =
            TelegramDelivery(client.proxy).deliver(
                TurnDelivery(
                    result = AgentResult(outputs = outbox.pending, comment = null),
                    destination = Destination(testChat(-1)),
                    recipient = testUser(2),
                    language = Language.ENGLISH,
                ),
            )

        assertTrue(outcome.isUnreachable)
        // the first item's chat action, then its send; the remaining two photos are never tried.
        assertEquals(2, client.calls)
    }

    // telegram may take longer to process an uploaded video than the client waits, and the video lands
    // anyway: neither the document fallback nor the caption may repeat it.
    @Test
    fun `a video nobody answered for is not sent again in another shape`() = runBlocking {
        val client = UnansweredVideoClient()
        val outbox = BotOutbox().apply { enqueue(BotOutput.Video(oneByte, "clip.mp4")) }

        TelegramDelivery(client.proxy).deliver(
            TurnDelivery(
                result = AgentResult(outputs = outbox.pending, comment = "The clip, cut to the beat."),
                destination = Destination(testChat(-1)),
                recipient = testUser(2),
                language = Language.ENGLISH,
            ),
        )

        assertEquals(listOf("SendChatAction", "SendVideo"), client.requests)
    }

    // the buttons sit on the bot's question, but the answer belongs under the user's message, where a plain
    // reply would land.
    @Test
    fun `a callback answer replies to the message the exchange started from`() = runBlocking {
        val client = RecordingClient()

        TelegramDelivery(client.proxy).answer(
            result = AgentResult(outputs = emptyList(), comment = "The reminder is set."),
            destination = choiceMessage().destination,
            anchorMessageId = 11,
            sender = 2L,
            messages = Messages.of(Language.ENGLISH),
        )

        assertEquals(11, client.replyTargets.single())
    }

    @Test
    fun `text answering a message it found hangs under that message, and the rest under the question`() = runBlocking {
        val client = RecordingClient()
        val outbox =
            BotOutbox().apply {
                enqueueText("found it")
                enqueueText("this one", replyTo = 40)
            }

        TelegramDelivery(client.proxy).send(
            message = choiceMessage(),
            result = AgentResult(outputs = outbox.pending, comment = null),
        )

        assertEquals(listOf("found it", "this one"), client.sentTexts)
        assertEquals(listOf<Int?>(77, 40), client.replyTargets)
    }

    // the plan was already announced into the live status, so delivery owes only what is left.
    @Test
    fun `an announcement already in the chat is not sent again`() = runBlocking {
        val client = RecordingClient()
        val outbox =
            BotOutbox().apply {
                recordDelivered("I will build the game")
                enqueueText("here it is")
            }

        TelegramDelivery(client.proxy).send(
            message = choiceMessage(),
            result = AgentResult(outputs = outbox.pending, comment = null),
        )

        assertEquals(listOf("here it is"), client.sentTexts)
    }

    @Test
    fun `a scheduled fire names its owner by username`() = runBlocking {
        val client = RecordingClient()

        deliverScheduled(
            client,
            Attribution(
                anchorMessageId = null,
                person = testUser(100),
                displayName = "Helltar",
                username = "helltar",
                reason = AttributionReason.SCHEDULED,
            ),
        )

        assertEquals("⏰ Scheduled by @helltar", client.sentTexts.first())
    }

    // a notice is parsed as HTML, so the link is HTML: markdown would arrive as literal brackets, and a
    // display name is user text.
    @Test
    fun `an owner without a username is linked by their account`() = runBlocking {
        val client = RecordingClient()

        deliverScheduled(
            client,
            Attribution(
                anchorMessageId = null,
                person = testUser(100),
                displayName = "Ann & <b>Bob</b>",
                username = null,
                reason = AttributionReason.FOLLOW_UP,
            ),
        )

        assertEquals(
            """💬 Following up with <a href="tg://user?id=100">Ann &amp; &lt;b&gt;Bob&lt;/b&gt;</a>""",
            client.sentTexts.first(),
        )
    }

    // the photo went to the chat and the closing words to the private chat: as a caption they would be posted in
    // the chat and never reach the person
    @Test
    fun `a comment meant for the private chat never rides on the chat's photo`() = runBlocking {
        val client = RecordingClient()
        val photo = OutboxItem(BotOutput.Photo(oneByte, "p.png"), toPrivate = false)

        TelegramDelivery(client.proxy).deliver(
            TurnDelivery(
                result = AgentResult(outputs = listOf(photo), comment = "only for you", commentToPrivate = true),
                destination = Destination(testChat(-7)),
                recipient = testUser(2),
                language = Language.ENGLISH,
            ),
        )

        assertEquals(listOf<String?>(null), client.photoCaptions)
        assertEquals(listOf("only for you"), client.sentTexts)
        assertEquals(listOf("2"), client.textChats)
    }

    // a task fired in a forum after its creator message is gone has only the topic to keep the answer out of
    // General.
    @Test
    fun `a scheduled fire names the topic it was set up in`() = runBlocking {
        val client = RecordingClient()

        TelegramDelivery(client.proxy).deliver(
            TurnDelivery(
                result = AgentResult(outputs = emptyList(), comment = "The weekly summary is ready."),
                destination = Destination(testChat(-7), threadId = 42),
                recipient = testUser(2),
                language = Language.ENGLISH,
            ),
        )

        assertEquals(listOf<Int?>(42), client.threadIds)
    }

    @Test
    fun `an unprompted line hangs under the message it picks up, or under none`() = runBlocking {
        val client = RecordingClient()
        val delivery = TelegramDelivery(client.proxy)

        delivery.deliverUnprompted(Destination(testChat(-7)), listOf(BotOutput.Text("take the ferry")), 15)
        delivery.deliverUnprompted(Destination(testChat(-7)), listOf(BotOutput.Text("morning")))

        assertEquals(listOf<Int?>(15, null), client.replyTargets)
        assertEquals(listOf("take the ferry", "morning"), client.sentTexts)
    }

    @Test
    fun `a fire in a chat without topics names none`() = runBlocking {
        val client = RecordingClient()

        TelegramDelivery(client.proxy).deliver(
            TurnDelivery(
                result = AgentResult(outputs = emptyList(), comment = "The weekly summary is ready."),
                destination = Destination(testChat(-7)),
                recipient = testUser(2),
                language = Language.ENGLISH,
            ),
            )

        assertEquals(listOf<Int?>(null), client.threadIds)
    }

    @Test
    fun `an answer in a forum topic stays in it`() = runBlocking {
        val client = RecordingClient()
        val outbox = BotOutbox().apply { enqueueText("here it is") }

        TelegramDelivery(client.proxy).send(
            message = topicMessage(),
            result = AgentResult(outputs = outbox.pending, comment = null),
        )

        assertEquals(listOf<Int?>(42), client.threadIds)
    }

    // outside a forum the same field names a reply chain and sending with it is rejected, so no topic may be
    // named.
    @Test
    fun `a reply thread in an ordinary supergroup is not treated as a topic`() = runBlocking {
        val client = RecordingClient()
        val outbox = BotOutbox().apply { enqueueText("here it is") }

        TelegramDelivery(client.proxy).send(
            message = topicMessage(isTopic = false),
            result = AgentResult(outputs = outbox.pending, comment = null),
        )

        assertEquals(listOf<Int?>(null), client.threadIds)
    }

    @Test
    fun `an ephemeral reply refused past its window is sent again without its anchor`() = runBlocking {
        val client = EphemeralClient(refusals = 1)

        TelegramDelivery(client.proxy).sendForSenderOnly(ephemeralCommand(), "Cleared.")

        assertEquals(listOf<Int?>(5, null), client.ephemeralAnchors)
        assertEquals(listOf<Long?>(2L, 2L), client.receivers)
    }

    @Test
    fun `an ephemeral reply refused unanchored as well reaches the caller`() {
        val client = EphemeralClient(refusals = 2)

        assertFailsWith<TelegramApiRequestException> {
            runBlocking { TelegramDelivery(client.proxy).sendForSenderOnly(ephemeralCommand(), "Cleared.") }
        }
        assertEquals(2, client.ephemeralAnchors.size)
    }

    @Test
    fun `an ephemeral reply refused for another reason is not sent again`() {
        val client = RejectingClient("Bad Request: chat not found")

        assertFailsWith<TelegramApiRequestException> {
            runBlocking { TelegramDelivery(client.proxy).sendForSenderOnly(ephemeralCommand(), "Cleared.") }
        }
        assertEquals(1, client.calls)
    }

    @Test
    fun `a canned reply to an ephemeral message hangs under nothing`() = runBlocking {
        val client = RecordingClient()

        TelegramDelivery(client.proxy).sendReply(ephemeralCommand(), "Nothing to stop.")

        assertNull(client.replyTargets.single())
    }

    private fun ephemeralCommand() =
        Message().apply {
            messageId = 0
            ephemeralMessageId = 5
            chat = Chat.builder().id(-7L).type("supergroup").build()
            from = User.builder().id(2L).firstName("Ann").isBot(false).build()
        }

    private fun choiceMessage() =
        Message().apply {
            messageId = 77
            chat = Chat.builder().id(-7L).type("supergroup").build()
        }

    // built rather than mutated: `isTopicMessage` is ambiguous as a property, the library having both a
    // nullable field and a null-safe accessor of that name.
    private fun topicMessage(isTopic: Boolean = true): Message =
        Message.builder()
            .messageId(77)
            .messageThreadId(42)
            .isTopicMessage(isTopic)
            .chat(Chat.builder().id(-7L).type("supergroup").build())
            .build()

    private class RecordingClient {

        val replyTargets = mutableListOf<Int?>()
        val sentTexts = mutableListOf<String>()
        val textChats = mutableListOf<String>()
        val threadIds = mutableListOf<Int?>()
        val photoCaptions = mutableListOf<String?>()

        val proxy: TelegramClient =
            Proxy.newProxyInstance(
                TelegramClient::class.java.classLoader,
                arrayOf(TelegramClient::class.java),
            ) { _, method, args ->
                check(method.name in FAKE_CLIENT_CALLS) { "unexpected client call: ${method.name}" }
                handle(args.single()).answering(method)
            } as TelegramClient

        private fun handle(request: Any): CompletableFuture<Any> =
            when (request) {
                is SendMessage -> {
                    replyTargets += request.replyParameters?.messageId
                    sentTexts += request.text
                    textChats += request.chatId
                    threadIds += request.messageThreadId
                    CompletableFuture.completedFuture(Message())
                }

                is SendPhoto -> {
                    photoCaptions += request.caption
                    CompletableFuture.completedFuture(Message())
                }

                else -> CompletableFuture.completedFuture(true)
            }
    }

    private suspend fun deliverScheduled(client: RecordingClient, attribution: Attribution) {
        TelegramDelivery(client.proxy).deliver(
            TurnDelivery(
                result = AgentResult(outputs = emptyList(), comment = "The weekly summary is ready."),
                destination = Destination(testChat(-7)),
                recipient = testUser(100),
                language = Language.ENGLISH,
                attribution = attribution,
            ),
        )
    }

    private suspend fun deliverSticker(delivery: TelegramDelivery) {
        val outbox = BotOutbox().apply { enqueue(BotOutput.Sticker("dead-file-id", catalogId = 42L)) }

        delivery.deliver(
                TurnDelivery(
            result = AgentResult(outputs = outbox.pending, comment = null),
            destination = Destination(testChat(1)),
            recipient = testUser(2),
            language = Language.ENGLISH,
                ),
            )
    }

    private class UnansweredVideoClient {

        val requests = mutableListOf<String>()

        val proxy: TelegramClient =
            Proxy.newProxyInstance(
                TelegramClient::class.java.classLoader,
                arrayOf(TelegramClient::class.java),
            ) { _, method, args ->
                check(method.name in FAKE_CLIENT_CALLS) { "unexpected client call: ${method.name}" }
                val request = args.single()
                requests += request.javaClass.simpleName

                if (request is SendVideo) {
                    CompletableFuture.failedFuture<Any>(SocketTimeoutException("timeout"))
                } else {
                    CompletableFuture.completedFuture<Any>(Message()).answering(method)
                }
            } as TelegramClient
    }

    // refuses the first [refusals] sends as telegram refuses an ephemeral reply past its window
    private class EphemeralClient(private var refusals: Int) {

        val ephemeralAnchors = mutableListOf<Int?>()
        val receivers = mutableListOf<Long?>()

        val proxy: TelegramClient =
            Proxy.newProxyInstance(
                TelegramClient::class.java.classLoader,
                arrayOf(TelegramClient::class.java),
            ) { _, method, args ->
                check(method.name in FAKE_CLIENT_CALLS) { "unexpected client call: ${method.name}" }
                val request = args.single() as SendMessage
                ephemeralAnchors += request.replyParameters?.ephemeralMessageId
                receivers += request.ephemeralMessageParameters?.receiverUserId

                if (refusals-- > 0) {
                    CompletableFuture.failedFuture<Any>(
                        TelegramApiRequestException(
                            "Error executing request",
                            ApiResponse.builder<Serializable>()
                                .ok(false)
                                .errorCode(400)
                                .errorDescription("Bad Request: REPLY_TO_INVALID")
                                .build(),
                        ),
                    )
                } else {
                    CompletableFuture.completedFuture<Any>(Message())
                }
            } as TelegramClient
    }

    // one person never opened the bot's chat; every other chat takes what it is sent.
    private class ClosedPrivateChatClient(private val userId: Long) {

        val sentElsewhere = mutableListOf<Pair<String, String>>()

        val proxy: TelegramClient =
            Proxy.newProxyInstance(
                TelegramClient::class.java.classLoader,
                arrayOf(TelegramClient::class.java),
            ) { _, method, args ->
                check(method.name in FAKE_CLIENT_CALLS) { "unexpected client call: ${method.name}" }
                handle(args.single()).answering(method)
            } as TelegramClient

        private fun handle(request: Any): CompletableFuture<Any> =
            when {
                request !is SendMessage -> CompletableFuture.completedFuture(true)

                request.chatId == userId.toString() ->
                    CompletableFuture.failedFuture(
                        TelegramApiRequestException(
                            "Error executing request",
                            ApiResponse.builder<Serializable>()
                                .ok(false)
                                .errorCode(403)
                                .errorDescription("Forbidden: bot can't initiate conversation with a user")
                                .build(),
                        ),
                    )

                else -> {
                    sentElsewhere += request.chatId to request.text
                    CompletableFuture.completedFuture(Message())
                }
            }
    }

    private class RejectingClient(private val description: String) {

        var calls = 0
            private set

        val proxy: TelegramClient =
            Proxy.newProxyInstance(
                TelegramClient::class.java.classLoader,
                arrayOf(TelegramClient::class.java),
            ) { _, method, _ ->
                check(method.name in FAKE_CLIENT_CALLS) { "unexpected client call: ${method.name}" }
                calls++

                CompletableFuture.failedFuture<Any>(
                    TelegramApiRequestException(
                        "Error executing request",
                        ApiResponse.builder<Serializable>()
                            .ok(false)
                            .errorCode(400)
                            .errorDescription(description)
                            .build(),
                    ),
                )
            } as TelegramClient
    }

    @Test
    fun `translates a media-producing activity to its chat action`() {
        assertEquals(ActionType.UPLOAD_PHOTO, chatActionFor(ToolActivity.DRAWING))
        assertEquals(ActionType.UPLOAD_PHOTO, chatActionFor(ToolActivity.SEARCHING_IMAGES))
        assertEquals(ActionType.UPLOAD_VIDEO, chatActionFor(ToolActivity.DOWNLOADING_VIDEO))
        assertEquals(ActionType.UPLOAD_VIDEO, chatActionFor(ToolActivity.SEARCHING_GIF))
        assertEquals(ActionType.RECORD_VOICE, chatActionFor(ToolActivity.SPEAKING))
        assertEquals(ActionType.UPLOAD_DOCUMENT, chatActionFor(ToolActivity.SENDING_FILE))
        assertEquals(ActionType.UPLOAD_DOCUMENT, chatActionFor(ToolActivity.DOWNLOADING_AUDIO))
    }

    @Test
    fun `everything that produces no media reads as typing`() {
        assertEquals(ActionType.TYPING, chatActionFor(null))
        assertEquals(ActionType.TYPING, chatActionFor(ToolActivity.WRITING))
        assertEquals(ActionType.TYPING, chatActionFor(ToolActivity.SEARCHING_WEB))
        assertEquals(ActionType.TYPING, chatActionFor(ToolActivity.RUNNING_CODE))
        assertEquals(ActionType.TYPING, chatActionFor(ToolActivity.WATCHING_VIDEO))
    }
}
