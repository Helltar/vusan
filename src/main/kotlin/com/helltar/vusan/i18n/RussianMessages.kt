package com.helltar.vusan.i18n

import com.helltar.vusan.grouplog.ChatErasure
import com.helltar.vusan.tools.ToolActivity
import com.helltar.vusan.common.escapeHtml
import kotlin.time.Duration

internal object RussianMessages : Messages {

    override val startReply = "Привет. Просто скажи, что тебе нужно"

    override val busyReply = "Подожди, я ещё с твоим предыдущим"

    override val fallbackErrorReply = "Что-то сломалось, попробуй ещё раз"

    override val overloadedReply = "Сейчас слишком много запросов, дай минуту и попробуй снова"
    override val signInRequiredReply = "Мой вход в AI-сервис слетел, нужен повторный вход"

    override val contentPolicyReply = "Это не пропустило, сформулируй иначе"

    override val answerCutShortNotice = "⚠️ Случился сбой, прежде чем всё было готово, так что ответ может быть неполным."

    override val formattingAsFileNotice = "Телеграм не показал форматирование, поэтому полный ответ файлом"

    override val privateBlockedNotice =
        "Хочу написать тебе в личные, а не получается. Открой мой чат, нажми /start и спроси снова"

    override val conversationClearedReply =
        "История нашей переписки в этом чате очищена. Другие чаты, память и запланированные задачи на месте"

    override val turnStoppedNotice = "Останавливаю. Что уже отправлено, остаётся, история и файлы не тронуты"

    override val turnInterruptedNotice = "Перезапускаюсь, поэтому это остаётся незаконченным. Спроси ещё раз через минуту"

    override val nothingToStopReply = "Сейчас ничего не делаю, нечего останавливать"

    override val turnStopButton = "Стоп"

    override val turnStopNotOwnerAlert = "Это запрос другого пользователя."

    override val voiceEmptyReply = "В этом голосовом ничего не слышно, попробуй ещё раз или напиши текстом"

    override val voiceTranscriptionFailedReply = "Не разобрать это голосовое, напиши текстом"
    override val voiceUnsupportedReply = "Голосовые здесь не слушаю, напиши текстом"

    override val inlineChoiceNotOwnerAlert = "Этот выбор был предназначен другому пользователю."

    override val inlineChoiceUnavailableAlert = "Этот выбор уже недоступен."

    override val inlineChoiceErrorAlert = "Не удалось применить выбор — попробуй ещё раз."

    override val taskMenuNotOwnerAlert = "Это меню задач принадлежит другому пользователю."

    override val taskMenuUnavailableAlert = "Эта задача уже недоступна."

    override val taskMenuPastOnceAlert = "Время этой одноразовой задачи уже прошло, поэтому её нельзя возобновить."

    override val taskMenuErrorAlert = "Не удалось обновить задачу — попробуй ещё раз."

    override val taskTagCarrier = "Запланированная задача"

    override val taskTagGoneAlert = "Этой задачи уже нет."

    override val taskMenuRefreshButton = "Обновить"

    override val taskMenuBackButton = "Назад"

    override val taskMenuDeleteButton = "Удалить"

    override val tasksCommandDescription = "Управлять запланированными задачами"
    override val clearCommandDescription = "Очистить историю переписки"
    override val stopCommandDescription = "Остановить то, что я сейчас делаю"
    override val sandboxCommandDescription = "Показать мою песочницу и сайт"

    override val sandboxNoneReply = "У тебя ещё нет песочницы. Она появится, как только я впервые что-то для тебя запущу или соберу"

    override val sandboxNotPersonalReply =
        "Песочница принадлежит одному человеку, а это пришло с аккаунта, с которого пишут многие. Напиши со своего"

    override val sandboxUnavailableReply = "Песочница сейчас не отвечает. Попробуй немного позже"

    override val sandboxTitle = "Твоя песочница"

    override val ownViewPrompt = "Здесь я не могу ответить только тебе, так что нажми кнопку: увидишь это только ты."

    override val ownTasksButton = "Мои задачи"

    override val ownSandboxButton = "Моя песочница"

    override val ownViewFailedAlert = "Не получилось показать — попробуй ещё раз."

    override val forgetCommandDescription = "Забыть группу"
    override val forgetMenuTitle = "Какую группу забыть?"
    override val forgetMenuEmpty = "У меня нет записей ни об одной группе."
    override val forgetLogButton = "Лог и дневник"
    override val forgetEverythingButton = "Всё о группе"
    override val forgetConfirmButton = "Да, забыть"
    override val forgetCancelButton = "Отмена"
    override val forgetCancelledReply = "Ничего не забыто."
    override val forgetUnavailableAlert = "Это меню устарело — отправь /forget ещё раз."

    override val ephemeralChatReply = "Это видим только мы с тобой, а отвечаю я всем. Напиши мне обычным сообщением"

    override val taskRecurrenceOnce = "один раз"

    override fun forgetChatSummary(title: String, messages: Long, from: String?, to: String?, diaryDays: Long): String =
        buildString {
            append("«$title»: сообщений — $messages")
            if (from != null && to != null) append(", с $from по $to")
            append(", дневник — дней: $diaryDays.\n\n")
            append("Лог и дневник: все сообщения, поиск по ним, прочитанное из их файлов и дневник.\n")
            append("Всё: ещё и то, что я помню о группе, и разговоры каждого со мной в ней.\n\n")
            append("Запланированные задачи остаются в обоих случаях.")
        }

    override fun forgetConfirmation(title: String, everything: Boolean): String =
        if (everything) "Забыть всё о «$title»? Это не отменить." else "Забыть лог и дневник «$title»? Это не отменить."

    override fun forgetDone(title: String, erased: ChatErasure.Erased): String =
        buildString {
            append("Стёрто для «$title»: сообщений — ${erased.messages}, записей дневника — ${erased.diaryEntries}")
            if (erased.memories > 0 || erased.conversationMessages > 0) {
                append(", воспоминаний — ${erased.memories}, сообщений в разговорах — ${erased.conversationMessages} (людей: ${erased.people})")
            }
            append(".\n\n")
            append("Копии базы, сделанные раньше, всё ещё это содержат, а то, что уже ушло к модели, осталось у её провайдера.")
        }

    override fun voiceTooLongReply(durationSeconds: Long, maxSeconds: Long): String =
        "Это голосовое на ${durationSeconds}с, а я слушаю до ${maxSeconds}с. Пришли короче или напиши текстом"

    override fun subscriptionLimitReply(untilReset: Duration?): String =
        untilReset
            ?.let { "Лимит исчерпан, обновится примерно через ${waitLabel(it)}, тогда попробуй снова" }
            ?: "Лимит исчерпан, скоро обновится, попробуй позже"

    private fun waitLabel(untilReset: Duration): String =
        untilReset.toComponents { days, hours, minutes, _, _ ->
            when {
                days > 0 -> "$days дн $hours ч"
                hours > 0 -> "$hours ч $minutes мин"
                minutes > 0 -> "$minutes мин"
                else -> "минутку"
            }
        }

    override fun inlineChoiceSelected(option: String) = "✅ Выбрано: $option"

    override fun taskMenuTitle(currentChatOnly: Boolean): String =
        if (currentChatOnly)
            "<b>🗓️ Твои запланированные задачи в этом чате</b>"
        else
            "<b>🗓️ Твои запланированные задачи</b>"

    override fun taskMenuCapacity(currentChatOnly: Boolean, listed: Int, total: Int, limit: Int): String =
        if (currentChatOnly)
            "<i>В этом чате: $listed\nВо всех чатах: $total · лимит: $limit</i>"
        else
            "<i>Задач: $total · лимит: $limit</i>"

    override fun taskMenuEmpty(currentChatOnly: Boolean): String =
        if (currentChatOnly)
            "У тебя нет запланированных задач в этом чате."
        else
            "У тебя нет запланированных задач."

    override fun taskMenuHiddenNotice(hidden: Int) =
        "<i>Ещё $hidden сюда не поместилось — просто спроси о них своими словами.</i>"

    override fun sandboxState(running: Boolean, commandsRunning: Int): String =
        when {
            !running -> "💤 Остановлена, следующая команда её запустит"
            commandsRunning > 0 -> "🟢 Работает · команд выполняется: $commandsRunning"
            else -> "🟢 Работает"
        }

    override fun sandboxFilesKept(until: String, daysLeft: Long): String =
        "📦 Файлы хранятся до $until (осталось дней: $daysLeft)"

    override fun sandboxFilesReleased(on: String): String =
        "📦 Файлы удалены $on, потому что песочницей не пользовались. Следующая команда начнёт с пустой"

    override fun sandboxSnapshots(count: Int, limit: Int?): String =
        "📸 Снимков: $count" + limit?.let { " из $it" }.orEmpty()

    override fun sandboxSite(url: String, files: Int, size: String, until: String, daysLeft: Long): String =
        "🌐 Сайт: $url\n↳ Файлов: $files · $size · онлайн до $until (осталось дней: $daysLeft)"

    override fun taskRecurrenceEvery(interval: String) = "каждые $interval"

    override fun taskRecurrenceCron(expression: String) = "cron · $expression"

    override fun taskMenuItem(
        id: Long,
        label: String,
        nextFire: String,
        recurrence: String,
        paused: Boolean,
        deliversElsewhere: TaskDeliveryElsewhere?,
        onlyOnNews: Boolean,
    ): String =
        buildString {
            append("<b>#$id · $label</b>\n")
            append("🕒 $nextFire\n")
            append("🔁 $recurrence\n")
            if (onlyOnNews) append("🔎 Пишет, только когда есть новое\n")

            when (deliversElsewhere) {
                TaskDeliveryElsewhere.PRIVATE_CHAT -> append("✉️ В личные\n")
                TaskDeliveryElsewhere.GROUP -> append("👥 В группу\n")
                null -> Unit
            }

            append(if (paused) "⏸️ На паузе" else "🟢 Активна")
        }

    override fun taskMenuPauseButton(id: Long) = "Пауза #$id"

    override fun taskMenuResumeButton(id: Long) = "Возобновить #$id"

    override fun taskMenuCancelButton(id: Long) = "Отменить #$id"

    override fun taskMenuDeleteConfirmation(id: Long, label: String): String =
        "<b>Удалить задачу #$id · $label?</b>\n\nЭто действие нельзя отменить."

    override fun taskMissedNotice(id: Long, title: String?, scheduledFor: String): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⏰ Задача #$id$label, запланированная на $scheduledFor, пропущена: меня не было на месте."
    }

    override fun taskFailedNotice(id: Long, title: String?): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⚠️ Задача #$id$label не выполнена: ничего не вышло."
    }

    override fun taskCheckFailedNotice(id: Long, title: String?, since: String): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⚠️ Задача #$id$label не работает: её проверка даёт сбой с $since."
    }

    override fun taskPausedAfterFailuresNotice(id: Long, title: String?, times: Int): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⏸ Задача #$id$label на паузе после $times сбоев подряд. Если в ней что-то не так, измени её, а возобновить можно в /tasks."
    }

    override fun taskSandboxAwayNotice(id: Long, title: String?): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⏰ Задача #$id$label пропущена: песочница недоступна. Попробую снова по расписанию."
    }

    override fun taskPrivateChatClosedNotice(id: Long, title: String?): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⚠️ Задача #$id$label на паузе: не могу написать её владельцу в личные. Открой чат со мной, нажми /start и возобнови её в /tasks."
    }

    override fun taskOwnerLeftNotice(id: Long, title: String?): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⏸ Задача #$id$label на паузе, потому что тебя больше нет в группе, где она запланирована. Если вернёшься, возобнови её в /tasks."
    }

    override fun taskGroupAccessLostNotice(id: Long, title: String?): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⏸ Задача #$id$label на паузе, потому что я больше не могу писать в группу, где её запланировали."
    }

    override fun taskTagAlert(id: Long, owner: String, recurrence: String, nextFire: String?) =
        "⏰ Задача #$id · $owner\nПовтор: $recurrence\n" + (nextFire?.let { "Следующий запуск: $it" } ?: "На паузе")

    override fun fallbackModelNote(model: String, primaryBackIn: Duration?): String =
        "↳ на резервной модели: <code>${model.escapeHtml()}</code>" +
                primaryBackIn?.let { "\n↳ основная будет примерно через <b>${waitLabel(it)}</b>" }.orEmpty()

    override fun progressDone(elapsed: Duration): String =
        elapsed.toComponents { minutes, seconds, _ ->
            if (minutes > 0) "Готово за $minutes мин $seconds с" else "Готово за ${maxOf(seconds, 1)} с"
        }

    override fun progressLabel(activity: ToolActivity): String =

        when (activity) {
            ToolActivity.WRITING -> "Пишу ответ"
            ToolActivity.SEARCHING_WEB -> "Ищу в интернете"
            ToolActivity.READING_PAGE -> "Читаю страницу"
            ToolActivity.READING_CHANNEL -> "Читаю канал"
            ToolActivity.READING_TRANSCRIPT -> "Читаю субтитры к видео"
            ToolActivity.READING_CHAT_LOG -> "Читаю историю чата"
            ToolActivity.SEARCHING_IMAGES -> "Ищу картинки"
            ToolActivity.SEARCHING_GIF -> "Ищу GIF"
            ToolActivity.DRAWING -> "Рисую"
            ToolActivity.FILMING -> "Снимаю видео"
            ToolActivity.RUNNING_CODE -> "Выполняю код"
            ToolActivity.LOOKING_AT_IMAGE -> "Смотрю на изображение"
            ToolActivity.WATCHING_VIDEO -> "Смотрю видео"
            ToolActivity.DOWNLOADING_VIDEO -> "Скачиваю видео"
            ToolActivity.DOWNLOADING_AUDIO -> "Достаю аудио"
            ToolActivity.SENDING_FILE -> "Готовлю файл"
            ToolActivity.SPEAKING -> "Записываю голосовое"
            ToolActivity.REMEMBERING -> "Обновляю память"
            ToolActivity.MANAGING_TASKS -> "Обновляю запланированные задачи"
        }
}
