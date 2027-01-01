package com.helltar.vusan.tools.tasks

import com.helltar.vusan.tools.Activity
import com.helltar.vusan.tools.ToolActivity
import com.helltar.vusan.tools.Arg
import com.helltar.vusan.tools.Tool
import com.helltar.vusan.tools.ToolSet
import com.helltar.vusan.request.ChatRef
import com.helltar.vusan.request.ConversationScope
import com.helltar.vusan.request.RequestContext
import com.helltar.vusan.tasks.*
import com.helltar.vusan.tools.requireToolText
import com.helltar.vusan.tools.suspendToolGuard
import java.time.Instant
import java.time.ZoneId

class TaskTools(
    private val repo: TasksRepository,
    private val context: RequestContext,
    private val maxTasksPerUser: Int,
    // whether there is a sandbox for a task's check to run in
    private val sandbox: Boolean,
) : ToolSet {

    @Tool(TaskToolDescriptions.SCHEDULE_TASK)
    @Activity(ToolActivity.MANAGING_TASKS)
    suspend fun scheduleTask(
        @Arg(TaskToolDescriptions.SCHEDULE_PROMPT)
        prompt: String,
        @Arg(TaskToolDescriptions.SCHEDULE_SPEC)
        schedule: String,
        @Arg(TaskToolDescriptions.SCHEDULE_TIMEZONE)
        timezone: String? = null,
        @Arg(TaskToolDescriptions.SCHEDULE_TITLE)
        title: String? = null,
        @Arg(TaskToolDescriptions.SCHEDULE_DELIVER_PRIVATELY)
        deliverPrivately: Boolean = false,
        @Arg(TaskToolDescriptions.SCHEDULE_PING_OWNER)
        pingOwner: Boolean = true,
        @Arg(TaskToolDescriptions.SCHEDULE_CHECK)
        check: String? = null,
    ): String = suspendToolGuard {
        val owner = context.user
        val chat = context.chatRef

        val trimmedPrompt = prompt.requireToolText("Task prompt", MAX_TASK_PROMPT_CHARS)

        val trimmedTitle = title?.trim()?.takeIf { it.isNotEmpty() }

        require(trimmedTitle == null || trimmedTitle.length <= MAX_TASK_TITLE_CHARS) {
            "Task title must be at most $MAX_TASK_TITLE_CHARS characters"
        }

        val tz =
            parseTimezone(timezone)
                ?: return@suspendToolGuard "Unknown timezone=`$timezone`. Use IANA names like `Europe/Kyiv` or omit."

        val plan =
            when (val parsed = parseSchedule(schedule, Instant.now(), tz)) {
                is ScheduleParse.Err -> return@suspendToolGuard parsed.message
                is ScheduleParse.Ok -> parsed
            }

        val checkCommand = check?.trim()?.takeIf { it.isNotEmpty() }
        checkCommand?.let { requireRunnable(it, plan.recurrence) }

        val task =
            context.newScheduledTask(
                scope = ConversationScope(owner, chat),
                prompt = trimmedPrompt,
                title = trimmedTitle,
                recurrence = plan.recurrence,
                timezone = tz,
                nextFireAt = plan.firstFire,
                selfInitiated = false,
                deliverPrivately = deliverPrivately,
                pingOwner = pingOwner,
                check = checkCommand,
            )

        val id =
            repo.createWithin(maxTasksPerUser, task, Instant.now())
                ?: return@suspendToolGuard "You already have ${repo.countForUser(owner, selfInitiated = false)} scheduled tasks " +
                        "(limit $maxTasksPerUser). Cancel one with `cancelTask` before scheduling a new one."

        "Scheduled task id=$id, fires=${formatFire(plan.firstFire, tz)} (${plan.recurrence.display})" +
                "${if (task.deliverPrivately) ", delivers to the user's private chat" else ""}" +
                "${if (task.pingsOwner) "" else ", without notifying the user"}" +
                "${if (task.check == null) "" else ", with a check before each fire"}."
    }

    @Tool(TaskToolDescriptions.LIST_TASKS, readOnly = true)
    @Activity(ToolActivity.MANAGING_TASKS)
    suspend fun listTasks(): String = suspendToolGuard {
        val owner = context.user
        val scopedChat = scopedChat()

        val tasks = repo.listForUser(owner, scopedChat)

        if (tasks.isEmpty())
            return@suspendToolGuard "No scheduled tasks."

        buildString {
            appendLine("Scheduled tasks (${tasks.size}):")
            tasks.forEach { append(formatTaskLine(it)).append('\n') }
        }.trimEnd()
    }

    @Tool(TaskToolDescriptions.EDIT_TASK)
    @Activity(ToolActivity.MANAGING_TASKS)
    suspend fun editTask(
        @Arg(TaskToolDescriptions.EDIT_ID)
        id: Long,
        @Arg(TaskToolDescriptions.EDIT_PROMPT)
        prompt: String? = null,
        @Arg(TaskToolDescriptions.EDIT_SCHEDULE)
        schedule: String? = null,
        @Arg(TaskToolDescriptions.EDIT_TIMEZONE)
        timezone: String? = null,
        @Arg(TaskToolDescriptions.EDIT_TITLE)
        title: String? = null,
        @Arg(TaskToolDescriptions.EDIT_DELIVER_PRIVATELY)
        deliverPrivately: Boolean? = null,
        @Arg(TaskToolDescriptions.EDIT_PING_OWNER)
        pingOwner: Boolean? = null,
        @Arg(TaskToolDescriptions.EDIT_CHECK)
        check: String? = null,
    ): String = suspendToolGuard {
        val owner = context.user
        val scopedChat = scopedChat()

        if (listOf(prompt, schedule, timezone, title, deliverPrivately, pingOwner, check).all { it == null })
            return@suspendToolGuard "No changes provided for task id=$id."

        val existing =
            repo.findForUser(owner, id, scopedChat)
                ?: return@suspendToolGuard taskNotFound(id, scopedChat)

        val editedPrompt =
            prompt?.requireToolText("Task prompt", MAX_TASK_PROMPT_CHARS)
                ?: existing.prompt

        val editedTitle =
            if (title == null) {
                existing.title
            } else {
                title.trim().takeIf { it.isNotEmpty() }
            }

        require(title == null || editedTitle == null || editedTitle.length <= MAX_TASK_TITLE_CHARS) {
            "Task title must be at most $MAX_TASK_TITLE_CHARS characters"
        }

        val editedTimezone =
            if (timezone == null) {
                existing.timezone
            } else {
                runCatching { ZoneId.of(timezone.trim()) }.getOrNull()
                    ?: return@suspendToolGuard "Unknown timezone=`$timezone`. Use an IANA name like `Europe/Kyiv`."
            }

        val currentTime = Instant.now()

        val editedSchedule =
            if (schedule == null) {
                val nextFireAt =
                    if (timezone != null && existing.recurrence is Recurrence.Cron)
                        existing.recurrence.nextAfter(currentTime, editedTimezone)
                            ?: return@suspendToolGuard "The existing cron schedule has no upcoming fire time."
                    else
                        existing.nextFireAt

                ScheduleParse.Ok(existing.recurrence, nextFireAt)
            } else {
                when (val parsed = parseSchedule(schedule, currentTime, editedTimezone)) {
                    is ScheduleParse.Err -> return@suspendToolGuard parsed.message
                    is ScheduleParse.Ok -> parsed
                }
            }

        require(schedule == null || !existing.selfInitiated || editedSchedule.recurrence == Recurrence.Once) {
            "a follow-up of your own fires once; for something that repeats, set a task with `scheduleTask`"
        }

        val editedCheck = if (check == null) existing.check else check.trim().takeIf { it.isNotEmpty() }
        editedCheck?.takeIf { check != null || schedule != null }?.let { requireRunnable(it, editedSchedule.recurrence) }

        val edited =
            existing.copy(
                prompt = editedPrompt,
                title = editedTitle,
                recurrence = editedSchedule.recurrence,
                timezone = editedTimezone,
                nextFireAt = editedSchedule.firstFire,
                // a task made in a private chat already delivers there, from whichever chat it is edited.
                deliverPrivately = (deliverPrivately ?: existing.deliverPrivately) && !existing.chatIsPrivate,
                // a private chat notifies anyway, so there the flag stays as it was made
                pingOwner = (pingOwner ?: existing.pingOwner) || existing.chatIsPrivate,
                check = editedCheck,
            )

        if (edited == existing)
            return@suspendToolGuard "Task id=$id already has the requested values."

        if (!repo.editForUser(owner, existing, edited, scopedChat))
            return@suspendToolGuard "Task id=$id was changed or removed meanwhile. Look at it with `listTasks` before trying again."

        "Updated task id=$id (next=${formatFire(edited.nextFireAt, edited.timezone)}, " +
                "repeat=${edited.recurrence.display}, status=${if (edited.paused) "paused" else "active"}, " +
                "delivers=${edited.deliversTo}, notifies=${if (edited.pingsOwner) "yes" else "no"}, " +
                "check=${if (edited.check == null) "none" else "set"})."
    }

    @Tool(TaskToolDescriptions.PAUSE_TASK)
    @Activity(ToolActivity.MANAGING_TASKS)
    suspend fun pauseTask(
        @Arg(TaskToolDescriptions.PAUSE_ID)
        id: Long,
    ): String = suspendToolGuard {
        val owner = context.user
        val scopedChat = scopedChat()

        val existing =
            repo.findForUser(owner, id, scopedChat)
                ?: return@suspendToolGuard taskNotFound(id, scopedChat)

        if (existing.paused)
            return@suspendToolGuard "Task id=$id is already paused."

        if (!repo.pauseForUser(owner, id, scopedChat))
            return@suspendToolGuard "Task id=$id is no longer available."

        "Paused task id=$id (next=${formatFire(existing.nextFireAt, existing.timezone)})."
    }

    @Tool(TaskToolDescriptions.RESUME_TASK)
    @Activity(ToolActivity.MANAGING_TASKS)
    suspend fun resumeTask(
        @Arg(TaskToolDescriptions.RESUME_ID)
        id: Long,
    ): String = suspendToolGuard {
        val owner = context.user
        val scopedChat = scopedChat()

        val existing =
            repo.findForUser(owner, id, scopedChat)
                ?: return@suspendToolGuard taskNotFound(id, scopedChat)

        if (!existing.paused)
            return@suspendToolGuard "Task id=$id is already active."

        val nextFireAt =
            existing.nextFireAfterResume(Instant.now())
                ?: return@suspendToolGuard "Task id=$id is a one-time task whose scheduled time has passed. " +
                        "It cannot be resumed; schedule a new task instead."

        if (!repo.resumeForUser(owner, id, nextFireAt, scopedChat))
            return@suspendToolGuard "Task id=$id is no longer available."

        "Resumed task id=$id (next=${formatFire(nextFireAt, existing.timezone)})."
    }

    @Tool(TaskToolDescriptions.CANCEL_TASK)
    @Activity(ToolActivity.MANAGING_TASKS)
    suspend fun cancelTask(
        @Arg(TaskToolDescriptions.CANCEL_ID)
        id: Long,
    ): String = suspendToolGuard {
        val owner = context.user
        val scopedChat = scopedChat()

        val existing =
            repo.findForUser(owner, id, scopedChat)
                ?: return@suspendToolGuard taskNotFound(id, scopedChat)

        if (!repo.deleteForUser(owner, id, scopedChat))
            return@suspendToolGuard "Task id=$id is no longer available."

        "Canceled task id=$id (${formatFire(existing.nextFireAt, existing.timezone)}, ${existing.recurrence.display})."
    }

    private fun requireRunnable(check: String, recurrence: Recurrence) {
        require(sandbox) { "a check runs in the sandbox, and there is none here; schedule the task without one" }
        require(check.length <= MAX_TASK_CHECK_CHARS) {
            "a check is at most $MAX_TASK_CHECK_CHARS characters; put a longer script in a sandbox file and run that file"
        }
        require(recurrence != Recurrence.Once) {
            "a check needs a repeating schedule: a one-time task whose check found nothing would be gone. " +
                    "Set the task without a check, or remove the one it has with an empty `check`"
        }
    }

    private fun scopedChat(): ChatRef? =
        context.chatRef.takeUnless { context.chat.isPrivate }

    private fun taskNotFound(id: Long, scopedChat: ChatRef?): String =
        if (scopedChat == null)
            "No scheduled task id=$id found for the current user."
        else
            "No scheduled task id=$id found for the current user in this chat."
}

private val ScheduledTask.deliversTo: String
    get() = if (deliverPrivately) "the user's private chat" else "its chat"

// the flag decides only for a group post standing alone: a private chat notifies anyway, and so does a one-time
// task or a follow-up replying to the message it came from
private val ScheduledTask.pingsOwner: Boolean
    get() = pingOwner || deliverPrivately || selfInitiated || recurrence == Recurrence.Once

private val NewScheduledTask.pingsOwner: Boolean
    get() = pingOwner || deliverPrivately || selfInitiated || recurrence == Recurrence.Once

private fun formatTaskLine(task: ScheduledTask): String =
    buildString {
        append("- id=").append(task.id)
        append(", fires=").append(formatFire(task.nextFireAt, task.timezone))
        append(", repeat=").append(task.recurrence.display)
        append(", status=").append(if (task.paused) "paused" else "active")
        if (task.selfInitiated) append(", source=your own follow-up")
        if (task.deliverPrivately) append(", delivers=").append(task.deliversTo)
        if (!task.pingsOwner) append(", notifies=no")
        task.title?.let { append(", title=\"").append(it).append('"') }
        append(", prompt=\"").append(task.prompt).append('"')
        task.check?.let { append(", check=\"").append(it).append('"') }
    }
