package com.helltar.vusan.telegram.delivery

import com.helltar.vusan.request.ChatRef
import com.helltar.vusan.delivery.Destination
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.telegram.FAKE_CLIENT_CALLS
import com.helltar.vusan.telegram.answering
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.Serializable
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.telegram.telegrambots.meta.api.methods.ParseMode
import org.telegram.telegrambots.meta.api.methods.send.SendAnimation
import org.telegram.telegrambots.meta.api.methods.send.SendDocument
import org.telegram.telegrambots.meta.api.methods.send.SendMediaGroup
import org.telegram.telegrambots.meta.api.methods.send.SendMessage
import org.telegram.telegrambots.meta.api.methods.send.SendPhoto
import org.telegram.telegrambots.meta.api.methods.send.SendRichMessage
import org.telegram.telegrambots.meta.api.methods.send.SendSticker
import org.telegram.telegrambots.meta.api.methods.send.SendVideo
import org.telegram.telegrambots.meta.api.objects.ApiResponse
import org.telegram.telegrambots.meta.api.objects.ReplyParameters
import org.telegram.telegrambots.meta.api.objects.media.InputMediaPhoto
import org.telegram.telegrambots.meta.api.objects.message.Message
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException
import org.telegram.telegrambots.meta.generics.TelegramClient

class TelegramOutputSenderTest {

    @Test
    fun `inline choice is sent as plain text with owner-bound callback buttons`() = runBlocking {
        val client = RecordingClient()

        TelegramOutputSender.send(
            client = client.proxy,
            item = BotOutput.InlineChoice(
                question = "Which format?",
                options = listOf("PDF", "DOCX", "Plain text"),
                ownerId = 42,
                historyRevision = 7L,
                originMessageId = 5,
            ),
            target = Destination(ChatRef(1L)),
            replyParameters = null,
            caption = null,
            formattingFileNotice = "notice",
        )

        val request = assertIs<SendMessage>(client.requests.single())
        assertEquals("Which format?", request.text)
        assertEquals(null, request.parseMode)

        val keyboard = assertIs<InlineKeyboardMarkup>(request.replyMarkup)
        assertEquals(listOf(2, 1), keyboard.keyboard.map { it.size })
        assertEquals(
            listOf("choice:42:7:0:5", "choice:42:7:1:5", "choice:42:7:2:5"),
            keyboard.keyboard.flatten().map { it.callbackData },
        )
    }

    // the rest of the album would fail the same way, and a scheduler must hear the chat is gone
    @Test
    fun `an album sent photo by photo stops at a chat that is gone and says so`() = runBlocking {
        val client = RecordingClient(failMediaGroup = true, photosBeforeChatGone = 1)

        val error =
            assertFails {
                TelegramOutputSender.send(
                    client = client.proxy,
                    item = BotOutput.PhotoGroup(listOf("a.png", "b.png", "c.png").map { BotOutput.Photo(byteArrayOf(1), it) }),
                    target = Destination(ChatRef(1L)),
                    replyParameters = null,
                    caption = null,
                    formattingFileNotice = "notice",
                )
            }

        assertTrue(error.isChatUnreachable())
        assertEquals(listOf("sendMediaGroup", "sendPhoto", "sendPhoto"), client.methods)
    }

    @Test
    fun `sticker is resent by file id and carries no caption`() = runBlocking {
        val client = RecordingClient()

        TelegramOutputSender.send(
            client = client.proxy,
            item = BotOutput.Sticker("sticker-file-id", catalogId = 7L),
            target = Destination(ChatRef(1L)),
            replyParameters = null,
            caption = "this caption has nowhere to go",
            formattingFileNotice = "notice",
        )

        val request = assertIs<SendSticker>(client.requests.single())
        assertEquals("sticker-file-id", request.sticker.attachName)
    }

    @Test
    fun `photo falls back to document by default`() = runBlocking {
        val client = RecordingClient(failPhoto = true)

        TelegramOutputSender.send(
            client = client.proxy,
            item = BotOutput.Photo(byteArrayOf(1, 2, 3), "chart.bmp"),
            target = Destination(ChatRef(1L)),
            replyParameters = null,
            caption = null,
            formattingFileNotice = "notice",
        )

        assertEquals(listOf("sendPhoto", "sendDocument"), client.methods)
    }

    @Test
    fun `photo telegram cannot process is resent as a jpeg photo`() = runBlocking {
        val client = RecordingClient(photoProcessingFailures = 1)

        TelegramOutputSender.send(
            client = client.proxy,
            item = BotOutput.Photo(translucentPng(), "image.png"),
            target = Destination(ChatRef(1L)),
            replyParameters = null,
            caption = null,
            formattingFileNotice = "notice",
        )

        assertEquals(listOf("sendPhoto", "sendPhoto"), client.methods)

        val retried = assertIs<SendPhoto>(client.requests.last()).photo
        val bytes = retried.newMediaStream.readBytes()

        assertEquals("image.jpg", retried.mediaName)
        assertContentEquals(byteArrayOf(0xFF.toByte(), 0xD8.toByte()), bytes.copyOf(2))
    }

    @Test
    fun `photo refused again as a jpeg arrives as the original document`() = runBlocking {
        val client = RecordingClient(photoProcessingFailures = 2)

        TelegramOutputSender.send(
            client = client.proxy,
            item = BotOutput.Photo(translucentPng(), "image.png"),
            target = Destination(ChatRef(1L)),
            replyParameters = null,
            caption = null,
            formattingFileNotice = "notice",
        )

        assertEquals(listOf("sendPhoto", "sendPhoto", "sendDocument"), client.methods)
        assertEquals("image.png", assertIs<SendDocument>(client.requests.last()).document.mediaName)
    }

    @Test
    fun `undecodable photo telegram cannot process goes straight to a document`() = runBlocking {
        val client = RecordingClient(photoProcessingFailures = 1)

        TelegramOutputSender.send(
            client = client.proxy,
            item = BotOutput.Photo(byteArrayOf(1, 2, 3), "image.png"),
            target = Destination(ChatRef(1L)),
            replyParameters = null,
            caption = null,
            formattingFileNotice = "notice",
        )

        assertEquals(listOf("sendPhoto", "sendDocument"), client.methods)
    }

    @Test
    fun `caption with rejected formatting is resent captionless plus a document`() = runBlocking {
        val client = RecordingClient(failHtmlCaptionOnce = true)

        TelegramOutputSender.send(
            client = client.proxy,
            item = BotOutput.Photo(byteArrayOf(1, 2, 3), "chart.png"),
            target = Destination(ChatRef(1L)),
            replyParameters = null,
            caption = "<b>broken",
            formattingFileNotice = "notice",
        )

        assertEquals(listOf("sendPhoto", "sendPhoto", "sendDocument"), client.methods)
    }

    // the photo is in the chat by then, so nothing that happens to its caption may send it again
    @Test
    fun `a caption that cannot follow its photo does not send the photo twice`() = runBlocking {
        val client = RecordingClient(failHtmlCaptionOnce = true, failDocument = true, failHtmlText = true)

        TelegramOutputSender.send(
            client = client.proxy,
            item = BotOutput.Photo(byteArrayOf(1, 2, 3), "chart.png"),
            target = Destination(ChatRef(1L)),
            replyParameters = null,
            caption = "<b>broken",
            formattingFileNotice = "notice",
        )

        assertEquals(listOf("sendPhoto", "sendPhoto", "sendDocument", "sendMessage"), client.methods)
    }

    @Test
    fun `text reply with rejected formatting is sent as a document`() = runBlocking {
        val client = RecordingClient(failHtmlText = true)

        TelegramOutputSender.sendReplyText(
            client = client.proxy,
            target = Destination(ChatRef(1L)),
            text = "<b>broken",
            replyParameters = null,
            formattingFileNotice = "notice",
        )

        assertEquals(listOf("sendMessage", "sendDocument"), client.methods)
    }

    @Test
    fun `br tags in reply text are replaced with newlines before sending`() = runBlocking {
        val client = RecordingClient()

        TelegramOutputSender.sendReplyText(
            client = client.proxy,
            target = Destination(ChatRef(1L)),
            text = "one<br>two<br/>three<br />four</br>five<BR/>six",
            replyParameters = null,
            formattingFileNotice = "notice",
        )

        assertEquals(listOf("sendMessage"), client.methods)
        assertEquals("one\ntwo\nthree\nfour\nfive\nsix", assertIs<SendMessage>(client.requests.single()).text)
    }

    @Test
    fun `br tags in captions are replaced with newlines before sending`() = runBlocking {
        val client = RecordingClient()

        TelegramOutputSender.send(
            client = client.proxy,
            item = BotOutput.Photo(byteArrayOf(1, 2, 3), "chart.png"),
            target = Destination(ChatRef(1L)),
            replyParameters = null,
            caption = "first line<br/>second line",
            formattingFileNotice = "notice",
        )

        assertEquals(listOf("sendPhoto"), client.methods)
        assertEquals("first line\nsecond line", assertIs<SendPhoto>(client.requests.single()).caption)
    }

    @Test
    fun `video thumbnail is sent as both thumbnail and message cover`() = runBlocking {
        val client = RecordingClient()

        TelegramOutputSender.send(
            client = client.proxy,
            item = BotOutput.Video(
                bytes = byteArrayOf(1, 2, 3),
                filename = "video.mp4",
                thumbnail = byteArrayOf(4, 5, 6),
            ),
            target = Destination(ChatRef(1L)),
            replyParameters = null,
            caption = null,
            formattingFileNotice = "notice",
        )

        val request = assertIs<SendVideo>(client.requests.single())
        assertEquals("video.mp4", request.video.mediaName)
        assertEquals("thumbnail.jpg", request.thumbnail?.mediaName)
        assertEquals("cover.jpg", request.cover?.mediaName)
    }

    @Test
    fun `round video falls back to an inline video when the recipient forbids voice messages`() = runBlocking {
        val client = RecordingClient(failVideoNote = true)

        TelegramOutputSender.send(
            client = client.proxy,
            item = BotOutput.VideoNote(bytes = byteArrayOf(1, 2, 3), durationSeconds = 7, size = 384),
            target = Destination(ChatRef(1L)),
            replyParameters = null,
            caption = null,
            formattingFileNotice = "notice",
        )

        assertEquals(listOf("sendVideoNote", "sendVideo"), client.methods)

        val request = assertIs<SendVideo>(client.requests.last())
        assertEquals("video-note.mp4", request.video.mediaName)
        assertEquals(384, request.width)
        assertEquals(384, request.height)
        assertEquals(7, request.duration)
    }

    @Test
    fun `animation bytes are uploaded through sendAnimation with routing and caption`() = runBlocking {
        val client = RecordingClient()
        val payload = byteArrayOf(1, 2, 3)
        val reply = ReplyParameters.builder().messageId(42).build()

        TelegramOutputSender.send(
            client = client.proxy,
            item = BotOutput.Animation(bytes = payload, filename = "clip.gif"),
            target = Destination(ChatRef(1L), threadId = 7),
            replyParameters = reply,
            caption = "<b>clip</b>",
            formattingFileNotice = "notice",
        )

        val request = assertIs<SendAnimation>(client.requests.single())
        assertEquals("1", request.chatId)
        assertEquals(7, request.messageThreadId)
        assertEquals(reply, request.replyParameters)
        assertEquals("<b>clip</b>", request.caption)
        assertEquals(ParseMode.HTML, request.parseMode)
        assertEquals("clip.gif", request.animation.mediaName)
        assertContentEquals(payload, request.animation.newMediaStream.readBytes())
    }

    @Test
    fun `rejected animation bytes fall back to a document`() = runBlocking {
        val client = RecordingClient(failAnimation = true)

        TelegramOutputSender.send(
            client = client.proxy,
            item = BotOutput.Animation(bytes = byteArrayOf(1, 2, 3), filename = "clip.gif"),
            target = Destination(ChatRef(1L)),
            replyParameters = null,
            caption = null,
            formattingFileNotice = "notice",
        )

        assertEquals(listOf("sendAnimation", "sendDocument"), client.methods)
        assertEquals("clip.gif", assertIs<SendDocument>(client.requests.last()).document.mediaName)
    }

    @Test
    fun `spoiler covers a photo, an album, a video and an animation`() = runBlocking {
        val client = RecordingClient()
        val bytes = byteArrayOf(1, 2, 3)

        listOf(
            BotOutput.Photo(bytes, "cat.png", spoiler = true),
            BotOutput.PhotoGroup(listOf(BotOutput.Photo(bytes, "a.png", spoiler = true), BotOutput.Photo(bytes, "b.png"))),
            BotOutput.Video(bytes, "clip.mp4", spoiler = true),
            BotOutput.Animation(bytes = bytes, spoiler = true),
            BotOutput.Animation(url = "https://example.com/loop.gif", spoiler = true),
        ).forEach { item ->
            TelegramOutputSender.send(
                client = client.proxy,
                item = item,
                target = Destination(ChatRef(1L)),
                replyParameters = null,
                caption = null,
                formattingFileNotice = "notice",
            )
        }

        val requests = client.requests

        assertEquals(true, assertIs<SendPhoto>(requests[0]).hasSpoiler)
        assertEquals(listOf(true, false), assertIs<SendMediaGroup>(requests[1]).medias.map { (it as InputMediaPhoto).hasSpoiler })
        assertEquals(true, assertIs<SendVideo>(requests[2]).hasSpoiler)
        assertEquals(listOf(true, true), requests.drop(3).map { assertIs<SendAnimation>(it).hasSpoiler })
    }

    @Test
    fun `media goes out uncovered unless asked`() = runBlocking {
        val client = RecordingClient()

        TelegramOutputSender.send(
            client = client.proxy,
            item = BotOutput.Photo(byteArrayOf(1, 2, 3), "cat.png"),
            target = Destination(ChatRef(1L)),
            replyParameters = null,
            caption = null,
            formattingFileNotice = "notice",
        )

        assertEquals(false, assertIs<SendPhoto>(client.requests.single()).hasSpoiler)
    }

    @Test
    fun `rich message is sent via sendRichMessage`() = runBlocking {
        val client = RecordingClient()

        TelegramOutputSender.send(
            client = client.proxy,
            item = BotOutput.RichMessage("# Title\n\n- one\n- two"),
            target = Destination(ChatRef(1L)),
            replyParameters = null,
            caption = null,
            formattingFileNotice = "notice",
        )

        assertEquals(listOf("sendRichMessage"), client.methods)
        assertEquals("# Title\n\n- one\n- two", assertIs<SendRichMessage>(client.requests.single()).richMessage.markdown)
    }

    @Test
    fun `rejected rich message is resent as a markdown document`() = runBlocking {
        val client = RecordingClient(failRichMessage = true)

        TelegramOutputSender.send(
            client = client.proxy,
            item = BotOutput.RichMessage("# Title"),
            target = Destination(ChatRef(1L)),
            replyParameters = null,
            caption = null,
            formattingFileNotice = "notice",
        )

        assertEquals(listOf("sendRichMessage", "sendDocument"), client.methods)
        assertEquals("message.md", assertIs<SendDocument>(client.requests.last()).document.mediaName)
    }

    @Test
    fun `rich markdown document fallback drops to plain text when the document also fails`() = runBlocking {
        val client = RecordingClient(failRichMessage = true, failDocument = true)

        TelegramOutputSender.send(
            client = client.proxy,
            item = BotOutput.RichMessage("# Title"),
            target = Destination(ChatRef(1L)),
            replyParameters = null,
            caption = null,
            formattingFileNotice = "notice",
        )

        assertEquals(listOf("sendRichMessage", "sendDocument", "sendMessage"), client.methods)
    }

    // the repair writes entities, which plain text would show as typed
    @Test
    fun `text whose html is refused goes out plain as it was written`() = runBlocking {
        val client = RecordingClient(failHtmlText = true)

        TelegramOutputSender.sendText(client.proxy, Destination(ChatRef(1L)), "a < b and <b>more", replyParameters = null)

        val sent = client.requests.map { assertIs<SendMessage>(it) }
        assertEquals(listOf("a &lt; b and <b>more", "a < b and <b>more"), sent.map { it.text })
        assertNull(sent.last().parseMode)
    }

    private fun translucentPng(): ByteArray {
        val image = BufferedImage(4, 3, BufferedImage.TYPE_INT_ARGB)
        val output = ByteArrayOutputStream()

        ImageIO.write(image, "png", output)

        return output.toByteArray()
    }

    // records every request executed; production only calls `executeAsync`, so a reflective proxy spares
    // implementing all of TelegramClient.
    private class RecordingClient(
        private val failPhoto: Boolean = false,
        private val failAnimation: Boolean = false,
        private val failHtmlText: Boolean = false,
        private var failHtmlCaptionOnce: Boolean = false,
        private val failRichMessage: Boolean = false,
        private val failDocument: Boolean = false,
        private val failVideoNote: Boolean = false,
        private var photoProcessingFailures: Int = 0,
        private val failMediaGroup: Boolean = false,
        // the chat goes away once this many single photos went through
        private var photosBeforeChatGone: Int? = null,
    ) {
        val methods = mutableListOf<String>()
        val requests = mutableListOf<Any>()

        val proxy: TelegramClient =
            Proxy.newProxyInstance(
                TelegramClient::class.java.classLoader,
                arrayOf(TelegramClient::class.java),
            ) { _, method, args ->
                check(method.name in FAKE_CLIENT_CALLS) { "unexpected client call: ${method.name}" }
                handle(args.single()).answering(method)
            } as TelegramClient

        // failures complete the future exceptionally, as the okhttp client reports telegram errors.
        private fun handle(request: Any): CompletableFuture<Any> {
            val method = request.javaClass.simpleName.replaceFirstChar { it.lowercase() }
            methods += method
            requests += request

            failureDescriptionFor(method, request)?.let { return CompletableFuture.failedFuture(telegramError(it)) }

            return CompletableFuture.completedFuture(if (request is SendMediaGroup) arrayListOf<Message>() else Message())
        }

        private fun failureDescriptionFor(method: String, request: Any): String? =

            when {
                // the first sendPhoto carries the html caption; the captionless retry succeeds.
                failHtmlCaptionOnce && method == "sendPhoto" -> {
                    failHtmlCaptionOnce = false
                    "Bad Request: can't parse entities"
                }

                photoProcessingFailures > 0 && method == "sendPhoto" -> {
                    photoProcessingFailures--
                    "Bad Request: IMAGE_PROCESS_FAILED"
                }

                failMediaGroup && method == "sendMediaGroup" -> "Bad Request: PHOTO_INVALID_DIMENSIONS"

                photosBeforeChatGone != null && method == "sendPhoto" ->
                    if (photosBeforeChatGone == 0) "Bad Request: group chat was deactivated" else null.also { photosBeforeChatGone = photosBeforeChatGone?.dec() }

                failRichMessage && method == "sendRichMessage" -> "Bad Request: can't parse entities"
                failDocument && method == "sendDocument" -> "Bad Request: file too big"
                failAnimation && method == "sendAnimation" -> "Bad Request: ANIMATION_INVALID"
                failPhoto && method == "sendPhoto" -> "Bad Request: PHOTO_INVALID_DIMENSIONS"
                failVideoNote && method == "sendVideoNote" -> "Bad Request: VOICE_MESSAGES_FORBIDDEN"
                failHtmlText && (request as? SendMessage)?.parseMode == ParseMode.HTML -> "Bad Request: can't parse entities"
                else -> null
            }

        private fun telegramError(description: String): TelegramApiRequestException =
            TelegramApiRequestException(
                "Error executing request",
                ApiResponse.builder<Serializable>()
                    .ok(false)
                    .errorCode(400)
                    .errorDescription(description)
                    .build(),
            )
    }
}
