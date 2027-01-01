package com.helltar.vusan.tools.tasks

internal object TaskToolDescriptions {

    const val SCHEDULE_TASK =
        "Schedule a task for you to carry out later. " +
                """Use this whenever the user says "remind me", "send X tomorrow", "every Thursday at 9", "in 15 minutes", "first of every month", etc. """ +
                """At fire time the `prompt` is replayed back to you as a new turn — write it as a clear imperative describing what to do ("send a capybara photo and a brief summary of fresh tech news"), not as a question or a meta-note ("remind me to ..."). """ +
                "The user keeps interacting normally while tasks run in the background."

    const val SCHEDULE_PROMPT =
        "Imperative task to execute when it fires, in the user's language. " +
                "Multiple actions are fine — they will be run via tool calls just like a normal turn. " +
                "Examples: `send fresh tech news`, `send 3 capybara photos and tell me a joke about them`. " +
                "Don't write `remind me to ...` — write what should actually happen. " +
                "Up to $MAX_TASK_PROMPT_CHARS characters."

    const val SCHEDULE_SPEC =
        "When the task fires. " +
            "Pick ONE form and translate the user's phrasing into it:\n" +
            "- `once <ISO local datetime>` — a single fire, e.g. `once 2026-05-30T09:00`. " +
            """Resolve relative phrases ("in 15 minutes", "tomorrow at 9") against `<current_time>` in the current turn.""" + "\n" +
            "- `every <interval>` — a fixed repeating interval, e.g. `every 90m`, `every 2h`, `every 1h30m` (minimum 15 minutes). " +
            "Use this for plain intervals not tied to a wall-clock time; first fire is one interval from now.\n" +
            "- `cron <UNIX 5-field expr>` — `minute hour day-of-month month day-of-week`, for anything tied to clock times or specific days. " +
            "day-of-week: `0`/`7`=Sunday, `1`=Monday … `6`=Saturday. " +
            "Examples: `cron 0 9 * * *` (daily 09:00), `cron 0 18 * * 1-5` (weekdays 18:00), `cron 0 9 * * 1,3,5` (Mon/Wed/Fri 09:00), `cron 0 0 1,15 * *` (1st & 15th at midnight), `cron 0 9 * * 4` (every Thursday 09:00). " +
            "Cron times are evaluated in the task's timezone, and fires at least 15 minutes apart."

    const val SCHEDULE_TIMEZONE =
        "IANA timezone name like `Europe/Kyiv` or `America/New_York`. " +
                "Pass it only if the user explicitly mentioned a timezone or city. " +
                "Otherwise omit — the bot's default is used."

    const val SCHEDULE_TITLE =
        "Short human label shown in task lists. " +
                "Omit if the prompt itself is short and self-explanatory."

    const val SCHEDULE_DELIVER_PRIVATELY =
        "Pass `true` when the user wants what this task produces sent to their private chat with the bot instead of the current chat. " +
                "Every fire and every notice about the task then goes there by itself, so leave that out of `prompt`. " +
                "The user must have opened a private chat with the bot by sending `/start` there; otherwise the task pauses at its first fire and says so in this chat. " +
                "It changes nothing in a private chat."

    const val SCHEDULE_PING_OWNER =
        "In a group, whether each fire notifies the user. " +
                "Keep the default `true` for anything meant for the user themselves: a reminder, a check-in, something to act on. " +
                "Pass `false` for a task that posts for the whole chat, such as news, an article or the weather every morning, so the user is not notified at every fire. " +
                "Every post says whose task it is either way. " +
                "A one-time task answers the message that set it up, which notifies the user anyway, so this matters for repeating tasks. " +
                "It changes nothing in a private chat."

    const val SCHEDULE_CHECK =
        "For a repeating task that waits for something to change (a page, a price, a schedule): a shell command of at most $MAX_TASK_CHECK_CHARS characters, run in the user's sandbox at every fire, before you. " +
                "Exit code 0 with nothing printed, stderr included, ends the fire there, at no cost and with no message. " +
                "Whatever it prints starts your turn on `prompt`, with that output in `<check_output>`, cut at 4,000 characters. " +
                "Any other exit code, or more than two minutes, starts your turn too, to repair the script and then do `prompt`, or to tell the user what does not work. " +
                "Write the script with `writeSandboxFile` so that it compares with what it saw last, prints only what is new and exits with an error when it cannot find what it looks for, and run it once before scheduling. " +
                "Let `prompt` end by saving the new state, not the check itself, so a turn that failed is tried again at the next fire, and never let it ask for silence on an error. " +
                "Omit it when every fire has something to post, or when only you can tell whether something is new."

    const val LIST_TASKS =
        "List the user's scheduled tasks (id, next fire time, recurrence, status, title/prompt). " +
                """Call when the user asks "what do I have scheduled" or before changing one. """ +
                "In a private chat this covers all of the user's tasks; in a group it covers only tasks from the current chat."

    const val EDIT_TASK =
        "Edit an existing scheduled task by its numeric id. " +
                "Change only the fields the user requested and omit every other optional argument so it stays unchanged. " +
                "If the user identifies a task by name instead of id, call `listTasks` first. " +
                "Editing preserves whether the task is active or paused. " +
                "In a group, only tasks from the current chat can be changed."

    const val EDIT_ID = "Numeric id of the scheduled task to edit."

    const val EDIT_PROMPT =
        "Replacement action for the task to execute when it fires. " +
                "Write it as a clear imperative in the user's language. " +
                "Omit to preserve the current action."

    const val EDIT_SCHEDULE =
        "Replacement schedule in one of these forms: `once <ISO local datetime>`, `every <interval>`, or `cron <UNIX 5-field expr>`. " +
                "Omit to preserve the current recurrence."

    const val EDIT_TIMEZONE =
        "Replacement IANA timezone such as `Europe/Kyiv`. " +
                "When supplied with `schedule`, it interprets that schedule in the new timezone. " +
                "Without `schedule`, a cron task is recalculated in the new timezone while `once`/`every` keep their next instant. " +
                "Omit to preserve the current timezone."

    const val EDIT_TITLE =
        "Replacement short human label. " +
                "Omit to preserve the current title; pass `\"\"` to remove it."

    const val EDIT_DELIVER_PRIVATELY =
        "`true` sends what the task produces to the user's private chat with the bot from now on, `false` returns it to the chat the task was made in. " +
                "Use it when the user asks to move an existing task's results to DMs or back, instead of rewriting `prompt`. " +
                "Omit to preserve where the task delivers."

    const val EDIT_PING_OWNER =
        "`false` stops a group task's fires from notifying the user, `true` brings the notification back. " +
                "Use it when the user asks not to be pinged by a task, or to be. " +
                "Omit to preserve it."

    const val EDIT_CHECK =
        "Replacement for the command that decides whether a fire runs at all, under the rules of `check` in `scheduleTask`. " +
                "Omit to preserve it; pass `\"\"` to remove it, so every fire runs."

    const val PAUSE_TASK =
        "Pause a scheduled task by its numeric id without deleting it. " +
                "If the user identifies a task by name instead of id, call `listTasks` first. " +
                "In a group, only tasks from the current chat can be changed."

    const val PAUSE_ID = "Numeric id of the scheduled task to pause."

    const val RESUME_TASK =
        "Resume a paused scheduled task by its numeric id. " +
                "If its old fire time elapsed while paused, a recurring task advances to its next future occurrence. " +
                "An elapsed one-time task cannot be resumed. " +
                "If the user identifies a task by name instead of id, call `listTasks` first. " +
                "In a group, only tasks from the current chat can be changed."

    const val RESUME_ID = "Numeric id of the scheduled task to resume."

    const val CANCEL_TASK =
        "Cancel a scheduled task by its numeric id (from `listTasks`). " +
                "If the user names a task without giving an id, call `listTasks` first to look it up. " +
                "In a group, only tasks from the current chat can be changed."

    const val CANCEL_ID = "Numeric id of the scheduled task to cancel."
}
