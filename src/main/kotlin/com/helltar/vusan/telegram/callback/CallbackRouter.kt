package com.helltar.vusan.telegram.callback

import com.helltar.vusan.i18n.Messages
import com.helltar.vusan.telegram.AgentTurns
import com.helltar.vusan.telegram.delivery.answerCallbackQuery
import com.helltar.vusan.request.AccessPolicy
import com.helltar.vusan.request.ChatRef
import com.helltar.vusan.request.UserRef
import com.helltar.vusan.telegram.delivery.EditableMessage
import io.github.oshai.kotlinlogging.KotlinLogging
import org.telegram.telegrambots.meta.api.objects.CallbackQuery
import org.telegram.telegrambots.meta.api.objects.message.Message
import org.telegram.telegrambots.meta.generics.TelegramClient

/**
 * Where a pressed button goes. Every flow first checks that the query carries a message, the presser is
 * allowed, and the button is one this build knows; then a task-menu action or a stop is answered on the spot,
 * while an inline choice becomes the user's next agent turn.
 */
internal class CallbackRouter(
    private val client: TelegramClient,
    private val taskMenu: TaskMenuHandler,
    private val inlineChoices: InlineChoiceHandler,
    private val turnStop: TurnStopHandler,
    private val ownViews: OwnViewHandler,
    private val turns: AgentTurns,
    private val accessPolicy: AccessPolicy,
    private val forgetMenu: ForgetMenuHandler? = null,
    private val taskTags: TaskTagHandler? = null,
) {

    suspend fun route(callback: CallbackQuery) {
        when {
            taskMenu.handles(callback.data) -> routeTaskMenu(callback)
            inlineChoices.handles(callback.data) -> routeInlineChoice(callback)
            turnStop.handles(callback.data) -> routeTurnStop(callback)
            ownViews.handles(callback.data) -> routeOwnView(callback)
            forgetMenu?.handles(callback.data) == true -> routeForget(forgetMenu, callback)
            taskTags?.handles(callback.data) == true -> routeTaskTag(taskTags, callback)
            // callback data from a scheme this build no longer knows. telegram keeps the button spinning
            // until the query is answered, so answer anyway.
            else -> answerUnrecognized(callback)
        }
    }

    private suspend fun routeTaskMenu(callback: CallbackQuery) {
        val messages = Messages.forCode(callback.from?.languageCode)
        val message =
            callback.message ?: run {
                taskMenu.answerUnavailable(callback.id, messages)
                return
            }

        val chatId = message.chatId
        val userId = callback.from.id

        if (!isAllowed(chatId, userId)) {
            log.warn { "denied callback (${accessPolicy.denialReason(ChatRef(chatId), userId?.let(::UserRef))}): chat=$chatId user=$userId" }
            taskMenu.answerUnavailable(callback.id, messages)
            return
        }

        // a menu shown to one person has only an ephemeral id and is edited as such
        val editable =
            (message as? Message)?.ephemeralMessageId
                ?.let { EditableMessage.Ephemeral(receiverUserId = message.receiverUser?.id ?: userId, ephemeralMessageId = it) }
                ?: EditableMessage.Regular(message.messageId)

        taskMenu.handleCallback(
            callbackQueryId = callback.id,
            callbackData = callback.data,
            userId = userId,
            chatId = chatId,
            message = editable,
            chatIsPrivate = message.chat.isUserChat,
            messages = messages,
        )
    }

    private suspend fun routeInlineChoice(callback: CallbackQuery) {
        val user = callback.from
        val messages = Messages.forCode(user?.languageCode)
        val message =
            callback.message as? Message ?: run {
                inlineChoices.answerUnavailable(callback.id, messages)
                return
            }

        val chatId = message.chatId
        val userId = user.id

        if (!isAllowed(chatId, userId)) {
            log.warn {
                "denied inline choice callback (${accessPolicy.denialReason(ChatRef(chatId), userId?.let(::UserRef))}): " +
                        "chat=$chatId user=$userId"
            }

            inlineChoices.answerUnavailable(callback.id, messages)
            return
        }

        val selection =
            inlineChoices.handleCallback(
                callbackQueryId = callback.id,
                callbackData = callback.data,
                userId = userId,
                chatId = chatId,
                messageId = message.messageId,
                question = message.text,
                keyboard = message.replyMarkup,
                messages = messages,
            ) ?: return

        turns.dispatchSelection(message, user, selection, messages)
    }

    private suspend fun routeTurnStop(callback: CallbackQuery) {
        val messages = Messages.forCode(callback.from?.languageCode)
        val message = callback.message ?: return answerUnrecognized(callback)

        val chatId = message.chatId
        val userId = callback.from.id

        if (!isAllowed(chatId, userId)) {
            log.warn { "denied stop callback (${accessPolicy.denialReason(ChatRef(chatId), userId?.let(::UserRef))}): chat=$chatId user=$userId" }
            answerCallbackQuery(client, callback.id, messages.turnStopNotOwnerAlert, showAlert = true)
            return
        }

        turnStop.handleCallback(
            callbackQueryId = callback.id,
            callbackData = callback.data,
            userId = userId,
            chatId = chatId,
            messages = messages,
        )
    }

    // whoever presses sees their own, so the button belongs to nobody; the allowlist still decides who may
    private suspend fun routeOwnView(callback: CallbackQuery) {
        val messages = Messages.forCode(callback.from?.languageCode)
        val message = callback.message ?: return answerUnrecognized(callback)

        val chatId = message.chatId
        val user = callback.from

        if (!isAllowed(chatId, user.id)) {
            log.warn { "denied own-view callback (${accessPolicy.denialReason(ChatRef(chatId), UserRef(user.id))}): chat=[$chatId] user=[${user.id}]" }
            answerCallbackQuery(client, callback.id, messages.ownViewFailedAlert, showAlert = true)
            return
        }

        ownViews.handleCallback(callback.id, callback.data, user, chatId, messages)
    }

    // the owner's alone, pressed in their private chat; anyone else's press is answered with nothing
    private suspend fun routeForget(menu: ForgetMenuHandler, callback: CallbackQuery) {
        val message = callback.message ?: return answerUnrecognized(callback)
        val user = callback.from

        if (!message.chat.isUserChat || !accessPolicy.isOwner(UserRef(user.id))) {
            log.warn { "denied forget callback: chat=[${message.chatId}] user=[${user.id}]" }
            answerCallbackQuery(client, callback.id)
            return
        }

        menu.handleCallback(callback.id, callback.data, message.chatId, message.messageId, Messages.forCode(user.languageCode))
    }

    // anyone in the chat may ask whose task a post is; the allowlist still decides who may
    private suspend fun routeTaskTag(handler: TaskTagHandler, callback: CallbackQuery) {
        val messages = Messages.forCode(callback.from?.languageCode)
        val message = callback.message ?: return answerUnrecognized(callback)

        val chatId = message.chatId
        val userId = callback.from.id

        if (!isAllowed(chatId, userId)) {
            log.warn { "denied task tag callback (${accessPolicy.denialReason(ChatRef(chatId), UserRef(userId))}): chat=[$chatId] user=[$userId]" }
            answerCallbackQuery(client, callback.id)
            return
        }

        handler.handleCallback(callback.id, callback.data, userId, chatId, messages)
    }

    private suspend fun answerUnrecognized(callback: CallbackQuery) {
        log.warn { "unrecognized callback data=[${callback.data}] user=${callback.from?.id}" }
        answerCallbackQuery(client, callback.id)
    }

    private fun isAllowed(chatId: Long, userId: Long?): Boolean =
        accessPolicy.allows(ChatRef(chatId), userId?.let(::UserRef))

    private companion object {
        val log = KotlinLogging.logger {}
    }
}
