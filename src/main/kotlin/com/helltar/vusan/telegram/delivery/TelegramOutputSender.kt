package com.helltar.vusan.telegram.delivery

import com.helltar.vusan.delivery.Destination
import com.helltar.vusan.common.escapeHtml
import com.helltar.vusan.common.imageDimensions
import com.helltar.vusan.common.reencodedAsJpeg
import com.helltar.vusan.common.rethrowIfCancellation
import com.helltar.vusan.common.sniffedImageMimeType
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.outbox.WidgetRequests
import com.helltar.vusan.telegram.api
import com.helltar.vusan.telegram.callback.inlineChoiceKeyboard
import com.helltar.vusan.telegram.send
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.ByteArrayInputStream
import org.telegram.telegrambots.meta.api.methods.ParseMode
import org.telegram.telegrambots.meta.api.methods.send.SendAudio
import org.telegram.telegrambots.meta.api.methods.send.SendPhoto
import org.telegram.telegrambots.meta.api.methods.send.SendVideo
import org.telegram.telegrambots.meta.api.methods.send.SendVideoNote
import org.telegram.telegrambots.meta.api.methods.send.SendVoice
import org.telegram.telegrambots.meta.api.objects.InputFile
import org.telegram.telegrambots.meta.api.objects.ReplyParameters
import org.telegram.telegrambots.meta.api.objects.media.InputMediaAudio
import org.telegram.telegrambots.meta.api.objects.media.InputMediaDocument
import org.telegram.telegrambots.meta.api.objects.media.InputMediaPhoto
import org.telegram.telegrambots.meta.api.objects.message.Message
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup
import org.telegram.telegrambots.meta.generics.TelegramClient

/**
 * Send mechanics for one [BotOutput]: the Bot API call per output kind and the fallback wrapping it.
 * Fallbacks are in `TelegramSendFallbacks.kt`, raw calls in `TelegramRequests.kt`; routing and anchoring stay
 * in [TelegramDelivery].
 */
internal object TelegramOutputSender {

    private const val VIDEO_NOTE_FILENAME = "video-note.mp4"
    private const val VIDEO_THUMBNAIL_FILENAME = "thumbnail.jpg"
    private const val VIDEO_COVER_FILENAME = "cover.jpg"
    private const val WIDGET_FALLBACK_FILENAME = "widget.html"

    private val log = KotlinLogging.logger {}

    suspend fun send(
        client: TelegramClient,
        item: BotOutput,
        target: Destination,
        replyParameters: ReplyParameters?,
        caption: String?,
        formattingFileNotice: String,
        // the id of a poll telegram actually created, which a later `poll_answer` can be matched against.
        onPollSent: (suspend (String) -> Unit)? = null,
        // a widget telegram actually created, which a later press inside it is matched against.
        onWidgetSent: (suspend (SentWidget) -> Unit)? = null,
        // buttons under the message, kept through every fallback that still sends one; only the kinds
        // [acceptsReplyMarkup] names carry them.
        replyMarkup: InlineKeyboardMarkup? = null,
        // a mention nobody sees before the item's words, sent only where they go out as HTML
        ping: HiddenPing? = null,
    ) {
        require(replyMarkup == null || item.acceptsReplyMarkup) { "${item::class.simpleName} carries no buttons of its own" }

        when (item) {
            is BotOutput.Text -> sendReplyText(client, target, item.text, replyParameters, formattingFileNotice, replyMarkup, ping)
            is BotOutput.InlineChoice -> sendInlineChoice(client, target, item, replyParameters)
            is BotOutput.RichMessage -> sendRichMessage(client, target, item.markdown, replyParameters)
            is BotOutput.Animation -> sendAnimation(client, target, replyParameters, item, caption, formattingFileNotice, replyMarkup, ping)
            is BotOutput.Photo -> sendPhoto(client, target, replyParameters, item, caption, formattingFileNotice, replyMarkup, ping)
            is BotOutput.PhotoGroup -> sendPhotoGroup(client, target, replyParameters, item, formattingFileNotice)
            is BotOutput.Document -> sendDocument(client, target, replyParameters, item, caption, formattingFileNotice, replyMarkup, ping)
            is BotOutput.DocumentGroup -> sendDocumentGroup(client, target, replyParameters, item, formattingFileNotice)
            is BotOutput.Audio -> sendAudio(client, target, replyParameters, item, caption, formattingFileNotice, replyMarkup, ping)
            is BotOutput.AudioGroup -> sendAudioGroup(client, target, replyParameters, item, formattingFileNotice)
            is BotOutput.Voice -> sendVoice(client, target, replyParameters, item, caption, formattingFileNotice, replyMarkup, ping)
            is BotOutput.Video -> sendVideo(client, target, replyParameters, item, caption, formattingFileNotice, replyMarkup, ping)
            is BotOutput.VideoNote -> sendVideoNote(client, target, replyParameters, item, formattingFileNotice)
            is BotOutput.Sticker -> sendStickerFile(client, target, item.fileId, replyParameters)
            is BotOutput.Quiz -> sendQuiz(client, target, replyParameters, item, onPollSent)
            is BotOutput.Poll -> sendPoll(client, target, replyParameters, item, onPollSent)
            is BotOutput.Reaction -> sendReaction(client, target, item)
            is BotOutput.Widget -> sendWidgetOutput(client, target, replyParameters, item, formattingFileNotice, onWidgetSent)
            is BotOutput.SharedWidget -> sendSharedWidgetOutput(client, target, replyParameters, item, onWidgetSent)
        }
    }

    // a client or chat refusing the widget still gets what it was: the page as a file, which opens in a
    // browser, and failing that the caption.
    private suspend fun sendWidgetOutput(
        client: TelegramClient,
        target: Destination,
        replyParameters: ReplyParameters?,
        widget: BotOutput.Widget,
        formattingFileNotice: String,
        onWidgetSent: (suspend (SentWidget) -> Unit)?,
    ) = sendMediaWithDocumentFallback(
        client = client,
        target = target,
        replyParameters = replyParameters,
        mediaLabel = "sendWidget",
        bytes = widget.html.toByteArray(),
        filename = WIDGET_FALLBACK_FILENAME,
        caption = widget.caption.escapeHtml(),
        formattingFileNotice = formattingFileNotice,
        send = {
            val sent =
                sendWidget(
                    client = client,
                    target = target,
                    html = widget.html,
                    caption = widget.caption,
                    width = widget.width,
                    height = widget.height,
                    chatData = widget.chatData,
                    publicData = widget.publicData,
                    allowQueries = widget.requests != WidgetRequests.NONE,
                    shared = widget.shared,
                    replyParameters = replyParameters,
                )

            onWidgetSent?.invoke(sent)
        },
        onTextFallback = captionTextFallback(client, target, widget.caption.escapeHtml(), replyParameters),
    )

    private suspend fun sendSharedWidgetOutput(
        client: TelegramClient,
        target: Destination,
        replyParameters: ReplyParameters?,
        widget: BotOutput.SharedWidget,
        onWidgetSent: (suspend (SentWidget) -> Unit)?,
    ) = sendOrFallback(
        target = target,
        replyParameters = replyParameters,
        failureMessage = "sendSharedWidget failed, falling back to its caption",
        send = {
            val sent = sendSharedWidget(client, target, widget.widgetId, widget.caption, widget.chatData, replyParameters)
            // telegram may leave the id out of a message it already knows is shared
            onWidgetSent?.invoke(sent.copy(widgetId = sent.widgetId ?: widget.widgetId))
        },
        onFallback = captionTextFallback(client, target, widget.caption.escapeHtml(), replyParameters),
    )

    private suspend fun sendInlineChoice(
        client: TelegramClient,
        target: Destination,
        choice: BotOutput.InlineChoice,
        replyParameters: ReplyParameters?,
    ) {
        sendTextMessage(
            client = client,
            target = target,
            text = choice.question,
            parseMode = null,
            replyParameters = replyParameters,
            replyMarkup = inlineChoiceKeyboard(choice),
        )
    }

    suspend fun sendText(
        client: TelegramClient,
        target: Destination,
        text: String,
        replyParameters: ReplyParameters?,
        replyMarkup: InlineKeyboardMarkup? = null,
        ping: HiddenPing? = null,
    ) {
        val html = text.withModelMarkupRepaired()

        sendWithHtmlFallback { parseMode ->
            // plain text would show the mention's markup as typed, so it rides only on the HTML attempt
            val pinged = ping?.takeIf { parseMode == ParseMode.HTML }
            // and the repair's entities as well
            val body = if (parseMode == ParseMode.HTML) html else text

            sendTextMessage(client, target, pinged?.before(body) ?: body, parseMode, replyParameters, replyMarkup)
            pinged?.markCarried()
        }
    }

    // model text may carry malformed HTML. when telegram rejects it, send the raw text as a document with a
    // short note rather than unformatted, so the structure survives. bot notices go through plain [sendText].
    suspend fun sendReplyText(
        client: TelegramClient,
        target: Destination,
        text: String,
        replyParameters: ReplyParameters?,
        formattingFileNotice: String,
        replyMarkup: InlineKeyboardMarkup? = null,
        ping: HiddenPing? = null,
    ) {
        val html = text.withModelMarkupRepaired()

        runCatching {
            sendTextMessage(client, target, ping?.before(html) ?: html, ParseMode.HTML, replyParameters, replyMarkup)
            ping?.markCarried()
        }.recoverCatching { e ->
            if (e.isEntityParseError()) {
                log.warn { "Telegram rejected HTML, sending the reply as a $FALLBACK_DOCUMENT_FILENAME file" }
                sendTextAsDocument(client, target, html, formattingFileNotice, replyParameters, replyMarkup)
            } else throw e
        }.getOrThrow()
    }

    // rich messages carry github-flavored markdown; if rejected, the same source goes as a .md document,
    // which clients render inline and which escapes the 4096-char limit. reply-not-found propagates so the
    // caller can retry unanchored.
    private suspend fun sendRichMessage(
        client: TelegramClient,
        target: Destination,
        markdown: String,
        replyParameters: ReplyParameters?,
    ) {
        runCatching {
            client.send(richMessageRequest(target, markdown, replyParameters))
        }.recoverCatching { e ->
            e.rethrowIfCancellation()
            rethrowIfReplyNotFound(e, replyParameters)
            rethrowIfRateLimited(e)
            rethrowIfChatUnreachable(e)
            rethrowIfUnanswered(e)
            log.warn(e) { "sendRichMessage failed for chat=${target.chat.id}, resending as a $MARKDOWN_DOCUMENT_FILENAME file" }
            sendMarkdownDocument(client, target, markdown, replyParameters)
        }.getOrThrow()
    }

    private suspend fun sendReaction(
        client: TelegramClient,
        target: Destination,
        reaction: BotOutput.Reaction,
    ) {
        runCatching {
            setMessageReaction(client, target.chat.id, reaction.messageId, reaction.emoji)
        }.onFailure { e ->
            e.rethrowIfCancellation()
            // a failed reaction never breaks a turn, unless the chat is gone or flood control asked for a
            // wait, which the caller must hear.
            rethrowIfRateLimited(e)
            rethrowIfChatUnreachable(e)
            log.warn(e) {
                "setMessageReaction failed chat=${target.chat.id} message=${reaction.messageId} emoji=[${reaction.emoji}]"
            }
        }
    }

    private suspend fun sendDocument(
        client: TelegramClient,
        target: Destination,
        replyParameters: ReplyParameters?,
        document: BotOutput.Document,
        caption: String?,
        formattingFileNotice: String,
        replyMarkup: InlineKeyboardMarkup? = null,
        ping: HiddenPing? = null,
    ) = sendOrFallback(
        target = target,
        replyParameters = replyParameters,
        failureMessage = "sendDocument failed, falling back to text",
        send = {
            sendDocumentWithCaptionFallback(
                client,
                target,
                document.bytes,
                document.filename,
                caption,
                replyParameters,
                formattingFileNotice,
                replyMarkup,
                ping,
            )
        },
        onFallback = captionTextFallback(client, target, caption, replyParameters, replyMarkup, ping),
    )

    private suspend fun sendAnimation(
        client: TelegramClient,
        target: Destination,
        replyParameters: ReplyParameters?,
        animation: BotOutput.Animation,
        caption: String?,
        formattingFileNotice: String,
        replyMarkup: InlineKeyboardMarkup?,
        ping: HiddenPing? = null,
    ) {
        // a generated GIF: fall back to a document so the animation still arrives.
        val bytes = animation.bytes

        if (bytes != null) {
            sendMediaWithDocumentFallback(
                client = client,
                target = target,
                replyParameters = replyParameters,
                mediaLabel = "sendAnimation",
                bytes = bytes,
                filename = animation.filename,
                caption = caption,
                formattingFileNotice = formattingFileNotice,
                replyMarkup = replyMarkup,
                ping = ping,
                onTextFallback = captionTextFallback(client, target, caption, replyParameters, replyMarkup, ping),
                send = {
                    sendWithCaptionHtmlFallback(client, target, caption, replyParameters, formattingFileNotice, ping) { text, parseMode ->
                        sendAnimationFile(
                            client,
                            target,
                            bytes.asInputFile(animation.filename),
                            text,
                            parseMode,
                            replyParameters,
                            animation.spoiler,
                            replyMarkup,
                        )
                    }
                },
            )

            return
        }

        // a remote animation by URL (e.g. giphy).
        val url = requireNotNull(animation.url)

        sendOrFallback(
            target = target,
            replyParameters = replyParameters,
            failureMessage = "sendAnimation failed, falling back to text",
            send = {
                sendWithCaptionHtmlFallback(client, target, caption, replyParameters, formattingFileNotice, ping) { text, parseMode ->
                    sendAnimationFile(client, target, InputFile(url), text, parseMode, replyParameters, animation.spoiler, replyMarkup)
                }
            },
            onFallback = captionTextFallback(client, target, caption, replyParameters, replyMarkup, ping),
        )
    }

    private suspend fun sendPhoto(
        client: TelegramClient,
        target: Destination,
        replyParameters: ReplyParameters?,
        photo: BotOutput.Photo,
        caption: String?,
        formattingFileNotice: String,
        replyMarkup: InlineKeyboardMarkup? = null,
        ping: HiddenPing? = null,
    ) {
        val sendAs =
            suspend { file: InputFile ->
                sendWithCaptionHtmlFallback(client, target, caption, replyParameters, formattingFileNotice, ping) { text, parseMode ->
                    client.send(
                        SendPhoto.builder()
                            .chatId(target.chat.id)
                            .messageThreadId(target.threadId)
                            .photo(file)
                            .hasSpoiler(photo.spoiler)
                            .caption(text)
                            .parseMode(parseMode)
                            .replyParameters(replyParameters)
                            .replyMarkup(replyMarkup)
                            .build(),
                    )
                }
            }

        // a plain jpeg of the same pixels still arrives as a photo; when that fails too, the document carries the
        // original file.
        val send =
            suspend {
                runCatching { sendAs(photo.bytes.asInputFile(photo.filename)) }
                    .recoverCatching { e ->
                        e.rethrowIfCancellation()
                        if (!e.isImageProcessFailed()) throw e

                        val jpeg = reencodedAsJpeg(photo.bytes)

                        if (jpeg == null) {
                            val size = imageDimensions(photo.bytes)?.let { (w, h) -> "${w}x$h" }

                            log.warn {
                                "sendPhoto could not process the image for chat=${target.chat.id}, and it could not be re-encoded " +
                                    "format=[${sniffedImageMimeType(photo.bytes)}] size=[$size] bytes=[${photo.bytes.size}]"
                            }

                            throw e
                        }

                        log.warn { "sendPhoto could not process the image for chat=${target.chat.id}, retrying it as a jpeg" }
                        sendAs(jpeg.asInputFile(photo.filename.substringBeforeLast('.') + ".jpg"))
                    }
                    .getOrThrow()
            }

        sendMediaWithDocumentFallback(
            client = client,
            target = target,
            replyParameters = replyParameters,
            mediaLabel = "sendPhoto",
            bytes = photo.bytes,
            filename = photo.filename,
            caption = caption,
            formattingFileNotice = formattingFileNotice,
            replyMarkup = replyMarkup,
            ping = ping,
            onTextFallback = captionTextFallback(client, target, caption, replyParameters, replyMarkup, ping),
            send = send,
        )
    }

    private suspend fun sendPhotoGroup(
        client: TelegramClient,
        target: Destination,
        replyParameters: ReplyParameters?,
        group: BotOutput.PhotoGroup,
        formattingFileNotice: String,
    ) = sendOrFallback(
        target = target,
        replyParameters = replyParameters,
        failureMessage = "sendPhotoGroup failed, falling back to individual photos",
        send = {
            val media = group.photos.map {
                InputMediaPhoto.builder().media(ByteArrayInputStream(it.bytes), it.filename).hasSpoiler(it.spoiler).build()
            }
            sendMediaGroup(client, target, media, replyParameters)
        },
        onFallback = {
            group.photos.forEach { photo ->
                sendFallbackItem(target, "sendPhoto") { sendPhoto(client, target, replyParameters, photo, caption = null, formattingFileNotice) }
            }
        },
    )

    private suspend fun sendDocumentGroup(
        client: TelegramClient,
        target: Destination,
        replyParameters: ReplyParameters?,
        group: BotOutput.DocumentGroup,
        formattingFileNotice: String,
    ) = sendOrFallback(
        target = target,
        replyParameters = replyParameters,
        failureMessage = "sendDocumentGroup failed, falling back to individual documents",
        send = {
            val media = group.documents.map {
                InputMediaDocument.builder().media(ByteArrayInputStream(it.bytes), it.filename).build()
            }
            sendMediaGroup(client, target, media, replyParameters)
        },
        onFallback = {
            group.documents.forEach { document ->
                sendFallbackItem(target, "sendDocument") { sendDocument(client, target, replyParameters, document, caption = null, formattingFileNotice) }
            }
        },
    )

    private suspend fun sendAudioGroup(
        client: TelegramClient,
        target: Destination,
        replyParameters: ReplyParameters?,
        group: BotOutput.AudioGroup,
        formattingFileNotice: String,
    ) = sendOrFallback(
        target = target,
        replyParameters = replyParameters,
        failureMessage = "sendAudioGroup failed, falling back to individual tracks",
        send = {
            // each track keeps what a single sendAudio would: player metadata and its own source link as
            // caption.
            val media = group.audios.map { audio ->
                InputMediaAudio.builder()
                    .media(ByteArrayInputStream(audio.bytes), audio.filename)
                    .title(audio.title)
                    .performer(audio.performer)
                    .duration(audio.durationSeconds)
                    .caption(captionWithSourceLink(caption = null, sourceUrl = audio.trackUrl))
                    .parseMode(ParseMode.HTML)
                    .build()
            }

            sendMediaGroup(client, target, media, replyParameters)
        },
        onFallback = {
            group.audios.forEach { audio ->
                sendFallbackItem(target, "sendAudio") { sendAudio(client, target, replyParameters, audio, caption = null, formattingFileNotice) }
            }
        },
    )

    private suspend fun sendAudio(
        client: TelegramClient,
        target: Destination,
        replyParameters: ReplyParameters?,
        audio: BotOutput.Audio,
        caption: String?,
        formattingFileNotice: String,
        replyMarkup: InlineKeyboardMarkup? = null,
        ping: HiddenPing? = null,
    ) {
        val fullCaption = captionWithSourceLink(caption, audio.trackUrl)

        sendOrFallback(
            target = target,
            replyParameters = replyParameters,
            failureMessage = "sendAudio failed, falling back to text",
            send = {
                sendWithCaptionHtmlFallback(client, target, fullCaption, replyParameters, formattingFileNotice, ping) { text, parseMode ->
                    client.send(
                        SendAudio.builder()
                            .chatId(target.chat.id)
                            .messageThreadId(target.threadId)
                            .audio(audio.bytes.asInputFile(audio.filename))
                            .title(audio.title)
                            .performer(audio.performer)
                            .duration(audio.durationSeconds)
                            .caption(text)
                            .parseMode(parseMode)
                            .replyParameters(replyParameters)
                            .replyMarkup(replyMarkup)
                            .build(),
                    )
                }
            },
            onFallback = {
                val fallback = listOfNotNull(fullCaption, "${audio.title} — ${audio.performer}").joinToString("\n")
                sendText(client, target, fallback, replyParameters, replyMarkup, ping)
            },
        )
    }

    private suspend fun sendVoice(
        client: TelegramClient,
        target: Destination,
        replyParameters: ReplyParameters?,
        voice: BotOutput.Voice,
        caption: String?,
        formattingFileNotice: String,
        replyMarkup: InlineKeyboardMarkup?,
        ping: HiddenPing? = null,
    ) {
        sendOrFallback(
            target = target,
            replyParameters = replyParameters,
            failureMessage = "sendVoice failed, falling back to text",
            send = {
                sendWithCaptionHtmlFallback(client, target, caption, replyParameters, formattingFileNotice, ping) { text, parseMode ->
                    client.send(
                        SendVoice.builder()
                            .chatId(target.chat.id)
                            .messageThreadId(target.threadId)
                            .voice(voice.bytes.asInputFile("voice.mp3"))
                            .duration(voice.durationSeconds)
                            .caption(text)
                            .parseMode(parseMode)
                            .replyParameters(replyParameters)
                            .replyMarkup(replyMarkup)
                            .build(),
                    )
                }
            },
            onFallback = captionTextFallback(client, target, caption, replyParameters, replyMarkup, ping),
        )
    }

    private suspend fun sendVideo(
        client: TelegramClient,
        target: Destination,
        replyParameters: ReplyParameters?,
        video: BotOutput.Video,
        caption: String?,
        formattingFileNotice: String,
        replyMarkup: InlineKeyboardMarkup? = null,
        ping: HiddenPing? = null,
    ) {
        val fullCaption = captionWithSourceLink(caption, video.sourceUrl)
        val thumbnail = video.thumbnail

        sendMediaWithDocumentFallback(
            client = client,
            target = target,
            replyParameters = replyParameters,
            mediaLabel = "sendVideo",
            bytes = video.bytes,
            filename = video.filename,
            caption = fullCaption,
            formattingFileNotice = formattingFileNotice,
            replyMarkup = replyMarkup,
            ping = ping,
            onTextFallback = captionTextFallback(client, target, fullCaption, replyParameters, replyMarkup, ping),
            send = {
                sendWithCaptionHtmlFallback(client, target, fullCaption, replyParameters, formattingFileNotice, ping) { text, parseMode ->
                    client.send(
                        SendVideo.builder()
                            .chatId(target.chat.id)
                            .messageThreadId(target.threadId)
                            .video(video.bytes.asInputFile(video.filename))
                            .thumbnail(thumbnail?.asInputFile(VIDEO_THUMBNAIL_FILENAME))
                            .cover(thumbnail?.asInputFile(VIDEO_COVER_FILENAME))
                            .hasSpoiler(video.spoiler)
                            .caption(text)
                            .parseMode(parseMode)
                            .duration(video.durationSeconds)
                            .width(video.width)
                            .height(video.height)
                            .supportsStreaming(true)
                            .replyParameters(replyParameters)
                            .replyMarkup(replyMarkup)
                            .build(),
                    )
                }
            },
        )
    }

    private suspend fun sendVideoNote(
        client: TelegramClient,
        target: Destination,
        replyParameters: ReplyParameters?,
        videoNote: BotOutput.VideoNote,
        formattingFileNotice: String,
    ) {
        runCatching {
            client.send(
                SendVideoNote.builder()
                    .chatId(target.chat.id)
                    .messageThreadId(target.threadId)
                    .videoNote(videoNote.bytes.asInputFile(VIDEO_NOTE_FILENAME))
                    .duration(videoNote.durationSeconds)
                    .length(videoNote.size)
                    .replyParameters(replyParameters)
                    .build(),
            )
        }.recoverCatching { e ->
            e.rethrowIfCancellation()
            rethrowIfReplyNotFound(e, replyParameters)
            rethrowIfRateLimited(e)
            rethrowIfChatUnreachable(e)
            rethrowIfUnanswered(e)

            // recipients can refuse voice and video messages from non-contacts (`VOICE_MESSAGES_FORBIDDEN`);
            // the same mp4 is still allowed as a video, which beats the generic document fallback.
            log.warn(e) { "sendVideoNote rejected for chat=${target.chat.id}, sending the same mp4 as a video" }
            sendVideo(client, target, replyParameters, videoNote.asVideo(), caption = null, formattingFileNotice)
        }.getOrThrow()
    }

    private fun BotOutput.VideoNote.asVideo(): BotOutput.Video =
        BotOutput.Video(
            bytes = bytes,
            filename = VIDEO_NOTE_FILENAME,
            durationSeconds = durationSeconds,
            width = size,
            height = size,
        )

    // the caption as a plain message when the media could not be sent at all. with no caption nothing is left
    // to send, which is a failure: returning would report the media as arrived, buttons and all.
    private fun captionTextFallback(
        client: TelegramClient,
        target: Destination,
        caption: String?,
        replyParameters: ReplyParameters?,
        replyMarkup: InlineKeyboardMarkup? = null,
        ping: HiddenPing? = null,
    ): suspend () -> Unit =
        {
            checkNotNull(caption) { "the media was refused in every shape and has no caption to send instead" }
            sendText(client, target, caption, replyParameters, replyMarkup, ping)
        }
}

/**
 * The kinds [TelegramOutputSender.send] puts buttons under: a message of words or one piece of media. An album
 * takes none at all, and a question, a poll or a widget has its own.
 */
internal val BotOutput.acceptsReplyMarkup: Boolean
    get() =
        when (this) {
            is BotOutput.Text,
            is BotOutput.Photo,
            is BotOutput.Animation,
            is BotOutput.Video,
            is BotOutput.Document,
            is BotOutput.Audio,
            is BotOutput.Voice -> true

            else -> false
        }

/**
 * Appends an HTML source link (e.g. `<a href="url">YouTube</a>`) to the caption; `null` when both are empty.
 */
private fun captionWithSourceLink(caption: String?, sourceUrl: String?): String? {
    val link = sourceUrl?.let { """<a href="${it.escapeHtml()}">${trackLinkLabel(it)}</a>""" }

    return listOfNotNull(caption, link).joinToString("\n").ifBlank { null }
}

private fun trackLinkLabel(url: String): String {
    val host = runCatching { java.net.URI(url).host.orEmpty().lowercase() }.getOrDefault("")

    return when {
        "youtube.com" in host || "youtu.be" in host || "youtube-nocookie.com" in host -> "YouTube"
        "music.apple.com" in host || "itunes.apple.com" in host -> "Apple Music"
        "soundcloud.com" in host -> "SoundCloud"
        "spotify.com" in host -> "Spotify"
        "bandcamp.com" in host -> "Bandcamp"
        // the site's own name, readable in any language
        else -> host.removePrefix("www.").ifBlank { url }.escapeHtml()
    }
}
