package com.helltar.vusan.telegram.delivery

import com.helltar.vusan.outbox.AgentResult
import com.helltar.vusan.tools.ToolActivity
import com.helltar.vusan.grouplog.GroupLogEntry
import com.helltar.vusan.grouplog.GroupLogRepository
import com.helltar.vusan.common.collapseWhitespaceAndCap
import com.helltar.vusan.common.escapeHtml
import com.helltar.vusan.common.rethrowIfCancellation
import com.helltar.vusan.delivery.Attribution
import com.helltar.vusan.delivery.Destination
import com.helltar.vusan.delivery.DeliveryOutcome
import com.helltar.vusan.delivery.OutputDelivery
import com.helltar.vusan.delivery.Standalone
import com.helltar.vusan.delivery.TurnDelivery
import com.helltar.vusan.request.Language
import com.helltar.vusan.i18n.Messages
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.outbox.OutboxItem
import com.helltar.vusan.request.ChatRef
import com.helltar.vusan.request.RequestContext
import com.helltar.vusan.request.UserRef
import com.helltar.vusan.telegram.PollRegistry
import com.helltar.vusan.telegram.WidgetRegistry
import com.helltar.vusan.telegram.api
import com.helltar.vusan.telegram.callback.taskTagKeyboard
import com.helltar.vusan.telegram.inbound.forumTopicIdOrNull
import com.helltar.vusan.telegram.inbound.isEphemeral
import com.helltar.vusan.telegram.inbound.senderIdOrNull
import com.helltar.vusan.telegram.inbound.language
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds
import org.telegram.telegrambots.meta.api.methods.ActionType
import org.telegram.telegrambots.meta.api.methods.ParseMode
import org.telegram.telegrambots.meta.api.methods.send.SendChatAction
import org.telegram.telegrambots.meta.api.objects.ReplyParameters
import org.telegram.telegrambots.meta.api.objects.ephemeral.EphemeralMessageParameters
import org.telegram.telegrambots.meta.api.objects.message.Message
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup
import org.telegram.telegrambots.meta.generics.TelegramClient
import java.time.Instant

internal fun replyParameters(replyToMessageId: Int?): ReplyParameters? =
    replyToMessageId?.let { ReplyParameters.builder().messageId(it).build() }

// an ephemeral message has no message id, only an ephemeral one, and a reply to it is ephemeral too
internal fun ephemeralReplyParameters(ephemeralMessageId: Int): ReplyParameters =
    ReplyParameters.builder().ephemeralMessageId(ephemeralMessageId).build()

// where an answer belongs. an anchored reply finds its topic, but anything unanchored (a notice, a scheduled
// fire, an item after the anchor is gone) needs the topic named or lands in the forum's General.
internal val Message.destination: Destination
    get() = Destination(ChatRef(chatId), forumTopicIdOrNull)

// the chat action shown just before an item is delivered ("sending photo", "recording audio"). reactions get
// none.
internal fun botActionFor(output: BotOutput): ActionType? = when (output) {
    is BotOutput.Photo, is BotOutput.PhotoGroup -> ActionType.UPLOAD_PHOTO
    is BotOutput.Document, is BotOutput.DocumentGroup -> ActionType.UPLOAD_DOCUMENT
    is BotOutput.Audio, is BotOutput.AudioGroup -> ActionType.UPLOAD_DOCUMENT
    is BotOutput.Video, is BotOutput.Animation -> ActionType.UPLOAD_VIDEO
    is BotOutput.VideoNote -> ActionType.RECORD_VIDEO_NOTE
    is BotOutput.Voice -> ActionType.RECORD_VOICE
    is BotOutput.Text,
    is BotOutput.InlineChoice,
    is BotOutput.RichMessage,
    is BotOutput.Quiz,
    is BotOutput.Poll,
    is BotOutput.Widget,
    is BotOutput.SharedWidget -> ActionType.TYPING
    // a reaction is instant, and a sticker is resent by file_id.
    is BotOutput.Reaction, is BotOutput.Sticker -> null
}

// what the bot said, for the group transcript: text where an output carries words, otherwise a short label,
// as for a person's media.
private fun BotOutput.groupLogText(): String? = when (this) {
    is BotOutput.Text -> text
    is BotOutput.RichMessage -> markdown
    is BotOutput.InlineChoice -> question
    is BotOutput.Quiz -> question
    is BotOutput.Poll -> question
    is BotOutput.Widget -> caption
    is BotOutput.SharedWidget -> caption
    else -> null
}

private fun BotOutput.groupLogDescriptor(): String? = when (this) {
    is BotOutput.Photo -> "photo"
    is BotOutput.PhotoGroup -> "photo album"
    is BotOutput.Document -> filename
    is BotOutput.DocumentGroup -> "documents"
    is BotOutput.Animation -> "animation"
    is BotOutput.Sticker -> "sticker"
    is BotOutput.Voice -> "voice"
    is BotOutput.VideoNote -> "video note"
    is BotOutput.Video -> "video"
    is BotOutput.Audio -> "audio"
    is BotOutput.AudioGroup -> "tracks"
    is BotOutput.Widget, is BotOutput.SharedWidget -> "widget"
    // a reaction is not a message, so it leaves no row.
    else -> null
}

// the chat action while a tool runs, hinting at slow media (image generation, video download, speech). the
// activity is resolved by `toolActivityFor`; this only maps it to a telegram action. everything else reads as
// typing.
internal fun chatActionFor(activity: ToolActivity?): ActionType = when (activity) {
    ToolActivity.SEARCHING_IMAGES, ToolActivity.DRAWING -> ActionType.UPLOAD_PHOTO
    ToolActivity.SEARCHING_GIF, ToolActivity.DOWNLOADING_VIDEO, ToolActivity.FILMING -> ActionType.UPLOAD_VIDEO
    ToolActivity.DOWNLOADING_AUDIO, ToolActivity.SENDING_FILE -> ActionType.UPLOAD_DOCUMENT
    ToolActivity.SPEAKING -> ActionType.RECORD_VOICE
    else -> ActionType.TYPING
}

// a public @username where there is one, otherwise a link to the account behind the display name. HTML
// because notices are parsed as HTML, and the name is escaped as user text.
private val Attribution.mention: String
    get() =
        username?.let { "@$it" }
            ?: """<a href="tg://user?id=${person.id}">${(displayName ?: person.id.toString()).escapeHtml()}</a>"""

/**
 * [onStickerRejected] gets the catalog id of a sticker telegram refused. A hint, not a verdict: the catalog
 * schedules an early re-read of the set, since a send can fail for reasons unrelated to the sticker
 * (restricted chat, rate limit). [onStickerSent] gets the chat and catalog id of every sticker sent, so the
 * shortlist does not offer it again soon.
 */
class TelegramDelivery(
    private val client: TelegramClient,
    private val onStickerRejected: (suspend (Long) -> Unit)? = null,
    private val groupLog: GroupLogRepository? = null,
    private val polls: PollRegistry? = null,
    private val onStickerSent: ((chatId: Long, catalogId: Long) -> Unit)? = null,
    private val widgets: WidgetRegistry? = null,
) : OutputDelivery {

    private data class DeliveryTarget(val chat: Destination, val replyToMessageId: Int? = null) {

        val chatId: Long
            get() = chat.chat.id

        constructor(chatId: Long) : this(Destination(ChatRef(chatId)))

        fun withoutReply(): DeliveryTarget =
            if (replyToMessageId == null)
                this
            else
                copy(replyToMessageId = null)
    }

    private enum class ItemDeliveryOutcome { Ok, ReplyMissing, PrivateBlocked, ChatUnreachable, Unanswered, Failed }

    /**
     * How a group task's answer says whose it is: [keyboard] under its last message that can carry it, [ping]
     * before its first words, and [carrierText] for a message of its own carrying whichever of the two found no
     * place. With [whenUnanchored] both wait for the answer to stand alone: under the message that set the
     * task up, the reply already says whose it is. One per delivery, since [ping] remembers whether it went out.
     */
    private class PostTag(
        val keyboard: InlineKeyboardMarkup,
        val ping: HiddenPing?,
        val carrierText: String,
        val whenUnanchored: Boolean,
    )

    private data class DispatchOutcome(
        val replyUnavailable: Boolean,
        val chatUnreachable: Boolean,
        val privateBlocked: Boolean,
        // a message reached the chat itself, not only the private one; a turn that chose silence sends nothing
        val arrivedInChat: Boolean,
    ) {

        // `replyUnavailable` is about one anchor, so it never reaches the caller: it says nothing about the
        // next send. a chat that is gone outranks a closed private one, since it stops every task there.
        fun asOutcome(): DeliveryOutcome =
            when {
                chatUnreachable -> DeliveryOutcome.Unreachable
                privateBlocked -> DeliveryOutcome.PrivateChatClosed
                else -> DeliveryOutcome.Handled
            }
    }

    /**
     * The answer to a turn someone started in [destination]: under [anchorMessageId] (their message, the
     * question whose button they pressed, the widget they tapped) while it exists, on its own after. [sender]
     * is whose private chat a turn that asked for it writes to.
     */
    suspend fun answer(result: AgentResult, destination: Destination, anchorMessageId: Int?, sender: Long?, messages: Messages) {
        val originTarget = DeliveryTarget(destination, replyToMessageId = anchorMessageId)

        dispatch(
            result = result.withLongTextsSplit(),
            originTarget = originTarget,
            currentChatTarget = originTarget.withoutReply(),
            senderPrivateChatId = sender,
            messages = messages,
        )
    }

    override suspend fun deliver(delivery: TurnDelivery): DeliveryOutcome {
        val messages = Messages.of(delivery.language)
        val plainTarget = DeliveryTarget(delivery.destination)
        val attribution = delivery.attribution
        val tag = (attribution?.standalone as? Standalone.Tag)?.let { postTag(attribution, it, messages) }

        val outcome =
            dispatch(
                result = delivery.result.withLongTextsSplit(),
                originTarget = plainTarget.copy(replyToMessageId = attribution?.anchorMessageId),
                currentChatTarget = plainTarget,
                senderPrivateChatId = delivery.recipient.id,
                messages = messages,
                announcePrivateBlocked = false,
                tag = tag,
            )

        // a follow-up that could not answer its message names the person after it, as anyone picking the talk
        // up would; that is what notifies them. nothing sent, nothing to name them under.
        val mentionAfter =
            attribution?.standalone == Standalone.Mention &&
                    (attribution.anchorMessageId == null || outcome.replyUnavailable)

        if (mentionAfter && outcome.arrivedInChat && !outcome.chatUnreachable) {
            return notify(delivery.destination, attribution.mention).takeIf { it.isUnreachable } ?: outcome.asOutcome()
        }

        return outcome.asOutcome()
    }

    private fun postTag(attribution: Attribution, tag: Standalone.Tag, messages: Messages): PostTag {
        val owner = attribution.person.id
        val name = attribution.displayName ?: attribution.username ?: owner.toString()

        return PostTag(
            keyboard = taskTagKeyboard(owner, tag.taskId, name),
            ping = HiddenPing(owner).takeIf { tag.ping },
            carrierText = tag.title?.escapeHtml() ?: messages.taskTagCarrier,
            whenUnanchored = attribution.anchorMessageId != null,
        )
    }

    override suspend fun deliverUnprompted(
        destination: Destination,
        outputs: List<BotOutput>,
        anchorMessageId: Int?,
    ): DeliveryOutcome {
        val plainTarget = DeliveryTarget(destination)

        return dispatch(
            result = AgentResult(outputs.map { OutboxItem(it, toPrivate = false) }, comment = null),
            originTarget = plainTarget.copy(replyToMessageId = anchorMessageId),
            currentChatTarget = plainTarget,
            senderPrivateChatId = null,
            messages = Messages.of(Language.DEFAULT),
        ).asOutcome()
    }

    /**
     * Records in the group transcript what [context]'s turn posted while still running (an announced plan, an
     * interim message), at the moment it appeared. Left to the turn's delivery it would carry the end time,
     * and a queued turn reads the transcript before that.
     */
    suspend fun recordPostedMidTurn(context: RequestContext, text: String) {
        if (context.chat.isPrivate) return

        recordBotMessage(
            chatId = context.chatRef.id,
            threadId = context.chat.threadId,
            routedToPrivate = false,
            senderPrivateChatId = null,
            text = text,
            descriptor = null,
            answering = context.messageId,
        )
    }

    /** A canned line in [destination] under [anchorMessageId], e.g. for a turn a widget press started that failed. */
    suspend fun reply(destination: Destination, anchorMessageId: Int?, text: String) {
        withFloodWaitRetry(destination.chat.id) {
            TelegramOutputSender.sendText(client, destination, text, replyParameters(anchorMessageId))
        }
    }

    /**
     * Sends a canned reply (a command answer, a voice notice, a fallback after a failed turn) without the
     * agent-reply machinery: no formatting fallbacks, private routing or retry when the anchor is gone.
     * [replyToMessageId] anchors it elsewhere, as an inline choice needs: the question carries the buttons,
     * the answer goes under the asking message.
     */
    suspend fun sendReply(message: Message, text: String, replyToMessageId: Int? = null) {
        // an ephemeral message's id is 0, which no reply can hang under
        reply(message.destination, replyToMessageId ?: message.messageId.takeUnless { message.isEphemeral }, text)
    }

    /**
     * A reply only [message]'s sender sees, as a telegram ephemeral message: anchored to the ephemeral
     * message it answers while still within its 15 seconds, otherwise sent on the bot's own standing, which
     * only an administrator has. So this may fail, and the caller says what then.
     */
    suspend fun sendForSenderOnly(message: Message, text: String) {
        val receiver = requireNotNull(message.from?.id) { "An ephemeral reply needs a person to receive it" }

        withFloodWaitRetry(message.chatId) {
            sendEphemeralWithAnchorFallback(message.ephemeralMessageId?.let(::ephemeralReplyParameters)) { anchor ->
                sendTextMessage(
                    client = client,
                    target = message.destination,
                    text = text,
                    parseMode = ParseMode.HTML,
                    replyParameters = anchor,
                    ephemeral = EphemeralMessageParameters.builder().receiverUserId(receiver).build(),
                )
            }
        }
    }

    /**
     * Sends a plain-text notice from the bot, with no reply anchor and no formatting fallbacks. Only an
     * unreachable chat is reported; any other failure is logged and treated as handled, since it says nothing
     * about the next send.
     */
    override suspend fun notify(destination: Destination, text: String): DeliveryOutcome {
        val target = destination

        return runCatching {
            withFloodWaitRetry(target.chat.id) {
                TelegramOutputSender.sendText(client, target, text, replyParameters = null)
            }

            DeliveryOutcome.Handled
        }.getOrElse { error ->
            error.rethrowIfCancellation()
            log.warn(error) { "failed to send notice to chat=${target.chat.id}" }

            if (error.isChatUnreachable()) DeliveryOutcome.Unreachable else DeliveryOutcome.Handled
        }
    }

    /** As [notify]; the one refusal reported is the person's own, a chat never opened or blocked. */
    override suspend fun notifyPrivately(person: UserRef, text: String): DeliveryOutcome {
        val chatId = person.id

        return runCatching {
            withFloodWaitRetry(chatId) {
                TelegramOutputSender.sendText(client, Destination(ChatRef(chatId)), text, replyParameters = null)
            }

            DeliveryOutcome.Handled
        }.getOrElse { error ->
            error.rethrowIfCancellation()
            log.warn(error) { "failed to send notice to the private chat of user=$chatId" }

            if (isPrivateChatBlocked(error)) DeliveryOutcome.PrivateChatClosed else DeliveryOutcome.Handled
        }
    }

    private suspend fun dispatch(
        result: AgentResult,
        originTarget: DeliveryTarget,
        currentChatTarget: DeliveryTarget,
        senderPrivateChatId: Long?,
        messages: Messages,
        // a turn somebody is waiting on says so where they asked; a scheduled one leaves it to its caller,
        // which knows whether the task goes on.
        announcePrivateBlocked: Boolean = true,
        tag: PostTag? = null,
    ): DispatchOutcome {
        val comment = result.comment?.takeIf { it.isNotBlank() }
        var replyUnavailable = false
        var chatUnreachable = false
        var privateBlocked = false
        var sentAnything = false
        var arrivedInChat = false
        var keyboardLanded = false

        val captionIndex =
            comment?.takeIf { it.length <= MAX_CAPTION_CHARS }?.let { singleCaptionIndex(result.outputs, result.commentToPrivate) } ?: -1
        val commentAlone = comment != null && captionIndex == -1
        val commentInChat = comment != null && !result.commentToPrivate
        val chatItems = result.outputs.withIndex().filter { !it.value.delivered && !it.value.toPrivate }

        // the first words the chat gets: the comment, alone or as a caption, or else the first text
        val pingIndex =
            when {
                tag?.ping == null -> null
                commentInChat -> if (commentAlone) COMMENT_INDEX else captionIndex.takeIf { it >= 0 && chatItems.any { item -> item.index == it } }
                else -> chatItems.firstOrNull { it.value.output is BotOutput.Text }?.index
            }

        // the last message that can carry a button; a ping with no words to ride on goes on a message of its
        // own, which then carries the button too
        val keyboardIndex =
            when {
                tag == null || (tag.ping != null && pingIndex == null) -> null
                commentAlone && commentInChat -> COMMENT_INDEX
                else -> chatItems.lastOrNull { it.value.output.acceptsReplyMarkup }?.index
            }

        // a one-time task's tag waits for its answer to stand alone; a recurring one shows from the start
        fun tagShows(): Boolean = tag != null && (!tag.whenUnanchored || replyUnavailable)

        // one output into the chat or the sender's DM, with a transcript row only for a send that happened;
        // false when nothing arrived, so the caption riding on it is not lost. [ping] and [keyboard] say whether
        // the tag's ping or button is meant to ride on it; the transcript keeps the words as written.
        suspend fun deliverOne(
            output: BotOutput,
            caption: String?,
            toPrivate: Boolean,
            replyTo: Int? = null,
            ping: Boolean = false,
            keyboard: Boolean = false,
        ): Boolean {
            // pace only behind an attempted send: if the whole outbox went out mid-run, the comment is the
            // first thing sent here
            if (sentAnything) delay(INTER_MESSAGE_DELAY)

            sentAnything = true

            val privateTarget = senderPrivateChatId?.takeIf { toPrivate }?.let { DeliveryTarget(it) }
            val routedToPrivate = privateTarget != null
            val target = privateTarget ?: if (replyUnavailable) currentChatTarget else originTarget
            // an item answering another message of the chat is anchored there, whatever became of the turn's own
            val chosenAnchor = replyTo?.takeUnless { routedToPrivate }
            val deliveryTarget =
                when {
                    chosenAnchor != null -> currentChatTarget.copy(replyToMessageId = chosenAnchor)
                    routedToPrivate || replyUnavailable -> target.withoutReply()
                    else -> target
                }

            indicateAction(deliveryTarget.chat, botActionFor(output))

            val tagging =
                tag?.takeUnless { routedToPrivate }?.let {
                    Tagging(it.ping?.takeIf { ping && !it.carried }, it.keyboard.takeIf { keyboard && !keyboardLanded })
                }
            val shown = tagging?.takeIf { tagShows() }
            // the origin turned out to be gone, so the item stands alone after all; a message it merely replied
            // to says nothing about the origin
            val shownUnanchored = if (chosenAnchor == null) tagging else shown

            // a poll is remembered only where its answers can be read back: the transcript covers groups, and
            // the same guard keeps a redirected reply out.
            val pollRegistry = polls?.takeIf { !routedToPrivate && deliveryTarget.chatId != senderPrivateChatId }
            val outcome =
                deliverItem(
                    output, deliveryTarget, caption, routedToPrivate, currentChatTarget, messages, pollRegistry,
                    shown, shownUnanchored,
                )

            // a chosen message that is gone says nothing about the turn's own anchor
            if (outcome == ItemDeliveryOutcome.ReplyMissing && chosenAnchor == null) replyUnavailable = true

            val landed = if (outcome == ItemDeliveryOutcome.ReplyMissing) shownUnanchored else shown

            // a reaction is no message: nothing stands above a tag sent after it
            if (outcome in ARRIVED && !routedToPrivate && output !is BotOutput.Reaction) arrivedInChat = true
            if (outcome in ARRIVED && landed?.keyboard != null) keyboardLanded = true

            when (outcome) {
                ItemDeliveryOutcome.Ok, ItemDeliveryOutcome.ReplyMissing -> {
                    recordBotMessage(
                        chatId = deliveryTarget.chatId,
                        threadId = deliveryTarget.chat.threadId,
                        routedToPrivate = routedToPrivate,
                        senderPrivateChatId = senderPrivateChatId,
                        text = caption ?: output.groupLogText(),
                        descriptor = output.groupLogDescriptor(),
                        answering = originTarget.replyToMessageId,
                    )

                    return true
                }

                ItemDeliveryOutcome.PrivateBlocked -> {
                    if (!privateBlocked && announcePrivateBlocked) notifyPrivateChatBlocked(originTarget, messages)

                    privateBlocked = true

                    return false
                }

                ItemDeliveryOutcome.ChatUnreachable -> {
                    chatUnreachable = true

                    return false
                }

                // telegram may have shown it without saying so: the caption is not sent again, and the
                // transcript does not claim an unconfirmed message
                ItemDeliveryOutcome.Unanswered -> return true

                ItemDeliveryOutcome.Failed -> return false
            }
        }

        var captionArrived = false

        for ((index, item) in result.outputs.withIndex()) {
            // already posted mid-run (an announced plan) and recorded then; sending it again would repeat it.
            if (item.delivered) continue

            val caption = comment?.takeIf { index == captionIndex }
            val itemArrived =
                deliverOne(
                    item.output, caption, item.toPrivate, item.replyTo,
                    ping = index == pingIndex,
                    keyboard = index == keyboardIndex,
                )

            if (caption != null && itemArrived) captionArrived = true

            // every remaining item would fail the same way.
            if (chatUnreachable) break
        }

        // the comment goes alone when no item could carry it or the carrier never arrived: the words are the
        // answer, the media only rode on them. last in the chat, it takes whatever of the tag has not landed.
        if (comment != null && !captionArrived && !chatUnreachable) {
            deliverOne(BotOutput.Text(comment), caption = null, toPrivate = result.commentToPrivate, ping = true, keyboard = true)
        }

        val tagMissing = tagShows() && (!keyboardLanded || tag?.ping?.carried == false)

        if (tagMissing && arrivedInChat && !chatUnreachable) {
            chatUnreachable = sendTagCarrier(currentChatTarget, requireNotNull(tag), keyboardLanded)
        }

        return DispatchOutcome(replyUnavailable, chatUnreachable, privateBlocked, arrivedInChat)
    }

    // whatever of a tag found no place in the answer: an album, a sticker, a question with buttons of its own,
    // or words that never arrived. best-effort, as the answer itself is already in the chat; true only when the
    // chat refuses the bot altogether, which the scheduler must hear.
    private suspend fun sendTagCarrier(target: DeliveryTarget, tag: PostTag, keyboardLanded: Boolean): Boolean =
        runCatching {
            withFloodWaitRetry(target.chatId) {
                TelegramOutputSender.sendText(
                    client = client,
                    target = target.chat,
                    text = tag.carrierText,
                    replyParameters = null,
                    replyMarkup = tag.keyboard.takeUnless { keyboardLanded },
                    ping = tag.ping?.takeUnless { it.carried },
                )
            }

            false
        }.getOrElse {
            it.rethrowIfCancellation()
            log.warn(it) { "failed to send a task's tag on its own to chat=[${target.chatId}]" }

            it.isChatUnreachable()
        }

    // an already delivered item can neither carry the caption nor keep the last media output from taking it, and
    // a caption goes only where the comment goes: words meant for the private chat must not ride on the chat's media.
    private fun singleCaptionIndex(outputs: List<OutboxItem>, commentToPrivate: Boolean): Int {
        val pending = outputs.withIndex().filter { !it.value.delivered }

        if (
            pending.any {
                it.value.output is BotOutput.Text ||
                        it.value.output is BotOutput.InlineChoice ||
                        it.value.output is BotOutput.RichMessage
            }
        ) {
            return -1
        }
        val captionables = pending.filter { it.value.output.acceptsCaption && it.value.toPrivate == commentToPrivate }

        return if (captionables.size == 1) captionables.single().index else -1
    }

    private suspend fun deliverItem(
        item: BotOutput,
        deliveryTarget: DeliveryTarget,
        caption: String?,
        routedToPrivate: Boolean,
        currentChatTarget: DeliveryTarget,
        messages: Messages,
        pollRegistry: PollRegistry? = null,
        tagging: Tagging? = null,
        taggingUnanchored: Tagging? = null,
    ): ItemDeliveryOutcome {
        try {
            sendOutgoing(deliveryTarget, item, caption, messages, pollRegistry, tagging)
            noteStickerSent(item, deliveryTarget)
            return ItemDeliveryOutcome.Ok
        } catch (e: Throwable) {
            e.rethrowIfCancellation()

            if (!routedToPrivate && deliveryTarget.replyToMessageId != null && e.isReplyMessageNotFound()) {
                return deliverWithoutReply(item, currentChatTarget, caption, messages, pollRegistry, taggingUnanchored)
            }

            if (routedToPrivate && isPrivateChatBlocked(e)) {
                return ItemDeliveryOutcome.PrivateBlocked
            }

            if (!routedToPrivate && e.isChatUnreachable()) {
                log.warn(e) { "chat=${deliveryTarget.chatId} no longer accepts messages from the bot" }
                return ItemDeliveryOutcome.ChatUnreachable
            }

            if (item is BotOutput.Sticker && e.isWrongFileIdentifier()) {
                reportRejectedSticker(item.catalogId)
            }

            if (e.isUnanswered()) {
                log.warn(e) { "no answer to an outgoing item in chat=${deliveryTarget.chatId}, not sending it again" }
                return ItemDeliveryOutcome.Unanswered
            }

            // every fallback was tried, so nothing arrived: the caller must neither record it nor drop a
            // caption with it
            log.warn(e) { "failed to send outgoing item to chat=${deliveryTarget.chatId}" }

            return ItemDeliveryOutcome.Failed
        }
    }

    // the anchor is gone, so send unanchored; a second refusal is a failure of its own
    private suspend fun deliverWithoutReply(
        item: BotOutput,
        target: DeliveryTarget,
        caption: String?,
        messages: Messages,
        pollRegistry: PollRegistry?,
        tagging: Tagging?,
    ): ItemDeliveryOutcome =
        try {
            sendOutgoing(target, item, caption, messages, pollRegistry, tagging)
            noteStickerSent(item, target)
            ItemDeliveryOutcome.ReplyMissing
        } catch (e: Throwable) {
            e.rethrowIfCancellation()
            log.warn(e) { "failed to send outgoing item to chat=${target.chatId} without reply" }

            when {
                e.isChatUnreachable() -> ItemDeliveryOutcome.ChatUnreachable
                e.isUnanswered() -> ItemDeliveryOutcome.Unanswered
                else -> ItemDeliveryOutcome.Failed
            }
        }

    // a recap showing the questions without the answers reads as if nobody replied. best-effort: the message
    // is delivered either way.
    private suspend fun recordBotMessage(
        chatId: Long,
        threadId: Int?,
        routedToPrivate: Boolean,
        senderPrivateChatId: Long?,
        text: String?,
        descriptor: String?,
        answering: Int?,
    ) {
        val repository = groupLog ?: return

        // a reply redirected to the DM never happened in the group, so the transcript must not claim it; the
        // conversation history still keeps it. a private chat is never in the group log.
        if (routedToPrivate || chatId == senderPrivateChatId) return
        if (text == null && descriptor == null) return

        runCatching {
            repository.record(
                GroupLogEntry(
                    chat = ChatRef(chatId),
                    messageId = null,
                    kind = GroupLogEntry.BOT_KIND,
                    sentAt = Instant.now(),
                    text = text?.collapseWhitespaceAndCap(MAX_BOT_TEXT_CHARS),
                    // a document's descriptor is its file name, which the bot chose and nothing else caps
                    descriptor = descriptor?.collapseWhitespaceAndCap(GroupLogEntry.MAX_DESCRIPTOR_CHARS),
                    threadId = threadId,
                    // the anchor is how the recent-chat slice knows this exchange is already in that user's
                    // own history.
                    replyToMessageId = answering,
                ),
            )
        }.onFailure {
            it.rethrowIfCancellation()
            log.warn(it) { "failed to record a bot message in the chat log for chat=$chatId" }
        }
    }

    private fun noteStickerSent(item: BotOutput, target: DeliveryTarget) {
        if (item is BotOutput.Sticker) onStickerSent?.invoke(target.chatId, item.catalogId)
    }

    private suspend fun reportRejectedSticker(catalogId: Long) {
        val report = onStickerRejected ?: return

        runCatching { report(catalogId) }
            .onFailure {
                it.rethrowIfCancellation()
                log.warn(it) { "failed to report rejected sticker id=$catalogId to the catalog" }
            }
    }

    // best-effort: the indicator is cosmetic and must never abort the delivery.
    private suspend fun indicateAction(target: Destination, action: ActionType?) {
        action ?: return
        runCatching {
            client.api {
                executeAsync(
                    SendChatAction.builder()
                        .chatId(target.chat.id)
                        .messageThreadId(target.threadId)
                        .action(action.toString())
                        .build(),
                )
            }
        }.onFailure { it.rethrowIfCancellation() }
    }

    private suspend fun notifyPrivateChatBlocked(originTarget: DeliveryTarget, messages: Messages) {
        runCatching { sendText(originTarget, messages.privateBlockedNotice) }
            .onFailure { it.rethrowIfCancellation() }
    }

    private suspend fun sendText(target: DeliveryTarget, text: String) {
        withFloodWaitRetry(target.chatId) {
            TelegramOutputSender
                .sendText(
                    client,
                    target.chat,
                    text,
                    replyParameters(target.replyToMessageId),
                )
        }
    }

    private suspend fun sendOutgoing(
        target: DeliveryTarget,
        item: BotOutput,
        caption: String?,
        messages: Messages,
        pollRegistry: PollRegistry? = null,
        tagging: Tagging? = null,
    ) {
        withFloodWaitRetry(target.chatId) {
            TelegramOutputSender
                .send(
                    client,
                    item,
                    target.chat,
                    replyParameters(target.replyToMessageId),
                    caption,
                    messages.formattingAsFileNotice,
                    onPollSent =
                        pollRegistry?.let { registry ->
                            { pollId -> registry.remember(pollId, target.chatId, item) }
                        },
                    onWidgetSent = widgets?.let { registry -> { widget -> rememberWidget(registry, target.chat, widget, item) } },
                    replyMarkup = tagging?.keyboard,
                    ping = tagging?.ping,
                )
        }
    }

    // a press is matched against this row; without it the widget still shows, its presses answered with
    // nothing, so a failure here must not fail a send telegram already made.
    private suspend fun rememberWidget(registry: WidgetRegistry, target: Destination, sent: SentWidget, item: BotOutput) {
        runCatching { registry.remember(target, sent, item) }
            .onFailure {
                it.rethrowIfCancellation()
                log.warn(it) { "failed to remember widget msg=[${sent.messageId}] in chat=[${target.chat.id}]; presses in it go unanswered" }
            }
    }

    private fun isPrivateChatBlocked(error: Throwable): Boolean =
        error.isForbidden()

    // what of a group task's tag one send carries
    private data class Tagging(val ping: HiddenPing?, val keyboard: InlineKeyboardMarkup?)

    private companion object {
        const val MAX_CAPTION_CHARS = 1000

        // stands for the comment sent on its own, which has no index among the outputs
        const val COMMENT_INDEX = -2

        val ARRIVED = setOf(ItemDeliveryOutcome.Ok, ItemDeliveryOutcome.ReplyMissing, ItemDeliveryOutcome.Unanswered)

        const val MAX_BOT_TEXT_CHARS = GroupLogEntry.MAX_TEXT_CHARS

        // paces multi-output replies so a batch rarely trips telegram's per-chat rate limit;
        // `withFloodWaitRetry` handles the ones that do, at the cost of the wait telegram names.
        val INTER_MESSAGE_DELAY = 700.milliseconds

        val log = KotlinLogging.logger {}
    }
}
