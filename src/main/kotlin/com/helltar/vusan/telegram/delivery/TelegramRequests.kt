package com.helltar.vusan.telegram.delivery

import com.helltar.vusan.common.rethrowIfCancellation
import com.helltar.vusan.delivery.Destination
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.telegram.api
import com.helltar.vusan.telegram.send

import java.io.ByteArrayInputStream
import org.telegram.telegrambots.meta.api.methods.AnswerCallbackQuery
import org.telegram.telegrambots.meta.api.methods.polls.SendPoll
import org.telegram.telegrambots.meta.api.methods.reactions.SetMessageReaction
import org.telegram.telegrambots.meta.api.methods.send.SendAnimation
import org.telegram.telegrambots.meta.api.methods.send.SendSticker
import org.telegram.telegrambots.meta.api.methods.send.SendDocument
import org.telegram.telegrambots.meta.api.methods.send.SendMediaGroup
import org.telegram.telegrambots.meta.api.methods.send.SendMessage
import org.telegram.telegrambots.meta.api.methods.send.SendRichMessage
import org.telegram.telegrambots.meta.api.methods.updatingmessages.DeleteMessage
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditEphemeralMessageText
import org.telegram.telegrambots.meta.api.methods.updatingmessages.EditMessageText
import org.telegram.telegrambots.meta.api.objects.InputFile
import org.telegram.telegrambots.meta.api.objects.ReplyParameters
import org.telegram.telegrambots.meta.api.objects.ephemeral.EphemeralMessageParameters
import org.telegram.telegrambots.meta.api.objects.media.InputMedia
import org.telegram.telegrambots.meta.api.objects.reactions.ReactionTypeEmoji
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup
import org.telegram.telegrambots.meta.api.objects.message.Message
import org.telegram.telegrambots.meta.api.objects.polls.input.InputPollOption
import org.telegram.telegrambots.meta.api.objects.richtext.InputRichMessage
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException
import org.telegram.telegrambots.meta.generics.TelegramClient

// the raw Bot API calls shared by TelegramOutputSender's send policy and TelegramSendFallbacks' rejection
// handling. nothing here decides what to try or what to do on failure.

internal suspend fun sendTextMessage(
    client: TelegramClient,
    target: Destination,
    text: String,
    parseMode: String?,
    replyParameters: ReplyParameters?,
    replyMarkup: InlineKeyboardMarkup? = null,
    // when set, only that one person sees the message, as with telegram's ephemeral messages
    ephemeral: EphemeralMessageParameters? = null,
) {
    client.api {
        executeAsync(
            SendMessage.builder()
                .chatId(target.chat.id)
                .messageThreadId(target.threadId)
                .text(text)
                .parseMode(parseMode)
                .replyParameters(replyParameters)
                .replyMarkup(replyMarkup)
                .ephemeralMessageParameters(ephemeral)
                .build(),
        )
    }
}

/**
 * A bot message a callback may edit: an ordinary one by id, or an ephemeral one by its recipient and its own
 * id, since ephemeral messages have no message id and their own edit methods.
 */
internal sealed interface EditableMessage {

    data class Regular(val messageId: Int) : EditableMessage

    data class Ephemeral(val receiverUserId: Long, val ephemeralMessageId: Int) : EditableMessage
}

internal suspend fun editTextMessage(
    client: TelegramClient,
    chatId: Long,
    message: EditableMessage,
    text: String,
    replyMarkup: InlineKeyboardMarkup?,
    parseMode: String? = null,
) {
    when (message) {
        is EditableMessage.Regular -> editTextMessage(client, chatId, message.messageId, text, replyMarkup, parseMode)
        is EditableMessage.Ephemeral ->
            client.api {
                executeAsync(
                    EditEphemeralMessageText.builder()
                        .chatId(chatId)
                        .receiverUserId(message.receiverUserId)
                        .ephemeralMessageId(message.ephemeralMessageId)
                        .text(text)
                        .parseMode(parseMode)
                        .replyMarkup(replyMarkup)
                        .build(),
                )
            }
    }
}

// a null [replyMarkup] removes the buttons rather than keeping them, which is what ends a live status bubble.
// the edited message, as telegram answers for one the bot sent itself
internal suspend fun editTextMessage(
    client: TelegramClient,
    chatId: Long,
    messageId: Int,
    text: String,
    replyMarkup: InlineKeyboardMarkup?,
    parseMode: String? = null,
): Message? =
    client.api {
        executeAsync(
            EditMessageText.builder()
                .chatId(chatId)
                .messageId(messageId)
                .text(text)
                .parseMode(parseMode)
                .replyMarkup(replyMarkup)
                .build(),
        )
    } as? Message

// the live status bubble: silent because it is not news, and returned whole: its id serves every later edit
// and its removal, and its entities say whether the custom emoji in it went through.
internal suspend fun sendStatusMessage(
    client: TelegramClient,
    target: Destination,
    text: String,
    parseMode: String?,
    replyParameters: ReplyParameters?,
    replyMarkup: InlineKeyboardMarkup?,
): Message =
    client.api {
        executeAsync(
            SendMessage.builder()
                .chatId(target.chat.id)
                .messageThreadId(target.threadId)
                .text(text)
                .parseMode(parseMode)
                .replyParameters(replyParameters)
                .replyMarkup(replyMarkup)
                .disableNotification(true)
                .build(),
        )
    }

internal suspend fun deleteChatMessage(client: TelegramClient, chatId: Long, messageId: Int) {
    client.api {
        executeAsync(
            DeleteMessage.builder()
                .chatId(chatId)
                .messageId(messageId)
                .build(),
        )
    }
}

/** Sets the bot's one reaction on a message, or removes it when [emoji] is `null`. */
internal suspend fun setMessageReaction(client: TelegramClient, chatId: Long, messageId: Int, emoji: String?) {
    client.api {
        executeAsync(
            SetMessageReaction.builder()
                .chatId(chatId)
                .messageId(messageId)
                .reactionTypes(listOfNotNull(emoji?.let { ReactionTypeEmoji.builder().emoji(it).build() }))
                .build(),
        )
    }
}

/**
 * A message only the person who pressed a button sees, sent as the ephemeral reply to that press: no chat, no
 * receiver and no admin right needed, in any chat but a channel's direct messages, within the 15 seconds
 * telegram gives a press. It answers with a bare success, no message, and the press still needs its own answer.
 */
internal suspend fun sendCallbackReply(
    client: TelegramClient,
    callbackQueryId: String,
    text: String,
    parseMode: String?,
    replyMarkup: InlineKeyboardMarkup? = null,
) {
    val reply =
        SendMessage.builder()
            .text(text)
            .parseMode(parseMode)
            .replyMarkup(replyMarkup)
            .ephemeralMessageParameters(EphemeralMessageParameters.builder().callbackQueryId(callbackQueryId).build())
            .build()

    runCatching { client.api { executeWithResultAsync(reply) } }
        .onFailure { error ->
            error.rethrowIfCancellation()
            if (!error.isCallbackReplyAnsweredWithMessage()) throw error
        }
}

// telegram answers a callback-only reply with the message it sent, while TelegramBots 10.4.0 expects a bare
// true and refuses anything else. it reads ok=true before refusing, so the reply did go out.
private fun Throwable.isCallbackReplyAnsweredWithMessage(): Boolean =
    this is TelegramApiRequestException && message == CALLBACK_REPLY_WANTED_TRUE

private const val CALLBACK_REPLY_WANTED_TRUE = "Unable to deserialize response: expected true"

internal suspend fun answerCallbackQuery(
    client: TelegramClient,
    callbackQueryId: String,
    text: String? = null,
    showAlert: Boolean = false,
) {
    client.api {
        executeAsync(
            AnswerCallbackQuery.builder()
                .callbackQueryId(callbackQueryId)
                .text(text)
                .showAlert(showAlert)
                .build(),
        )
    }
}

internal suspend fun sendDocumentFile(
    client: TelegramClient,
    target: Destination,
    bytes: ByteArray,
    filename: String,
    caption: String?,
    parseMode: String?,
    replyParameters: ReplyParameters?,
    replyMarkup: InlineKeyboardMarkup? = null,
) {
    client.send(
        SendDocument.builder()
            .chatId(target.chat.id)
            .messageThreadId(target.threadId)
            .document(bytes.asInputFile(filename))
            .caption(caption)
            .parseMode(parseMode)
            .replyParameters(replyParameters)
            .replyMarkup(replyMarkup)
            .build(),
    )
}

internal suspend fun sendAnimationFile(
    client: TelegramClient,
    target: Destination,
    animation: InputFile,
    caption: String?,
    parseMode: String?,
    replyParameters: ReplyParameters?,
    spoiler: Boolean,
    replyMarkup: InlineKeyboardMarkup? = null,
) {
    client.send(
        SendAnimation.builder()
            .chatId(target.chat.id)
            .messageThreadId(target.threadId)
            .animation(animation)
            .hasSpoiler(spoiler)
            .caption(caption)
            .parseMode(parseMode)
            .replyParameters(replyParameters)
            .replyMarkup(replyMarkup)
            .build(),
    )
}

// stickers are always resent by file_id, and the Bot API takes no caption on one.
internal suspend fun sendStickerFile(
    client: TelegramClient,
    target: Destination,
    fileId: String,
    replyParameters: ReplyParameters?,
) {
    client.send(
        SendSticker.builder()
            .chatId(target.chat.id)
            .messageThreadId(target.threadId)
            .sticker(InputFile(fileId))
            .replyParameters(replyParameters)
            .build(),
    )
}

internal suspend fun sendMediaGroup(
    client: TelegramClient,
    target: Destination,
    media: List<InputMedia>,
    replyParameters: ReplyParameters?,
) {
    client.api {
        executeAsync(
            SendMediaGroup.builder()
                .chatId(target.chat.id)
                .messageThreadId(target.threadId)
                .medias(media)
                .replyParameters(replyParameters)
                .build(),
        )
    }
}

internal fun richMessageRequest(
    target: Destination,
    markdown: String,
    replyParameters: ReplyParameters?,
): SendRichMessage =
    SendRichMessage.builder()
        .chatId(target.chat.id)
        .messageThreadId(target.threadId)
        .richMessage(InputRichMessage.builder().markdown(markdown).build())
        .replyParameters(replyParameters)
        .build()

internal suspend fun sendQuiz(
    client: TelegramClient,
    target: Destination,
    replyParameters: ReplyParameters?,
    quiz: BotOutput.Quiz,
    onPollSent: (suspend (String) -> Unit)?,
) {
    // a poll has no fallback shape: a refusal is the item's own failure
    client.api<Message> {
        executeAsync(
            SendPoll.builder()
                .chatId(target.chat.id)
                .messageThreadId(target.threadId)
                .question(quiz.question)
                .options(quiz.options.map(::InputPollOption))
                .type("quiz")
                .correctOptionIds(listOf(quiz.correctOptionIndex))
                .explanation(quiz.explanation)
                .isAnonymous(quiz.isAnonymous)
                .replyParameters(replyParameters)
                .build(),
        )
    }.reportPoll(onPollSent)
}

internal suspend fun sendPoll(
    client: TelegramClient,
    target: Destination,
    replyParameters: ReplyParameters?,
    poll: BotOutput.Poll,
    onPollSent: (suspend (String) -> Unit)?,
) {
    client.api<Message> {
        executeAsync(
            SendPoll.builder()
                .chatId(target.chat.id)
                .messageThreadId(target.threadId)
                .question(poll.question)
                .options(poll.options.map(::InputPollOption))
                .type("regular")
                .isAnonymous(poll.isAnonymous)
                .allowMultipleAnswers(poll.allowsMultipleAnswers)
                .replyParameters(replyParameters)
                .build(),
        )
    }.reportPoll(onPollSent)
}

// only a send that really produced a poll has its id; a fallback to text leaves nothing to match answers
// against.
private suspend fun Message.reportPoll(onPollSent: (suspend (String) -> Unit)?) {
    val id = poll?.id ?: return
    onPollSent?.invoke(id)
}

// a fresh stream per attempt: the previous attempt may have consumed the old one.
internal fun ByteArray.asInputFile(filename: String): InputFile =
    InputFile(ByteArrayInputStream(this), filename)
