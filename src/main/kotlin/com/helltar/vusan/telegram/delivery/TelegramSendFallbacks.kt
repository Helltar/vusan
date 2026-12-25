package com.helltar.vusan.telegram.delivery

import com.helltar.vusan.delivery.Destination
import com.helltar.vusan.common.rethrowIfCancellation
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.seconds
import org.telegram.telegrambots.meta.api.methods.ParseMode
import org.telegram.telegrambots.meta.api.objects.ReplyParameters
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup
import org.telegram.telegrambots.meta.generics.TelegramClient

// what to do when telegram rejects a send: retry without formatting, degrade media to a document, or send the
// text as a file. these know nothing of output kinds; TelegramOutputSender picks the wrapper per send and
// supplies the last resort.

internal const val FALLBACK_DOCUMENT_FILENAME = "message.html"

/**
 * A mention of [userId] on a character of no width, put before the first words of a message sent as HTML: the
 * person is notified and the text reads as written. [carried] turns true once a send that held it went out;
 * a fallback to plain text or to a file leaves it out, since there it would show as typed or notify nobody.
 */
internal class HiddenPing(private val userId: Long) {

    var carried = false
        private set

    fun before(html: String): String =
        "<a href=\"tg://user?id=$userId\">\u2060</a>$html"

    fun markCarried() {
        carried = true
    }
}
internal const val MARKDOWN_DOCUMENT_FILENAME = "message.md"

private val log = KotlinLogging.logger("TelegramSendFallbacks")

// models keep emitting `<br>` despite the prompt, and telegram rejects the whole message over an unsupported
// tag. the fix is lossless, so it is applied here.
private val brTagRegex = Regex("""</?br\s*/?>""", RegexOption.IGNORE_CASE)

// cheaper models also answer in markdown, and telegram's html mode shows fences and backticked spans as
// typed. both map onto html one to one, so they are repaired too. the fence goes first in one pass, so a
// backtick inside converted code is never reparsed; a backtick run that is not a fence stays as typed.
private val markdownCodeRegex =
    Regex(
        """```([\w+#.-]*)[^\S\n]*\n(.*?)\n?```|(?<!`)`([^`\n]+)`(?!`)""",
        RegexOption.DOT_MATCHES_ALL,
    )

// backticks inside html code the model wrote are code, not markup; these regions are skipped whole, which
// also keeps canned texts and repaired fences from being touched twice.
private val htmlCodeRegex = Regex("""<(pre|code)\b.*?</\1>""", RegexOption.DOT_MATCHES_ALL)

// the prompt asks for entities inside `<pre>`, so a model mixing conventions has already written `&lt;` in
// places. existing entities survive and only bare characters are escaped.
private val bareAmpersandRegex = Regex("""&(?!(?:[a-zA-Z]+|#\d+|#x[0-9a-fA-F]+);)""")

// a `<` that opens none of the tags of telegram's html style (Bot API, "Formatting options"), where telegram
// refuses the whole message: an arrow in a listing, a comparison, `List<String>`, a tag of some other html. an
// attribute's quoted value may hold any character.
private val strayAngleRegex =
    Regex(
        """<(?!/?(?:a|b|strong|i|em|u|ins|s|strike|del|span|tg-spoiler|tg-emoji|tg-time|code|pre|blockquote)""" +
                """(?:\s(?:[^<>"']++|"[^"]*+"|'[^']*+')*+)?>)""",
        RegexOption.IGNORE_CASE,
    )

// a `<br>` inside backticks is what the code says, so the code goes first and leaves it escaped. the stray `<`
// go last, once every `<br>` is a newline
internal fun String.withModelMarkupRepaired(): String =
    withMarkdownCodeAsHtml().replace(brTagRegex, "\n").replace(strayAngleRegex, "&lt;")

private fun String.withMarkdownCodeAsHtml(): String {
    if (!contains('`')) return this

    val repaired = StringBuilder()
    var rest = 0

    for (region in htmlCodeRegex.findAll(this)) {
        repaired.append(substring(rest, region.range.first).replace(markdownCodeRegex, ::markdownCodeAsHtml))
        repaired.append(region.value)
        rest = region.range.last + 1
    }
    repaired.append(substring(rest).replace(markdownCodeRegex, ::markdownCodeAsHtml))

    return repaired.toString()
}

private fun markdownCodeAsHtml(match: MatchResult): String {
    val (language, block, span) = match.destructured

    return when {
        span.isNotEmpty() -> "<code>${span.escapeCodeHtml()}</code>"
        language.isNotEmpty() -> "<pre><code class=\"language-$language\">${block.trimEnd().escapeCodeHtml()}</code></pre>"
        else -> "<pre>${block.trimEnd().escapeCodeHtml()}</pre>"
    }
}

private fun String.escapeCodeHtml(): String =
    replace(bareAmpersandRegex, "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

internal fun rethrowIfReplyNotFound(error: Throwable, replyParameters: ReplyParameters?) {
    if (replyParameters != null && error.isReplyMessageNotFound()) throw error
}

// every fallback degrades the payload, which cannot help when the chat refuses the bot itself: each retry
// would buy one more rejection. stop the cascade and let the caller act: delivery reports the chat, the
// scheduler parks its tasks.
internal fun rethrowIfChatUnreachable(error: Throwable) {
    if (error.isChatUnreachable()) throw error
}

// flood control says nothing about the payload either, so degrading only spends another rejected request. the
// whole send is worth repeating, which [withSendRetry] does once the error is out.
internal fun rethrowIfRateLimited(error: Throwable) {
    if (error.retryAfterOrNull() != null) throw error
}

// an unanswered send may have arrived, and every fallback resends in another shape: a video that timed out
// while telegram processed it would show up twice, and a 5xx from its gateway leaves the same doubt. one that
// never left says nothing about the payload, and [withSendRetry] repeats it whole.
internal fun rethrowIfUnanswered(error: Throwable) {
    if (error.isTelegramUnavailable()) throw error
}

// what every fallback asks first: only a payload telegram refused is worth sending in another shape
private fun rethrowUnlessRefused(error: Throwable, replyParameters: ReplyParameters?) {
    rethrowIfReplyNotFound(error, replyParameters)
    rethrowIfRateLimited(error)
    rethrowIfChatUnreachable(error)
    rethrowIfUnanswered(error)
}

// the longest wait a turn stands for. telegram can ask for minutes, which is worse than an unsent message: a
// silent chat and a turn holding its lock.
private val MAX_FLOOD_WAIT = 30.seconds

// how long a send waits before each new try at a connection that could not be made: a network blip passes
// within seconds, and by then the answer is written and paid for
private val RECONNECT_WAITS = listOf(1.seconds, 3.seconds, 10.seconds)

/**
 * Sends again where the failure says nothing about the payload: once after telegram's flood control named a
 * wait, and after each of [RECONNECT_WAITS] while no connection can be made. The whole [send] is repeated,
 * since each attempt rebuilds the payload from the [com.helltar.vusan.outbox.BotOutput]: byte streams a first
 * attempt consumed are not reusable.
 */
internal suspend fun withSendRetry(chatId: Long, send: suspend () -> Unit) {
    val reconnects = RECONNECT_WAITS.iterator()
    var waitedOutFlood = false

    while (true) {
        val error = runCatching { send() }.exceptionOrNull() ?: return
        error.rethrowIfCancellation()

        val floodWait = error.retryAfterOrNull()?.takeIf { it <= MAX_FLOOD_WAIT && !waitedOutFlood }

        val wait =
            when {
                floodWait != null -> floodWait.also { waitedOutFlood = true }
                error.isUnsent() && reconnects.hasNext() -> reconnects.next()
                else -> throw error
            }

        log.warn { "sending to chat=$chatId again in ${wait.inWholeSeconds}s: ${if (floodWait != null) "flood control" else "telegram cannot be reached"}" }
        delay(wait)
    }
}

/**
 * Sends a message for one person's eyes anchored by [replyParameters], and again unanchored when telegram
 * refuses the anchor (the ephemeral command came in over 15 seconds ago). Unanchored, only an administrator
 * may reach that person, so this can fail too, and the caller says what then.
 */
internal suspend fun sendEphemeralWithAnchorFallback(
    replyParameters: ReplyParameters?,
    send: suspend (replyParameters: ReplyParameters?) -> Unit,
) {
    runCatching { send(replyParameters) }
        .recoverCatching { error ->
            error.rethrowIfCancellation()
            if (replyParameters?.ephemeralMessageId == null || !error.isReplyTargetInvalid()) throw error

            log.warn { "ephemeral reply refused its anchor, sending it unanchored: ${error.message}" }
            send(null)
        }
        .getOrThrow()
}

internal suspend fun sendWithHtmlFallback(send: suspend (parseMode: String?) -> Unit) {
    runCatching { send(ParseMode.HTML) }
        .recoverCatching { e ->
            if (e.isEntityParseError()) {
                log.warn { "Telegram rejected HTML, retrying as plain text" }
                send(null)
            } else throw e
        }
        .getOrThrow()
}

// a rejected caption would otherwise degrade to literal HTML tags, so the media is resent without it and the
// caption arrives as a document, as in [TelegramOutputSender.sendReplyText].
internal suspend fun sendWithCaptionHtmlFallback(
    client: TelegramClient,
    target: Destination,
    caption: String?,
    replyParameters: ReplyParameters?,
    formattingFileNotice: String,
    // the mention goes only on the HTML attempt: in the file the caption becomes, it would notify nobody
    ping: HiddenPing? = null,
    send: suspend (caption: String?, parseMode: String?) -> Unit,
) {
    if (caption == null) {
        send(null, null)
        return
    }

    val html = caption.withModelMarkupRepaired()

    runCatching {
        send(ping?.before(html) ?: html, ParseMode.HTML)
        ping?.markCarried()
    }
        .recoverCatching { e ->
            if (e.isEntityParseError()) {
                log.warn { "Telegram rejected caption HTML, sending the caption as a $FALLBACK_DOCUMENT_FILENAME file" }
                send(null, null)
                sendCaptionApart(client, target, html, formattingFileNotice, replyParameters)
            } else throw e
        }
        .getOrThrow()
}

// the media is in the chat by now, so whatever becomes of its caption stays here: thrown up, it would send the
// media again, whole or as a document. a chat that is gone is still the caller's to know.
private suspend fun sendCaptionApart(
    client: TelegramClient,
    target: Destination,
    html: String,
    formattingFileNotice: String,
    replyParameters: ReplyParameters?,
) {
    runCatching {
        withSendRetry(target.chat.id) { sendTextAsDocument(client, target, html, formattingFileNotice, replyParameters) }
    }.onFailure { e ->
        e.rethrowIfCancellation()
        rethrowIfChatUnreachable(e)
        log.warn(e) { "the caption of a sent file was lost for chat=${target.chat.id}" }
    }
}

internal suspend fun sendMediaWithDocumentFallback(
    client: TelegramClient,
    target: Destination,
    replyParameters: ReplyParameters?,
    mediaLabel: String,
    bytes: ByteArray,
    filename: String,
    caption: String?,
    formattingFileNotice: String,
    send: suspend () -> Unit,
    onTextFallback: suspend () -> Unit = {},
    replyMarkup: InlineKeyboardMarkup? = null,
    ping: HiddenPing? = null,
) {
    runCatching { send() }
        .recoverCatching { e ->
            e.rethrowIfCancellation()
            rethrowUnlessRefused(e, replyParameters)
            log.warn(e) { "$mediaLabel failed for chat=${target.chat.id}, retrying as document" }
            sendDocumentWithCaptionFallback(client, target, bytes, filename, caption, replyParameters, formattingFileNotice, replyMarkup, ping)
        }
        .onFailure { e ->
            e.rethrowIfCancellation()
            rethrowUnlessRefused(e, replyParameters)
            log.warn(e) { "$mediaLabel document fallback failed for chat=${target.chat.id}, falling back to text" }
            onTextFallback()
        }
}

internal suspend fun sendOrFallback(
    target: Destination,
    replyParameters: ReplyParameters?,
    failureMessage: String,
    send: suspend () -> Unit,
    onFallback: suspend () -> Unit = {},
) {
    runCatching { send() }.onFailure { e ->
        e.rethrowIfCancellation()
        rethrowUnlessRefused(e, replyParameters)
        log.warn(e) { "$failureMessage chat=${target.chat.id}" }
        onFallback()
    }
}

/**
 * One item of a group sent apart after the group itself was refused. Its own refusal is logged and the next
 * item goes on. A flood wait is waited out here, since thrown up it would resend the items already in the
 * chat; a chat that is gone refuses the rest as well, so that stops them and reaches the caller.
 */
internal suspend fun sendFallbackItem(target: Destination, label: String, send: suspend () -> Unit) {
    runCatching { withSendRetry(target.chat.id) { send() } }.onFailure { e ->
        e.rethrowIfCancellation()
        rethrowIfChatUnreachable(e)
        log.warn(e) { "Fallback $label failed for chat=${target.chat.id}" }
    }
}

internal suspend fun sendDocumentWithCaptionFallback(
    client: TelegramClient,
    target: Destination,
    bytes: ByteArray,
    filename: String,
    caption: String?,
    replyParameters: ReplyParameters?,
    formattingFileNotice: String,
    replyMarkup: InlineKeyboardMarkup? = null,
    ping: HiddenPing? = null,
) {
    sendWithCaptionHtmlFallback(client, target, caption, replyParameters, formattingFileNotice, ping) { text, parseMode ->
        sendDocumentFile(client, target, bytes, filename, text, parseMode, replyParameters, replyMarkup)
    }
}

internal suspend fun sendTextAsDocument(
    client: TelegramClient,
    target: Destination,
    text: String,
    notice: String,
    replyParameters: ReplyParameters?,
    replyMarkup: InlineKeyboardMarkup? = null,
) {
    runCatching {
        sendDocumentFile(
            client,
            target,
            htmlReplyDocument(text).encodeToByteArray(),
            FALLBACK_DOCUMENT_FILENAME,
            caption = notice,
            parseMode = null,
            replyParameters = replyParameters,
            replyMarkup = replyMarkup,
        )
    }.recoverCatching { e ->
        e.rethrowIfCancellation()
        rethrowUnlessRefused(e, replyParameters)
        log.warn(e) { "Document fallback failed for chat=${target.chat.id}, sending plain text" }
        sendTextMessage(client, target, text, parseMode = null, replyParameters = replyParameters, replyMarkup = replyMarkup)
    }.getOrThrow()
}

internal suspend fun sendMarkdownDocument(
    client: TelegramClient,
    target: Destination,
    markdown: String,
    replyParameters: ReplyParameters?,
) {
    runCatching {
        sendDocumentFile(
            client,
            target,
            markdown.encodeToByteArray(),
            MARKDOWN_DOCUMENT_FILENAME,
            caption = null,
            parseMode = null,
            replyParameters = replyParameters,
        )
    }.recoverCatching { e ->
        e.rethrowIfCancellation()
        rethrowUnlessRefused(e, replyParameters)
        log.warn(e) { "Markdown document fallback failed for chat=${target.chat.id}, sending plain text" }
        sendTextMessage(client, target, markdown, parseMode = null, replyParameters = replyParameters)
    }.getOrThrow()
}
