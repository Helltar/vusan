# Commands and buttons

Flows that bypass the model or come back from a pressed button: `/tasks`, `/stop`, `/clear`, `/sandbox`, `/forget` and the
agent's own inline choices. Part of the [architecture index](../architecture.md).

## Task menu

`/tasks` bypasses the LLM and asks `TaskMenuHandler` to render the caller's enabled tasks. Private chats show
all of that user's tasks; a task is marked only when it writes somewhere other than the chat showing the menu
(`TaskDeliveryElsewhere`: privately, seen from its group; to its group, seen from the private chat). Groups
show only their tasks created in that chat, as an ephemeral message for the caller alone, whose buttons then
edit it through `editEphemeralMessageText` — `EditableMessage` in `telegram/delivery/TelegramRequests` is the
address a callback carries, ephemeral or not. Callback data carries the menu owner, every action checks
ownership and group scope, and Telegram is always sent an `answerCallbackQuery`. Since the per-user cap is a
constructor argument, the menu renders only as many tasks as fit Telegram's message limit and points at plain
language for the rest; a rejected send falls back to the generic error reply rather than silence — except for
an ephemeral `/tasks`, which nobody else saw, so a menu Telegram refuses there is only logged.

An ephemeral answer (the menu, a `/clear` confirmation) must come within 15 seconds of the command; past that
Telegram answers `REPLY_TO_INVALID` and the answer is sent once more without its anchor
(`TelegramSendFallbacks.sendEphemeralWithAnchorFallback`), which reaches the person only when the bot is an
administrator. A client that does not yet know the command is ephemeral sends it plain, and only an
administrator may answer a plain message for one person's eyes; where that is refused, the chat gets a button
instead (`callback/OwnViewHandler.kt`, callback data `own:tasks`), which belongs to nobody: whoever presses it
is shown their own menu of that chat as the ephemeral reply to the press (`sendCallbackReply`, Bot API 10.4's
`callback_query_id` without a receiver), which needs no admin right, only an answer within the press's 15
seconds. A refused reply is an alert. Every command logs a `command:` line with its `age`, which tells a late
command from a broken send.

The button under a group task's post (`callback/TaskTagHandler.kt`, callback data `tasktag:<owner>:<task>`) is
pressed by anyone in the chat: the owner gets that same ephemeral menu as the reply to the press, everyone else an
alert saying whose task it is; [scheduled work](scheduling.md#whose-task-a-fire-is) has the rest.

Pause/resume edits the menu in place; cancel first renders a delete/back confirmation. Resuming an overdue
recurring task advances it to the next future occurrence, while an overdue one-time task stays paused. The
agent-callable `pauseTask` and `resumeTask` tools use the same repository operations and resume calculation,
so plain-language requests match the button behavior. `editTask` can independently replace the prompt, title,
schedule, or timezone while preserving the active/paused state; changing a cron timezone without replacing the
expression recalculates its next occurrence. In groups, `listTasks`, edit, pause, resume, and cancel share the
menu's current-chat scope instead of exposing tasks from private or unrelated chats.

## Stopping a turn

`/stop`, or the stop button on the turn's status message, cancels whatever the caller's conversation is
running: the model call, the tool inside it, and everything that tool started, since all of them are children
of the turn's job. It is the one path that must not take the conversation lock, because the turn it interrupts
is holding it — so `AgentRunner` keeps each turn's `Job` in a small register (`RunningTurns`) alongside the
lock, keyed the same way. A person's own messages and presses are in it from the moment they join the line, so a stop
takes the waiting ones along instead of letting the next start; a scheduled fire is in it only once it has
actually started. Each interrupted turn reports itself rather than the command doing it: on cancellation it
replies with the stopped notice under `NonCancellable`, and the status message closes itself on the way out.
`/stop` answers only when there was nothing running. A turn cut off by the bot itself going down says so in other
words ([shutdown](startup.md#shutdown)): `AgentTurns` tells the two apart by whether its own coroutine was
canceled too.

The button reaches the same `AgentRunner.stop` through `CallbackRouter` and `TurnStopHandler`, and exists
because in a group the typed command has to be addressed (`/stop@bot`) to be seen at all — it sits on a
message anyone in the chat can press, so the turn's owner travels in the callback data and a press by anyone
else is refused. Work outside the process outlives the cancellation — a sandbox command keeps going on its own
machine until its timeout, and the model can list and cancel those through the sandbox tools.

## Direct history clear

`/clear` bypasses the LLM, deletes the caller's conversation history **in the chat the
command was sent from**, and sends a localized confirmation. Their history in other chats, and everyone else's in this
one, are untouched: the wipe is as narrow as the conversation it belongs to, which is what keeps `/clear` in a group
from destroying context that is not the caller's. It deliberately leaves long-term memory and scheduled tasks
unchanged. The clear also advances that conversation's persisted history revision, which invalidates unanswered
choices created before it. The command goes through `AgentRunner.clearConversation` so it waits for the
conversation's turn lock; a turn already running would otherwise persist itself after the wipe. The persisted
semantic recap is deleted with the raw transcript.

## Forgetting a group

`/forget` is the owner's alone (`AccessPolicy.isOwner`) and only in their private chat; it exists where a
group log is kept. The command menu lists it only in that chat (`BotCommandScopeChat` for the owner's id), and
from anyone else, or from a group, it is logged and answered with nothing. `callback/ForgetMenuHandler.kt`
sends one message and edits it through three steps — the groups with a record
(`ChatErasure.recordedChats`, a group with only a diary, a memory or conversations left included, titles read with `getChat` or the id
where the bot is gone), how much to forget, a confirmation — carrying the state in the button data
(`forget:pick:<id>`, `forget:all:<id>`, `forget:yes-all:<id>`), so a restart loses nothing. `CallbackRouter`
checks the owner and the private chat on every press, and every press is answered once.

`ChatErasure` does the work: the log with its index and readings, the diary and the chat's polls, or with everything also the
group's memory and every person's conversation there (`ConversationRepository.clearChat`, revisions counted up
as `/clear` does); a turn running in the chat takes no lock here, but it read its revision when it started
(`revisionForTurn`, which makes the conversation's row if it has none, so a wipe has something to count on)
and `appendInteraction` stores nothing once the revision moved; with the log alone, the conversations stay but the
results of `GROUP_LOG_TOOLS` in them are emptied and their revision raised (`dropToolResults`), while a recap
written from such a result keeps its words; a diary entry being written meanwhile is not stored, since its log is
gone; the kept requests of the chat go
(`AgentRunner.forgetSentRequestsIn`), and scheduled tasks stay. The rows go with `secure_delete` on every
connection, the index is merged, and `Db.checkpoint` empties the WAL, so the file holds nothing of it — unless
a reader still holds part of the WAL then, which leaves that part to the next checkpoint and is logged as a
warning. Copies elsewhere keep it, which the report says.

## Sandbox at a glance

`/sandbox` bypasses the LLM and answers with the caller's own sandbox as the server
reports it: whether it is running and how many of their commands still are, the day its files go unless it is used
first, its snapshots with their notes, and their published site with its term. `SandboxClient.overviewReply` in
`telegram/SandboxOverview.kt` reads it through the same `SandboxClient` the tools use and only asks, so the command
never creates a sandbox for someone who has none; every date in the answer is the server's, and nothing here knows
how long anything is kept. The server gets eight seconds, because an ephemeral answer is refused after fifteen: past
that, or when it refuses, the answer is a canned apology rather than the server's sentence, which is written for the
model. A site the server will not report (it publishes nothing) leaves the rest of the answer standing. In a group
the answer is for the caller alone, like the task menu, and a plain command the bot may not answer privately gets
the same button (`own:sandbox`), whose press shows each presser their own sandbox. A sender that is no single person (an anonymous admin, a linked channel) has no sandbox
and is told so. The command exists only where `REGOLITH_URL` is set: without it `/sandbox` is not recognized, not in
the menu and not in the system prompt, and reaches the agent as any other text.

## Agent-created inline choices

`askWithButtons` enqueues a plain-text question plus two to ten answer buttons. Callback data carries the
intended user id, history revision, option index, and the id of the user message the question was asked about;
the labels remain in Telegram's message keyboard, while the current revision lives in `conversations`, so an
unanswered choice survives a bot restart but becomes unavailable after the conversation it was asked in is
cleared — a clear in another chat leaves it usable. `InlineChoiceHandler` verifies ownership and the revision,
atomically claims the message, replaces its keyboard with the selected label, answers the callback, and wraps
the question/selection as `<inline_choice>` for a queued `AgentRunner` turn. The question and its options are
persisted as assistant history.

The selection turn then runs as if it came from the message that started the exchange: that is what the answer
replies to, what a reaction lands on, and what a task created by the selection is anchored to when it fires. A
question asked by a turn with no message of its own (a selection answering an earlier question, a fired task)
carries no such origin, and its answer replies to the choice message instead.

A selection arrives as a callback with no message of its own, so an attachment the question was asked about
("edit this photo" → "which style?") would be gone by the time the answer runs. `AgentTurns` parks the turn's
`AttachedFile` in the handler whenever the turn queued a choice, under the message the question was about, so the
buttons of an earlier question do not act on a later one's file; the selection turn picks it back up and re-announces
it as `<attached_file>`.
