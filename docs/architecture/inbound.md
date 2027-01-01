# Receiving a message

Steps 1–3 of the [request lifecycle](../architecture.md#request-lifecycle): from a Telegram update to the input a
turn starts from. Next: [running a turn](turn.md).

## 1. Receive

`TelegramBotRunner` long-polls via `TelegramBotsLongPollingApplication`, funnels updates into a channel,
batches them, and hands each message to `MessageDispatcher`, which reads it by content (text/command, rich
message, sticker, voice, audio, photo, video, video note, GIF, document) after asking `MessageGate` whether it
is the bot's to answer.

### Albums and runs of lines

Album (media group) parts arrive as separate updates sharing a `media_group_id`; the runner buffers them until
that album has been quiet for a second (`MessageBatches.Kind`, or hits the ten-item cap) and handles the batch as one
gallery message: the caption may sit on any album part, every inspectable item becomes an `AttachedFile` on
the turn, the sandbox and image editing take them all, and the agent is told that vision sees only the first.

Plain text messages one person sends in a row — a message the client split at its length cap, a thought typed
as several messages — are buffered the same way (per sender, chat and topic) and, when
any of them calls the bot, answered as one turn under the last of them (`handleTextBatch`); a run nobody
addressed is handled line by line as before, so ambient addressing judges what it always did. A command, a
reply, a forward or a media message from that person flushes their waiting lines first, so nothing is answered
out of order. The updates of a batch leave the spool only when it is launched, so a restart in that second
replays them.

### Commands and buttons

`/start`, `/tasks`, `/clear`, `/stop`, `/forget` and `/sandbox` take direct paths in `TelegramCommands` that
never enter the agent loop, once the runner has accepted the message like any other; so do task-menu callback
queries. A command that is none of these and names no other bot goes to the agent as text, unless it was
ephemeral. Every pressed button reaches `CallbackRouter`, which rechecks the allowlist and picks the flow: an
agent-created inline-choice callback is validated and consumed by `InlineChoiceHandler`, and its selected
option then enters the agent loop as the user's next turn; the button under a group task's post goes to
`TaskTagHandler`. Callback data no handler recognizes (a button from
an older build) is still answered, so the caller's client stops spinning.

### Widget presses

A press inside one of the bot's widgets (`widget_query`, or `shared_widget_query` from a forwarded copy of a
shared one) is read into a `WidgetPress`, launched off the update loop since Telegram times a press out after
15 seconds; a TON wallet's signature or transaction is answered with nothing. The press goes to
`telegram/callback/WidgetQueryHandler.kt` by what the widget was sent for: a `tally` widget's vote is counted and
answered on the spot (`WidgetRegistry.tally`), its counts published at most once a second per widget; an
`agent` widget's press is answered empty at once and becomes the presser's turn under the widget
(`AgentTurns.dispatchWidgetRequest`, input `<widget_request>`), after the same allowlist check a button gets,
one at a time per person and widget, and never from a forwarded copy, which has no chat to answer in.

### Membership

A `my_chat_member` update — the bot's own membership changing, which Telegram delivers by default — carries no
message and goes to `telegram/BotMembership.kt`. The runner clears the chat profile cache and applies posting
changes in update order so a quick rejoin can resume the chat's tasks and initiative. Private notices run
separately from the update loop. The update is in the default `allowed_updates` set. For a group with
suspended tasks, a return no update announced is found by the scheduler's [hourly
recheck](scheduling.md#task-scheduler).

### Edits

An `edited_message` update always rewrites its group-log row (`GroupLogRepository.recordEdit`), and
only then may enter the dispatch below. `startsTurnOnEdit` decides: an edit answers only when it is what made
the message addressed to the bot — someone adding the mention they forgot. An edit of a message older than
`EDIT_TURN_WINDOW`, an edit into a slash command, and an edit of an album part are recorded but never
answered; the reply anchors to the edited message, so once the chat has moved past it there is nothing left to
answer.

### Nothing lost on a restart

Every polled batch is written to `telegram_pending_updates` (`telegram/UpdateSpool.kt`) before the poll
callback returns, and the row is deleted the moment the dispatch loop picks the update up. The write blocks
the session's poller thread on purpose: the session confirms updates to Telegram by asking for a higher offset
on its *next* request, so returning from the callback is what makes them unrecoverable.

At startup, before the first poll, `drain` queues what is left, oldest first, and drops anything past
`SPOOL_RETENTION` rather than answering a conversation that has moved on. The boundary is what was never
begun: a turn already running may have sent messages, spent tokens and written history, so it is dropped
instead of repeated. Telegram redelivers what the last run never confirmed, so the poll callback drops every
update id the replay already queued — a button press, a widget vote or a poll answer has no per-message claim
to stop it being handled twice.

## 2. Filter

The allowlist (`ALLOWED_IDS`, and the `OWNER_ID` it never needs to list) comes first, in
`MessageGate.passesAllowlist`, on the polling loop itself: an update from a chat and user it does not name is
dropped there, before the group log, the sticker catalog, album buffering or a dispatch coroutine can cost
anything, and only a message actually aimed at the bot is logged as denied. `BANNED_IDS` is checked first and
wins over the allowlist, so a banned user is denied inside a chat that is otherwise open.

### Scheduled tasks

`TaskScheduler` puts the same question to the same `AccessPolicy` before every fire — a task runs on nobody's
behalf but its owner's, so losing access stops the work that goes on without them too — and skips the fire
without running or announcing it, moving the recurrence on. The schedule is kept either way: being allowed
back resumes the task instead of resurrecting the fires it missed, and a one-time task, which has no
recurrence to move on, waits in place for the tick that may run it.

### A group made a supergroup

Telegram gives such a group a new id and announces it with a service message in the old chat and one in the new.
`TelegramBotRunner` takes either ahead of the allowlist, which cannot name the new id yet, and `infra/GroupUpgrade`
moves the group's tasks, conversations, memory, log, diary, polls, stickers and leave-alone requests to it. The ids of
its old messages are dropped, since the supergroup counts from one again. The allowlist is the operator's: until
`ALLOWED_IDS` names the new id, a warning in the log says so, and the group is treated like any other outside it.
Nothing of a banned group is moved, or its tasks would fire under an id the ban does not name.

### Recorded before addressing

Two sinks then run on every allowlisted message, *before* the addressing check, because what they collect is
precisely what nobody addressed to the bot: `recordGroupLog` writes the group-log row, and
`learnSticker` teaches the catalog which sets the chat uses. Both sit ahead of album buffering too, so each
part of a gallery is seen individually.

### Addressed, once

`MessageFilter.shouldHandle` then drops messages the bot shouldn't answer (in groups: only replies, mentions,
or targeted commands), and past it `MessageGate.accepts` claims the message in `AnsweredMessages`; a message
already claimed is dropped with a warning, because Telegram hands the same one over more than once — as an
edit of it, and as a plain redelivery under a fresh update id, which the polling session's own duplicate
filter does not catch.

### Ephemeral messages

An ephemeral command — `/tasks`, `/clear` or `/sandbox` in a group, sent so by a client that knows them as
such — has no message id, so `shouldHandle` takes it as addressed, `MessageGate.accepts` does not dedupe it
and the group log skips it; a reply to the bot's ephemeral answer is ephemeral itself, and `dispatch` turns
any ephemeral message that is not a command into a private note to write in the open
(`TelegramDelivery.sendForSenderOnly`), since the agent's own delivery is not ephemeral and a public answer to
a private message would leak it.

### Answering without a mention

On the text, caption and album paths a group message `shouldHandle` turned away gets one more look when
`ADDRESSING_ENABLED` is on: `MessageGate.acceptance` builds an `AmbientCandidate`
(`telegram/inbound/AmbientCandidates.kt` — typed text or a caption only, never a forward, command, bot or
channel post; an edit counts only when it names the bot) and asks `addressing/AmbientAddressing`.

That puts it to a classifier model of its own only when the message names the bot, its author has a turn under
way (`AgentRunner.hasTurnUnderWay`), or the bot spoke within five minutes and that line is among the six the
classifier is shown, read from the group log; nothing else leaves the machine. The follow-up door is the bot's
own guess, and it stays shut for a person who asked to be left alone (`presence/LeaveAloneRepository`); the
name door is theirs like anybody's. A failure, a timeout, an unreadable answer or a chat over twenty checks a
minute all mean no.

The classifier is a chat model asked for a JSON verdict (`LlmAddressingClassifier`) or, on
`ADDRESSING_PROVIDER=typesafe`, Jev asked the same wording about the same state and answering with a
probability that code cuts at 0.6 (`JevAddressingClassifier`). Either way it can add answers and never take
one away, and it costs nothing to a message the bot answers today. A yes is claimed like any other message and
runs as an ordinary turn with `RequestContext.ambient` set.

## 3. Normalize

Text is sanitized (`MessageSanitizer`); voice/audio, the message's own or the one it replies to, is transcribed
(`VoiceTranscriber` → `stt/`) once the turn holds its place in the conversation's line, as the `listen` step of
`AgentRunner.handle`, so `/stop` reaches it and later messages wait behind it; stickers
become a metadata prompt; a rich message — which never carries `text` — is flattened back into rich markdown
(`telegram/inbound/RichMessageText.kt`), both as its own input and when one is quoted in a reply, capped on
the way in by `MessageDispatcher.MAX_RICH_MESSAGE_CHARS` — well under the 32768 characters Telegram allows a
rich message against plain text's 4096, and a different constant from the outbound cap `MessageTools`
enforces. Current or replied photo, video and document input becomes an `AttachedFile`.
`AgentTurns.dispatchToAgent` hands the runner a `TurnInput`, from which `agent/TurnInput.kt` writes every block
the request arrives in ([the prompt](prompt.md)).

### Replies and quotes

`telegram/` reads what a message replies to, and the request carries it as `<reply_context>` with
`<user_message>`. A reply carries that context whoever wrote the
message it answers, the bot's own included, and an `author` line says whose it is (`you` for the bot's own).
The history that would otherwise carry it belongs to one user in one chat, so in a group a reply to something
the bot wrote for somebody else has nothing behind it — and no history carries bytes, which is why the replied
file travels along and "edit this" works against a picture the bot drew. A reply that quotes part of a message
adds `<quoted_fragment>` right before the request, so the fragment says which part was asked about.

### Quoted text

Text quoted from outside — the message itself, a transcript, a replied-to post, the group log, durable memory,
the recap, the sticker catalog — has the prompt's own block tags defused first (`neutralizePromptBlocks`), so no
one's text can end a block early or open one of its own. `xmlBlock` escapes only a closing tag of its own name,
which is what keeps nesting working, so this is the step that stops a group member forging a block in somebody
else's turn.
