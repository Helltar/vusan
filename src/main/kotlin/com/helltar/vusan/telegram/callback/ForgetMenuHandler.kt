package com.helltar.vusan.telegram.callback

import com.helltar.vusan.agent.ChatErasure
import com.helltar.vusan.agent.grouplog.RecordedChat
import com.helltar.vusan.common.rethrowIfCancellation
import com.helltar.vusan.i18n.Messages
import com.helltar.vusan.request.Platform
import com.helltar.vusan.telegram.api
import com.helltar.vusan.telegram.delivery.ChatTarget
import com.helltar.vusan.telegram.delivery.answerCallbackQuery
import com.helltar.vusan.telegram.delivery.editTextMessage
import com.helltar.vusan.telegram.delivery.sendTextMessage
import com.helltar.vusan.telegram.telegramChat
import com.helltar.vusan.telegram.telegramChatId
import io.github.oshai.kotlinlogging.KotlinLogging
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.telegram.telegrambots.meta.api.methods.groupadministration.GetChat
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow
import org.telegram.telegrambots.meta.generics.TelegramClient

/**
 * `/forget`: the owner picks a group from those with a record, then how much of it goes, then confirms. One
 * message edited along the way, the state carried in each button's data, so a restart loses nothing and a
 * stale button only names a chat that may have nothing left.
 *
 * Who may press is the router's to check: the owner, in their private chat.
 */
internal class ForgetMenuHandler(
    private val client: TelegramClient,
    private val erasure: ChatErasure,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {

    fun handles(callbackData: String?): Boolean = callbackData?.startsWith(PREFIX) == true

    suspend fun sendMenu(chatId: Long, messages: Messages) {
        val chats = telegramChats()

        if (chats.isEmpty()) {
            sendTextMessage(client, ChatTarget(chatId), messages.forgetMenuEmpty, parseMode = null, replyParameters = null)
            return
        }

        val rows =
            chats.map { recorded ->
                val id = recorded.chat.telegramChatId

                button("${titleOf(id)} · ${recorded.messages}", "$PREFIX$PICK$id")
            }.plusElement(button(messages.forgetCancelButton, "$PREFIX$CANCEL")) // a row is a list itself, which `+` would splice in

        sendTextMessage(client, ChatTarget(chatId), messages.forgetMenuTitle, parseMode = null, replyParameters = null, keyboard(rows))
    }

    suspend fun handleCallback(callbackQueryId: String, callbackData: String, chatId: Long, messageId: Int, messages: Messages) {
        val action = callbackData.removePrefix(PREFIX)

        val understood =
            runCatching { act(action, chatId, messageId, messages) }
                .getOrElse { error ->
                    error.rethrowIfCancellation()
                    log.warn(error) { "forget menu press failed: action=[$action]" }
                    false
                }

        // every press is answered exactly once, or telegram keeps the button spinning
        if (understood) {
            answerCallbackQuery(client, callbackQueryId)
        } else {
            answerCallbackQuery(client, callbackQueryId, messages.forgetUnavailableAlert, showAlert = true)
        }
    }

    // false for a press this menu cannot read, which the presser is told about
    private suspend fun act(action: String, chatId: Long, messageId: Int, messages: Messages): Boolean {
        if (action == CANCEL) {
            editTextMessage(client, chatId, messageId, messages.forgetCancelledReply, replyMarkup = null)
            return true
        }

        val (step, target) = action.split(':', limit = 2).takeIf { it.size == 2 }?.let { it[0] + ":" to it[1] } ?: return false
        val group = target.toLongOrNull() ?: return false
        val title = titleOf(group)

        when (step) {
            PICK -> {
                val recorded = telegramChats().firstOrNull { it.chat.telegramChatId == group } ?: return false
                val summary = messages.forgetChatSummary(title, recorded.messages, recorded.firstAt?.day(), recorded.lastAt?.day(), recorded.diaryDays)

                val rows =
                    listOf(
                        button(messages.forgetLogButton, "$PREFIX$LOG$group"),
                        button(messages.forgetEverythingButton, "$PREFIX$EVERYTHING$group"),
                        button(messages.forgetCancelButton, "$PREFIX$CANCEL"),
                    )

                editTextMessage(client, chatId, messageId, summary, keyboard(rows))
            }

            LOG, EVERYTHING -> {
                val confirm = if (step == LOG) CONFIRM_LOG else CONFIRM_EVERYTHING

                val rows = listOf(button(messages.forgetConfirmButton, "$PREFIX$confirm$group"), button(messages.forgetCancelButton, "$PREFIX$CANCEL"))

                editTextMessage(client, chatId, messageId, messages.forgetConfirmation(title, everything = step == EVERYTHING), keyboard(rows))
            }

            CONFIRM_LOG, CONFIRM_EVERYTHING -> {
                val scope = if (step == CONFIRM_LOG) ChatErasure.Scope.LOG_AND_DIARY else ChatErasure.Scope.EVERYTHING
                val erased = erasure.erase(telegramChat(group), scope)

                log.info { "owner erased chat=[$group] scope=[$scope] messages=[${erased.messages}] diary=[${erased.diaryEntries}]" }
                editTextMessage(client, chatId, messageId, messages.forgetDone(title, erased), replyMarkup = null)
            }

            else -> return false
        }

        return true
    }

    private suspend fun telegramChats(): List<RecordedChat> =
        erasure.recordedChats()
            .filter { it.chat.platform == Platform.TELEGRAM }
            .sortedByDescending { it.lastAt ?: Instant.EPOCH }

    // a group the bot was removed from has no title to read, and is named by its id
    private suspend fun titleOf(chatId: Long): String =
        runCatching { client.api { executeAsync(GetChat.builder().chatId(chatId).build()) }.title }
            .onFailure { it.rethrowIfCancellation() }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: chatId.toString()

    private fun Instant.day(): String = LocalDate.ofInstant(this, zone).toString()

    private fun button(text: String, data: String): InlineKeyboardRow =
        InlineKeyboardRow(InlineKeyboardButton.builder().text(text.take(MAX_BUTTON_CHARS)).callbackData(data).build())

    private fun keyboard(rows: List<InlineKeyboardRow>): InlineKeyboardMarkup = InlineKeyboardMarkup.builder().keyboard(rows).build()

    private companion object {
        const val PREFIX = "forget:"
        const val CANCEL = "cancel"
        const val PICK = "pick:"
        const val LOG = "log:"
        const val EVERYTHING = "all:"
        const val CONFIRM_LOG = "yes-log:"
        const val CONFIRM_EVERYTHING = "yes-all:"

        const val MAX_BUTTON_CHARS = 60

        val log = KotlinLogging.logger {}
    }
}
