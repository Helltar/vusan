package com.helltar.vusan.i18n

import com.helltar.vusan.grouplog.ChatErasure
import com.helltar.vusan.tools.ToolActivity
import com.helltar.vusan.common.escapeHtml
import kotlin.time.Duration

internal object EnglishMessages : Messages {

    override val startReply = "Hey. Just tell me what you need"

    override val busyReply = "Hold on, still on your last one"

    override val fallbackErrorReply = "Something broke, try again"

    override val overloadedReply = "Too many requests right now, give me a minute and try again"
    override val signInRequiredReply = "My sign-in to the AI service has expired, my owner has to sign in again"

    override val contentPolicyReply = "That one didn't go through, try wording it differently"

    override val answerCutShortNotice = "⚠️ Something broke before I finished, so this answer may be incomplete."

    override val formattingAsFileNotice = "Telegram couldn't show the formatting, so here's the full reply as a file"

    override val privateBlockedNotice = "I tried to DM you but can't. Open my chat, press /start, then ask again"

    override val conversationClearedReply =
        "Our history in this chat is cleared. Other chats, memory and scheduled tasks are untouched"

    override val turnStoppedNotice = "Stopping. Anything already sent stays, history and files are untouched"

    override val turnInterruptedNotice = "I'm restarting, so this one stays unfinished. Ask again in a minute"

    override val nothingToStopReply = "Not doing anything right now, nothing to stop"

    override val turnStopButton = "Stop"

    override val turnStopNotOwnerAlert = "This is someone else's request."

    override val voiceEmptyReply = "Nothing audible in that voice message, try again or type it"

    override val voiceTranscriptionFailedReply = "Couldn't make out that voice message, type it instead"
    override val voiceUnsupportedReply = "I can't listen to voice messages here, type it instead"

    override val inlineChoiceNotOwnerAlert = "This choice was meant for someone else."

    override val inlineChoiceUnavailableAlert = "This choice is no longer available."

    override val inlineChoiceErrorAlert = "Couldn't apply that choice — try again."

    override val taskMenuNotOwnerAlert = "This task menu belongs to someone else."

    override val taskMenuUnavailableAlert = "That task is no longer available."

    override val taskMenuPastOnceAlert = "This one-time task is already in the past and can't be resumed."

    override val taskMenuErrorAlert = "Couldn't update the task — try again."

    override val taskTagCarrier = "Scheduled task"

    override val taskTagGoneAlert = "This task has ended."

    override val taskMenuRefreshButton = "Refresh"

    override val taskMenuBackButton = "Back"

    override val taskMenuDeleteButton = "Delete"

    override val tasksCommandDescription = "Manage scheduled tasks"
    override val clearCommandDescription = "Clear conversation history"
    override val stopCommandDescription = "Stop what I am doing right now"
    override val sandboxCommandDescription = "Show my sandbox and site"

    override val sandboxNoneReply = "You have no sandbox yet. It appears the first time I run or build something for you"

    override val sandboxNotPersonalReply =
        "A sandbox belongs to one person, and this came from an account many people write from. Write from your own"

    override val sandboxUnavailableReply = "The sandbox is not answering right now. Try again a little later"

    override val sandboxTitle = "Your sandbox"

    override val ownViewPrompt = "I can't answer just you here, so press the button: only you will see what it shows."

    override val ownTasksButton = "My tasks"

    override val ownSandboxButton = "My sandbox"

    override val ownViewFailedAlert = "Couldn't show it to you — try again."

    override val forgetCommandDescription = "Forget a group"
    override val forgetMenuTitle = "Which group should I forget?"
    override val forgetMenuEmpty = "I have no record of any group."
    override val forgetLogButton = "Log and diary"
    override val forgetEverythingButton = "Everything about the group"
    override val forgetConfirmButton = "Yes, forget"
    override val forgetCancelButton = "Cancel"
    override val forgetCancelledReply = "Nothing was forgotten."
    override val forgetUnavailableAlert = "This menu is out of date — send /forget again."

    override val ephemeralChatReply =
        "Only the two of us can see this, and I answer in the open. Write me a regular message"

    override val taskRecurrenceOnce = "once"

    override fun forgetChatSummary(title: String, messages: Long, from: String?, to: String?, diaryDays: Long): String =
        buildString {
            append("«$title»: $messages messages")
            if (from != null && to != null) append(", from $from to $to")
            append(", a diary of $diaryDays days.\n\n")
            append("Log and diary: every message, the search over them, what was read from their files, and the diary.\n")
            append("Everything: also what I remember about the group and each person's conversation with me there.\n\n")
            append("Scheduled tasks stay either way.")
        }

    override fun forgetConfirmation(title: String, everything: Boolean): String =
        if (everything) "Forget everything about «$title»? This cannot be undone." else "Forget the log and diary of «$title»? This cannot be undone."

    override fun forgetDone(title: String, erased: ChatErasure.Erased): String =
        buildString {
            append("Forgot «$title»: ${erased.messages} messages and ${erased.diaryEntries} diary entries")
            if (erased.memories > 0 || erased.conversationMessages > 0) {
                append(", ${erased.memories} memories and ${erased.conversationMessages} messages of conversations with ${erased.people} people")
            }
            append(".\n\n")
            append("Copies of the database made earlier still hold it, and what was already sent to the model stays with its provider.")
        }

    override fun voiceTooLongReply(durationSeconds: Long, maxSeconds: Long): String =
        "That voice message is ${durationSeconds}s, I listen up to ${maxSeconds}s. Send a shorter one or type it"

    override fun subscriptionLimitReply(untilReset: Duration?): String =
        untilReset
            ?.let { "Usage limit reached, resets in about ${waitLabel(it)}, try again then" }
            ?: "Usage limit reached for now, try again later"

    private fun waitLabel(untilReset: Duration): String =
        untilReset.toComponents { days, hours, minutes, _, _ ->
            when {
                days > 0 -> "${days}d ${hours}h"
                hours > 0 -> "${hours}h ${minutes}min"
                minutes > 0 -> "${minutes}min"
                else -> "a minute"
            }
        }

    override fun inlineChoiceSelected(option: String) = "✅ Selected: $option"

    override fun taskMenuTitle(currentChatOnly: Boolean): String =
        if (currentChatOnly)
            "<b>🗓️ Your scheduled tasks in this chat</b>"
        else
            "<b>🗓️ Your scheduled tasks</b>"

    override fun taskMenuCapacity(currentChatOnly: Boolean, listed: Int, total: Int, limit: Int): String =
        if (currentChatOnly)
            "<i>In this chat: $listed\nAcross all chats: $total · limit: $limit</i>"
        else
            "<i>Tasks: $total · limit: $limit</i>"

    override fun taskMenuEmpty(currentChatOnly: Boolean): String =
        if (currentChatOnly)
            "You don't have any scheduled tasks in this chat."
        else
            "You don't have any scheduled tasks."

    override fun taskMenuHiddenNotice(hidden: Int) =
        "<i>$hidden more didn't fit here — just ask me about them in your own words.</i>"

    override fun sandboxState(running: Boolean, commandsRunning: Int): String =
        when {
            !running -> "💤 Stopped, the next command starts it"
            commandsRunning > 0 -> "🟢 Running · commands in progress: $commandsRunning"
            else -> "🟢 Running"
        }

    override fun sandboxFilesKept(until: String, daysLeft: Long): String =
        "📦 Files are kept until $until (days left: $daysLeft)"

    override fun sandboxFilesReleased(on: String): String =
        "📦 The files were deleted on $on after the sandbox went unused. The next command starts an empty one"

    override fun sandboxSnapshots(count: Int, limit: Int?): String =
        "📸 Snapshots: $count" + limit?.let { " of $it" }.orEmpty()

    override fun sandboxSite(url: String, files: Int, size: String, until: String, daysLeft: Long): String =
        "🌐 Site: $url\n↳ Files: $files · $size · online until $until (days left: $daysLeft)"

    override fun taskRecurrenceEvery(interval: String) = "every $interval"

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
            if (onlyOnNews) append("🔎 Writes only when something is new\n")

            when (deliversElsewhere) {
                TaskDeliveryElsewhere.PRIVATE_CHAT -> append("✉️ Sent privately\n")
                TaskDeliveryElsewhere.GROUP -> append("👥 Sent to its group\n")
                null -> Unit
            }

            append(if (paused) "⏸️ Paused" else "🟢 Active")
        }

    override fun taskMenuPauseButton(id: Long) = "Pause #$id"

    override fun taskMenuResumeButton(id: Long) = "Resume #$id"

    override fun taskMenuCancelButton(id: Long) = "Cancel #$id"

    override fun taskMenuDeleteConfirmation(id: Long, label: String): String =
        "<b>Delete task #$id · $label?</b>\n\nThis can't be undone."

    override fun taskMissedNotice(id: Long, title: String?, scheduledFor: String): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⏰ Skipped task #$id$label scheduled for $scheduledFor: I was offline."
    }

    override fun taskFailedNotice(id: Long, title: String?): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⚠️ Task #$id$label went nowhere: couldn't finish it."
    }

    override fun taskCheckFailedNotice(id: Long, title: String?, since: String): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⚠️ Task #$id$label isn't working: its check has been failing since $since."
    }

    override fun taskPausedAfterFailuresNotice(id: Long, title: String?, times: Int): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⏸ Task #$id$label is paused after $times failures in a row. Change it if something in it is wrong, then resume it in /tasks."
    }

    override fun taskSandboxAwayNotice(id: Long, title: String?): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⏰ Skipped task #$id$label: the sandbox is unavailable. I'll try again on schedule."
    }

    override fun taskPrivateChatClosedNotice(id: Long, title: String?): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⚠️ Task #$id$label is paused: I can't write to its owner privately. Open my chat, press /start, then resume it in /tasks."
    }

    override fun taskOwnerLeftNotice(id: Long, title: String?): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⏸ Task #$id$label is paused because you are no longer in the group where it was scheduled. If you come back, resume it in /tasks."
    }

    override fun taskGroupAccessLostNotice(id: Long, title: String?): String {
        val label = title?.let { " «$it»" } ?: ""

        return "⏸ Task #$id$label is paused because I lost posting access in the group where it was scheduled."
    }

    override fun taskTagAlert(id: Long, owner: String, recurrence: String, nextFire: String?) =
        "⏰ Task #$id · $owner\nRepeats: $recurrence\n" + (nextFire?.let { "Next: $it" } ?: "Paused")

    override fun fallbackModelNote(model: String, primaryBackIn: Duration?): String =
        "↳ on the fallback model: <code>${model.escapeHtml()}</code>" +
                primaryBackIn?.let { "\n↳ the usual one is back in about <b>${waitLabel(it)}</b>" }.orEmpty()

    override fun progressDone(elapsed: Duration): String =
        elapsed.toComponents { minutes, seconds, _ ->
            if (minutes > 0) "Done in $minutes min $seconds s" else "Done in ${maxOf(seconds, 1)} s"
        }

    override fun progressLabel(activity: ToolActivity): String =

        when (activity) {
            ToolActivity.WRITING -> "Writing a reply"
            ToolActivity.SEARCHING_WEB -> "Searching the web"
            ToolActivity.READING_PAGE -> "Reading the page"
            ToolActivity.READING_CHANNEL -> "Reading the channel"
            ToolActivity.READING_TRANSCRIPT -> "Reading the video transcript"
            ToolActivity.READING_CHAT_LOG -> "Reading the chat history"
            ToolActivity.SEARCHING_IMAGES -> "Looking for pictures"
            ToolActivity.SEARCHING_GIF -> "Looking for a GIF"
            ToolActivity.DRAWING -> "Drawing"
            ToolActivity.FILMING -> "Filming"
            ToolActivity.RUNNING_CODE -> "Running code"
            ToolActivity.LOOKING_AT_IMAGE -> "Looking at the image"
            ToolActivity.WATCHING_VIDEO -> "Watching the video"
            ToolActivity.DOWNLOADING_VIDEO -> "Downloading the video"
            ToolActivity.DOWNLOADING_AUDIO -> "Getting the audio"
            ToolActivity.SENDING_FILE -> "Preparing the file"
            ToolActivity.SPEAKING -> "Recording a voice message"
            ToolActivity.REMEMBERING -> "Updating what I remember"
            ToolActivity.MANAGING_TASKS -> "Updating your scheduled tasks"
        }
}
