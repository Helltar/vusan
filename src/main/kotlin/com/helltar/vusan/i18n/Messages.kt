package com.helltar.vusan.i18n

import com.helltar.vusan.grouplog.ChatErasure
import com.helltar.vusan.tools.ToolActivity
import kotlin.time.Duration
import com.helltar.vusan.request.Language

interface Messages {

    val startReply: String
    val busyReply: String
    val fallbackErrorReply: String
    val overloadedReply: String
    val signInRequiredReply: String
    val contentPolicyReply: String

    /** Closes an answer the turn broke off in the middle of, which may already be whole. */
    val answerCutShortNotice: String

    val formattingAsFileNotice: String
    val privateBlockedNotice: String
    val conversationClearedReply: String
    val turnStoppedNotice: String

    /** The bot went down, for an update usually, with this person's answer unfinished. */
    val turnInterruptedNotice: String

    val nothingToStopReply: String

    // a button's text is words alone, here and in the task menu: the icon before them is the same in every
    // language, and `telegram/` draws it
    val turnStopButton: String
    val turnStopNotOwnerAlert: String
    val voiceEmptyReply: String
    val voiceTranscriptionFailedReply: String
    val voiceUnsupportedReply: String
    val inlineChoiceNotOwnerAlert: String
    val inlineChoiceUnavailableAlert: String
    val inlineChoiceErrorAlert: String
    val taskMenuNotOwnerAlert: String
    val taskMenuUnavailableAlert: String
    val taskMenuPastOnceAlert: String
    val taskMenuErrorAlert: String

    /** What a message carrying only a group task's button says, when the task has no title of its own. */
    val taskTagCarrier: String
    val taskTagGoneAlert: String
    val taskMenuRefreshButton: String
    val taskMenuBackButton: String
    val taskMenuDeleteButton: String

    /** Command menu entries, as telegram lists them beside the input field. */
    val tasksCommandDescription: String
    val clearCommandDescription: String
    val stopCommandDescription: String
    val sandboxCommandDescription: String

    /** The `/sandbox` answers that are one sentence: nothing to show, nobody to show it to, no answer. */
    val sandboxNoneReply: String
    val sandboxNotPersonalReply: String
    val sandboxUnavailableReply: String
    val sandboxTitle: String

    /**
     * The open stand-in for a `/tasks` or `/sandbox` that telegram would not let the bot answer for one person
     * in a group: a button that shows each presser their own.
     */
    val ownViewPrompt: String
    val ownTasksButton: String
    val ownSandboxButton: String
    val ownViewFailedAlert: String

    /**
     * `/forget`, the owner's alone and only in the private chat: a group picked from those with a record, then
     * how much of it, then a confirmation. Plain text, since a group's title goes in as written.
     */
    val forgetCommandDescription: String
    val forgetMenuTitle: String
    val forgetMenuEmpty: String
    val forgetLogButton: String
    val forgetEverythingButton: String
    val forgetConfirmButton: String
    val forgetCancelButton: String
    val forgetCancelledReply: String
    val forgetUnavailableAlert: String

    /**
     * A reply to one of the bot's ephemeral answers, visible to the two of them only: the bot answers in the
     * open.
     */
    val ephemeralChatReply: String

    val taskRecurrenceOnce: String

    fun forgetChatSummary(title: String, messages: Long, from: String?, to: String?, diaryDays: Long): String

    fun forgetConfirmation(title: String, everything: Boolean): String

    fun forgetDone(title: String, erased: ChatErasure.Erased): String

    fun voiceTooLongReply(durationSeconds: Long, maxSeconds: Long): String

    /**
     * The provider's usage limit is spent; [untilReset] is `null` when the body did not say when it lifts.
     */
    fun subscriptionLimitReply(untilReset: Duration?): String

    fun inlineChoiceSelected(option: String): String

    fun taskMenuTitle(currentChatOnly: Boolean): String

    fun taskMenuCapacity(currentChatOnly: Boolean, listed: Int, total: Int, limit: Int): String

    fun taskMenuEmpty(currentChatOnly: Boolean): String

    fun taskMenuHiddenNotice(hidden: Int): String

    /**
     * The lines of the `/sandbox` answer, one fact each. A date is a day as the server keeps it, and what is
     * left of a term is whole days. Counts follow a colon, which reads right for any number in every language.
     */
    fun sandboxState(running: Boolean, commandsRunning: Int): String

    fun sandboxFilesKept(until: String, daysLeft: Long): String

    fun sandboxFilesReleased(on: String): String

    fun sandboxSnapshots(count: Int, limit: Int?): String

    /** [url] arrives escaped for HTML; the line is sent as HTML. */
    fun sandboxSite(url: String, files: Int, size: String, until: String, daysLeft: Long): String

    fun taskRecurrenceEvery(interval: String): String

    fun taskRecurrenceCron(expression: String): String

    /**
     * [deliversElsewhere] names where the task writes when that is not the chat the menu is shown in, and
     * [onlyOnNews] marks one whose own check decides whether it runs at all.
     */
    fun taskMenuItem(
        id: Long,
        label: String,
        nextFire: String,
        recurrence: String,
        paused: Boolean,
        deliversElsewhere: TaskDeliveryElsewhere?,
        onlyOnNews: Boolean,
    ): String

    fun taskMenuPauseButton(id: Long): String

    fun taskMenuResumeButton(id: Long): String

    fun taskMenuCancelButton(id: Long): String

    fun taskMenuDeleteConfirmation(id: Long, label: String): String

    fun taskMissedNotice(id: Long, title: String?, scheduledFor: String): String

    fun taskFailedNotice(id: Long, title: String?): String

    /** A task whose check does not work, failing since [since]; stands in for a turn that did not say so itself. */
    fun taskCheckFailedNotice(id: Long, title: String?, since: String): String

    /** A repeating task switched off after failing [times] fires in a row for a reason of its own. */
    fun taskPausedAfterFailuresNotice(id: Long, title: String?, times: Int): String

    /** A task whose check had no sandbox to run in; told at every fire skipped for it. */
    fun taskSandboxAwayNotice(id: Long, title: String?): String

    /** For the chat a task lives in, when what it sends privately has nowhere to go; the task is paused. */
    fun taskPrivateChatClosedNotice(id: Long, title: String?): String

    fun taskOwnerLeftNotice(id: Long, title: String?): String

    fun taskGroupAccessLostNotice(id: Long, title: String?): String

    /**
     * The alert behind a group task's button: whose task [id] is, how it repeats, and [nextFire], or that it is
     * paused when that is `null`. Plain text, at most 200 characters with the parts given.
     */
    fun taskTagAlert(id: Long, owner: String, recurrence: String, nextFire: String?): String

    /**
     * The live status line while [activity] runs: present tense, no trailing punctuation, since the line adds
     * its own ellipsis.
     */
    fun progressLabel(activity: ToolActivity): String

    /** The line over a finished turn's steps: how long the whole turn took. */
    fun progressDone(elapsed: Duration): String

    /**
     * The status note while [model] stands in for the usual provider, with how long until it is back when the
     * provider said so. On its own line, since a model id wraps a phone-width bubble. HTML: the id is escaped
     * in `<code>` (telegram copies it on tap) and the wait is bold.
     *
     * It opens with `↳` rather than an emoji: it sits under the running-tool line, which has one, and
     * telegram draws emoji larger, so two on consecutive lines crowd each other. An arrow is plain text and
     * reads as a continuation.
     */
    fun fallbackModelNote(model: String, primaryBackIn: Duration?): String

    companion object {
        fun of(language: Language): Messages =
            when (language) {
                Language.ENGLISH -> EnglishMessages
                Language.UKRAINIAN -> UkrainianMessages
                Language.RUSSIAN -> RussianMessages
                Language.SPANISH -> SpanishMessages
            }

        fun forCode(code: String?): Messages = of(Language.fromCode(code))
    }
}

/** Where a task writes, for a menu shown in another chat than that one. */
enum class TaskDeliveryElsewhere {

    /** Its owner's private chat, seen from the group the task lives in. */
    PRIVATE_CHAT,

    /** The group the task lives in, seen from its owner's private chat. */
    GROUP
}
