package com.helltar.vusan.telegram.callback

import com.helltar.vusan.common.collapseWhitespaceAndCap
import com.helltar.vusan.common.limitTo
import com.helltar.vusan.common.rethrowIfCancellation
import com.helltar.vusan.i18n.Messages
import com.helltar.vusan.request.ChatRef
import com.helltar.vusan.request.UserRef
import com.helltar.vusan.tasks.Recurrence
import com.helltar.vusan.tasks.ScheduledTask
import com.helltar.vusan.tasks.TasksRepository
import com.helltar.vusan.telegram.delivery.answerCallbackQuery
import io.github.oshai.kotlinlogging.KotlinLogging
import java.time.format.DateTimeFormatter
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow
import org.telegram.telegrambots.meta.generics.TelegramClient

/**
 * The button under what a scheduled task posted in a group, naming whose task it is. Its owner and the task
 * travel in the button itself, so it still answers after the task is gone.
 */
internal fun taskTagKeyboard(ownerId: Long, taskId: Long, ownerName: String): InlineKeyboardMarkup =
    InlineKeyboardMarkup.builder()
        .keyboardRow(
            InlineKeyboardRow(
                InlineKeyboardButton.builder()
                    .text("⏰ ${ownerName.collapseWhitespaceAndCap(MAX_OWNER_NAME_CHARS) ?: "#$ownerId"}")
                    .callbackData(TaskTag(ownerId, taskId).serialize())
                    .build(),
            ),
        )
        .build()

/**
 * Answers a press on [taskTagKeyboard]: anyone but the owner is told, in an alert only they see, whose task it
 * is and when it runs; the owner gets their task menu for this chat, to pause or delete it from there.
 */
internal class TaskTagHandler(
    private val client: TelegramClient,
    private val tasks: TasksRepository,
    private val taskMenu: TaskMenuHandler,
) {

    fun handles(callbackData: String?): Boolean =
        callbackData?.startsWith(TaskTag.PREFIX) == true

    suspend fun handleCallback(callbackQueryId: String, callbackData: String, userId: Long, chatId: Long, messages: Messages) {
        val tag = TaskTag.parse(callbackData) ?: return answerCallbackQuery(client, callbackQueryId)

        val task =
            tasks.findForUser(UserRef(tag.ownerId), tag.taskId, ChatRef(chatId))
                ?: return answerCallbackQuery(client, callbackQueryId, messages.taskTagGoneAlert, showAlert = true)

        // the menu is an ephemeral reply, which an older client may not show: the alert still says it all
        if (userId == tag.ownerId && showOwnMenu(callbackQueryId, userId, chatId, messages)) return

        answerCallbackQuery(client, callbackQueryId, taskTagAlertText(task, messages), showAlert = true)
    }

    // the press is answered either way, but only a menu that was shown takes the alert's place
    private suspend fun showOwnMenu(callbackQueryId: String, userId: Long, chatId: Long, messages: Messages): Boolean {
        val shown =
            runCatching { taskMenu.sendMenuAsCallbackReply(callbackQueryId, userId, chatId, messages) }
                .onFailure { error ->
                    error.rethrowIfCancellation()
                    log.warn { "no task menu for the owner's press on a task tag: chat=[$chatId] user=[$userId]: ${error.message}" }
                }
                .isSuccess

        if (shown) answerCallbackQuery(client, callbackQueryId)

        return shown
    }

    private companion object {
        val log = KotlinLogging.logger {}
    }
}

private const val MAX_OWNER_NAME_CHARS = 40

// telegram takes an alert of at most 200 characters. the parts of any length are capped so that the whole fits
// in every language, and the next run, which comes last, is never what gets cut.
private const val MAX_ALERT_CHARS = 200
private const val MAX_RECURRENCE_CHARS = 48

private val ALERT_FIRE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

// plain text: an alert renders no markup
internal fun taskTagAlertText(task: ScheduledTask, messages: Messages): String {
    val owner =
        task.creatorUsername?.let { "@$it" }
            ?: task.creatorDisplayName?.collapseWhitespaceAndCap(MAX_OWNER_NAME_CHARS)
            ?: task.scope.user.id.toString()

    val recurrence =
        when (val recurrence = task.recurrence) {
            Recurrence.Once -> messages.taskRecurrenceOnce
            is Recurrence.Every -> messages.taskRecurrenceEvery(recurrence.interval.toString())
            is Recurrence.Cron -> messages.taskRecurrenceCron(recurrence.expression)
        }

    val nextFire =
        "${ALERT_FIRE.format(task.nextFireAt.atZone(task.timezone))} · ${task.timezone.id}".takeUnless { task.paused }

    return messages.taskTagAlert(task.id, owner.limitTo(MAX_OWNER_NAME_CHARS), recurrence.limitTo(MAX_RECURRENCE_CHARS), nextFire)
        .limitTo(MAX_ALERT_CHARS)
}

private data class TaskTag(val ownerId: Long, val taskId: Long) {

    fun serialize(): String = "$PREFIX$ownerId:$taskId"

    companion object {
        const val PREFIX = "tasktag:"

        fun parse(raw: String): TaskTag? {
            val parts = raw.removePrefix(PREFIX).split(':').takeIf { raw.startsWith(PREFIX) && it.size == 2 } ?: return null
            val ownerId = parts[0].toLongOrNull()?.takeIf { it > 0L } ?: return null
            val taskId = parts[1].toLongOrNull()?.takeIf { it > 0L } ?: return null

            return TaskTag(ownerId, taskId)
        }
    }
}
