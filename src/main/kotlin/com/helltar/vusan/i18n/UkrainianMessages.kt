package com.helltar.vusan.i18n

import com.helltar.vusan.grouplog.ChatErasure
import com.helltar.vusan.tools.ToolActivity
import com.helltar.vusan.common.escapeHtml
import kotlin.time.Duration

internal object UkrainianMessages : Messages {

    override val startReply = "Привіт. Просто скажи, що тобі треба"

    override val busyReply = "Чекай, я ще з твоїм попереднім"

    override val fallbackErrorReply = "Щось зламалось, спробуй ще раз"

    override val overloadedReply = "Зараз забагато запитів, дай хвилину і спробуй ще"
    override val signInRequiredReply = "Мій вхід у AI-сервіс злетів, потрібен повторний вхід"

    override val contentPolicyReply = "Це не пропустило, сформулюй інакше"

    override val answerCutShortNotice = "⚠️ Стався збій, перш ніж усе було готово, тож відповідь може бути неповною."

    override val formattingAsFileNotice = "Телеграм не показав форматування, тому повна відповідь файлом"

    override val privateBlockedNotice =
        "Хочу написати тобі в особисті, а не виходить. Відкрий мій чат, натисни /start і спитай ще раз"

    override val conversationClearedReply =
        "Нашу переписку в цьому чаті очищено. Інші чати, памʼять і заплановані завдання на місці"

    override val turnStoppedNotice = "Зупиняю. Те, що вже надіслано, лишається, історія і файли не змінені"

    override val turnInterruptedNotice = "Перезапускаюсь, тож це лишається незакінченим. Спитай ще раз за хвилину"

    override val nothingToStopReply = "Зараз нічого не роблю, нема чого зупиняти"

    override val turnStopButton = "Стоп"

    override val turnStopNotOwnerAlert = "Це запит іншого користувача."

    override val voiceEmptyReply = "У цьому голосовому нічого не чути, спробуй ще раз або напиши текстом"

    override val voiceTranscriptionFailedReply = "Не розібрати це голосове, напиши текстом"
    override val voiceUnsupportedReply = "Голосові тут не слухаю, напиши текстом"

    override val inlineChoiceNotOwnerAlert = "Цей вибір був призначений іншому користувачу."

    override val inlineChoiceUnavailableAlert = "Цей вибір уже недоступний."

    override val inlineChoiceErrorAlert = "Не вдалося застосувати вибір — спробуй ще раз."

    override val taskMenuNotOwnerAlert = "Це меню завдань належить іншому користувачу."

    override val taskMenuUnavailableAlert = "Це завдання вже недоступне."

    override val taskMenuPastOnceAlert = "Час цього одноразового завдання вже минув, тому його не можна відновити."

    override val taskMenuErrorAlert = "Не вдалося оновити завдання — спробуй ще раз."

    override val taskTagCarrier = "Заплановане завдання"

    override val taskTagGoneAlert = "Цього завдання вже немає."

    override val taskMenuRefreshButton = "Оновити"

    override val taskMenuBackButton = "Назад"

    override val taskMenuDeleteButton = "Видалити"

    override val tasksCommandDescription = "Керувати запланованими завданнями"
    override val clearCommandDescription = "Очистити історію переписки"
    override val stopCommandDescription = "Зупинити те, що я зараз роблю"
    override val sandboxCommandDescription = "Показати мою пісочницю і сайт"

    override val sandboxNoneReply = "У тебе ще немає пісочниці. Вона з'явиться, щойно я вперше щось для тебе запущу чи зберу"

    override val sandboxNotPersonalReply =
        "Пісочниця належить одній людині, а це прийшло з акаунта, з якого пишуть багато людей. Напиши зі свого"

    override val sandboxUnavailableReply = "Пісочниця зараз не відповідає. Спробуй трохи пізніше"

    override val sandboxTitle = "Твоя пісочниця"

    override val ownViewPrompt = "Тут я не можу відповісти лише тобі, тож натисни кнопку: побачиш це тільки ти."

    override val ownTasksButton = "Мої завдання"

    override val ownSandboxButton = "Моя пісочниця"

    override val ownViewFailedAlert = "Не вдалося показати — спробуй ще раз."

    override val forgetCommandDescription = "Забути групу"
    override val forgetMenuTitle = "Яку групу забути?"
    override val forgetMenuEmpty = "Я не маю записів про жодну групу."
    override val forgetLogButton = "Лог і щоденник"
    override val forgetEverythingButton = "Усе про групу"
    override val forgetConfirmButton = "Так, забути"
    override val forgetCancelButton = "Скасувати"
    override val forgetCancelledReply = "Нічого не забуто."
    override val forgetUnavailableAlert = "Це меню застаріло — надішли /forget ще раз."

    override val ephemeralChatReply =
        "Це бачимо лише ми з тобою, а відповідаю я всім. Напиши мені звичайним повідомленням"

    override val taskRecurrenceOnce = "один раз"

    override fun forgetChatSummary(title: String, messages: Long, from: String?, to: String?, diaryDays: Long): String =
        buildString {
            append("«$title»: повідомлень — $messages")
            if (from != null && to != null) append(", з $from до $to")
            append(", щоденник — днів: $diaryDays.\n\n")
            append("Лог і щоденник: усі повідомлення, пошук по них, прочитане з їхніх файлів і щоденник.\n")
            append("Усе: ще й те, що я пам'ятаю про групу, і розмови кожного зі мною в ній.\n\n")
            append("Заплановані завдання лишаються в обох випадках.")
        }

    override fun forgetConfirmation(title: String, everything: Boolean): String =
        if (everything) "Забути все про «$title»? Це не скасувати." else "Забути лог і щоденник «$title»? Це не скасувати."

    override fun forgetDone(title: String, erased: ChatErasure.Erased): String =
        buildString {
            append("Стерто для «$title»: повідомлень — ${erased.messages}, записів щоденника — ${erased.diaryEntries}")
            if (erased.memories > 0 || erased.conversationMessages > 0) {
                append(", спогадів — ${erased.memories}, повідомлень у розмовах — ${erased.conversationMessages} (людей: ${erased.people})")
            }
            append(".\n\n")
            append("Копії бази, зроблені раніше, усе ще це містять, а те, що вже пішло до моделі, лишилося в її провайдера.")
        }

    override fun voiceTooLongReply(durationSeconds: Long, maxSeconds: Long): String =
        "Це голосове на ${durationSeconds}с, а я слухаю до ${maxSeconds}с. Надішли коротше або напиши текстом"

    override fun subscriptionLimitReply(untilReset: Duration?): String =
        untilReset
            ?.let { "Ліміт вичерпано, оновиться приблизно за ${waitLabel(it)}, тоді спробуй ще" }
            ?: "Ліміт вичерпано, скоро оновиться, спробуй пізніше"

    private fun waitLabel(untilReset: Duration): String =
        untilReset.toComponents { days, hours, minutes, _, _ ->
            when {
                days > 0 -> "$days дн $hours год"
                hours > 0 -> "$hours год $minutes хв"
                minutes > 0 -> "$minutes хв"
                else -> "хвилинку"
            }
        }

    override fun inlineChoiceSelected(option: String) = "✅ Обрано: $option"

    override fun taskMenuTitle(currentChatOnly: Boolean): String =
        if (currentChatOnly)
            "<b>🗓️ Твої заплановані завдання у цьому чаті</b>"
        else
            "<b>🗓️ Твої заплановані завдання</b>"

    override fun taskMenuCapacity(currentChatOnly: Boolean, listed: Int, total: Int, limit: Int): String =
        if (currentChatOnly)
            "<i>У цьому чаті: $listed\nУ всіх чатах: $total · ліміт: $limit</i>"
        else
            "<i>Завдань: $total · ліміт: $limit</i>"

    override fun taskMenuEmpty(currentChatOnly: Boolean): String =
        if (currentChatOnly)
            "У тебе немає запланованих завдань у цьому чаті."
        else
            "У тебе немає запланованих завдань."

    override fun taskMenuHiddenNotice(hidden: Int) =
        "<i>Ще $hidden сюди не вмістилося — просто спитай про них своїми словами.</i>"

    override fun sandboxState(running: Boolean, commandsRunning: Int): String =
        when {
            !running -> "💤 Зупинена, наступна команда її запустить"
            commandsRunning > 0 -> "🟢 Працює · команд виконується: $commandsRunning"
            else -> "🟢 Працює"
        }

    override fun sandboxFilesKept(until: String, daysLeft: Long): String =
        "📦 Файли зберігаються до $until (залишилось днів: $daysLeft)"

    override fun sandboxFilesReleased(on: String): String =
        "📦 Файли видалено $on, бо пісочницею не користувалися. Наступна команда почне з порожньої"

    override fun sandboxSnapshots(count: Int, limit: Int?): String =
        "📸 Знімків: $count" + limit?.let { " з $it" }.orEmpty()

    override fun sandboxSite(url: String, files: Int, size: String, until: String, daysLeft: Long): String =
        "🌐 Сайт: $url\n↳ Файлів: $files · $size · онлайн до $until (залишилось днів: $daysLeft)"

    override fun taskRecurrenceEvery(interval: String) = "кожні $interval"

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
            if (onlyOnNews) append("🔎 Пише лише тоді, коли є нове\n")

            when (deliversElsewhere) {
                TaskDeliveryElsewhere.PRIVATE_CHAT -> append("✉️ В особисті\n")
                TaskDeliveryElsewhere.GROUP -> append("👥 У групу\n")
                null -> Unit
            }

            append(if (paused) "⏸️ На паузі" else "🟢 Активне")
        }

    override fun taskMenuPauseButton(id: Long) = "Пауза #$id"

    override fun taskMenuResumeButton(id: Long) = "Відновити #$id"

    override fun taskMenuCancelButton(id: Long) = "Скасувати #$id"

    override fun taskMenuDeleteConfirmation(id: Long, label: String): String =
        "<b>Видалити завдання #$id · $label?</b>\n\nЦю дію не можна скасувати."

    override fun taskMissedNotice(id: Long, title: String?, scheduledFor: String): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⏰ Завдання #$id$label, заплановане на $scheduledFor, пропущено: мене не було на місці."
    }

    override fun taskFailedNotice(id: Long, title: String?): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⚠️ Завдання #$id$label не вийшло: не вдалося його виконати."
    }

    override fun taskCheckFailedNotice(id: Long, title: String?, since: String): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⚠️ Завдання #$id$label не працює: його перевірка дає збій з $since."
    }

    override fun taskPausedAfterFailuresNotice(id: Long, title: String?, times: Int): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⏸ Завдання #$id$label на паузі після $times збоїв поспіль. Якщо в ньому щось не так, зміни його, а відновити можна в /tasks."
    }

    override fun taskSandboxAwayNotice(id: Long, title: String?): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⏰ Завдання #$id$label пропущено: пісочниця недоступна. Спробую знову за розкладом."
    }

    override fun taskPrivateChatClosedNotice(id: Long, title: String?): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⚠️ Завдання #$id$label на паузі: не можу написати його власнику в особисті. Відкрий чат зі мною, натисни /start і віднови його в /tasks."
    }

    override fun taskOwnerLeftNotice(id: Long, title: String?): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⏸ Завдання #$id$label на паузі, бо тебе вже немає в групі, де його заплановано. Якщо повернешся, віднови його в /tasks."
    }

    override fun taskGroupAccessLostNotice(id: Long, title: String?): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⏸ Завдання #$id$label на паузі, бо я втратила доступ до групи, де його запланували."
    }

    override fun taskTagAlert(id: Long, owner: String, recurrence: String, nextFire: String?) =
        "⏰ Завдання #$id · $owner\nПовтор: $recurrence\n" + (nextFire?.let { "Наступний запуск: $it" } ?: "На паузі")

    override fun fallbackModelNote(model: String, primaryBackIn: Duration?): String =
        "↳ на резервній моделі: <code>${model.escapeHtml()}</code>" +
                primaryBackIn?.let { "\n↳ основна буде приблизно за <b>${waitLabel(it)}</b>" }.orEmpty()

    override fun progressDone(elapsed: Duration): String =
        elapsed.toComponents { minutes, seconds, _ ->
            if (minutes > 0) "Готово за $minutes хв $seconds с" else "Готово за ${maxOf(seconds, 1)} с"
        }

    override fun progressLabel(activity: ToolActivity): String =

        when (activity) {
            ToolActivity.WRITING -> "Пишу відповідь"
            ToolActivity.SEARCHING_WEB -> "Шукаю в інтернеті"
            ToolActivity.READING_PAGE -> "Читаю сторінку"
            ToolActivity.READING_CHANNEL -> "Читаю канал"
            ToolActivity.READING_TRANSCRIPT -> "Читаю субтитри до відео"
            ToolActivity.READING_CHAT_LOG -> "Читаю історію чату"
            ToolActivity.SEARCHING_IMAGES -> "Шукаю картинки"
            ToolActivity.SEARCHING_GIF -> "Шукаю GIF"
            ToolActivity.DRAWING -> "Малюю"
            ToolActivity.FILMING -> "Знімаю відео"
            ToolActivity.RUNNING_CODE -> "Виконую код"
            ToolActivity.LOOKING_AT_IMAGE -> "Дивлюся на зображення"
            ToolActivity.WATCHING_VIDEO -> "Дивлюся відео"
            ToolActivity.DOWNLOADING_VIDEO -> "Завантажую відео"
            ToolActivity.DOWNLOADING_AUDIO -> "Дістаю аудіо"
            ToolActivity.SENDING_FILE -> "Готую файл"
            ToolActivity.SPEAKING -> "Записую голосове"
            ToolActivity.REMEMBERING -> "Оновлюю памʼять"
            ToolActivity.MANAGING_TASKS -> "Оновлюю заплановані завдання"
        }
}
