# Scheduled work

What runs on a clock rather than on a message: the task scheduler, maintenance and the agent's own follow-ups.
Part of the [architecture index](../architecture.md).

## Task scheduler

`scheduler/TaskScheduler.launchIn` polls the task store (`tasks/`) every 30 seconds. Due tasks run through
`AgentRunner.handleQueued` (waits for the user lock instead of bailing), each fire in a job of its own
(`common/runInOwnJob`): a fire is registered in `RunningTurns` under the conversation it belongs to, so
`/stop` and the stop button reach it like any turn, and without a job to be canceled the one they would end is
the scheduler's own loop. A stopped fire is not a failure — it is not retried, the chat gets the same
"stopped" notice a stopped turn does, and the recurrence moves on.

Fires are delivered through the `delivery/OutputDelivery` port, which is what keeps the Bot API client out of
`scheduler/`: it addresses a `Destination` (chat and optional topic), names the `UserRef` a DM-routed item
belongs to, and answers a `DeliveryOutcome`. Chat facts come the same way, through
`request/ChatProfileLookup`. A fire hands the runner a `TurnInput.ScheduledFire` — the task as written, its
recurrence, where it delivers and which attempt this is — and the runner writes the prompt from it. A task
runs with no incoming message behind it, so its `<message_context>` is rebuilt from what the task stored — the
chat, and who set it up — instead of the live chat flavor, title, and description a normal turn carries.

A follow-up the bot set itself (`selfInitiated`), in a group or a private chat, is dropped instead of fired
while its person's request to be left alone holds (`LeaveAloneRepository`): it is the one fire that writes to
them unasked, and a task they asked for fires as usual.

Tasks overdue beyond `TaskScheduler.MAX_LATENESS` (after downtime, or for a one-time task after time out of the chat)
get a "missed" notice and are advanced, or removed when nothing is left to fire, rather than fired. A follow-up of the
bot's own goes without the notice, since nobody is waiting for it. A failed run (`AgentResult.failed`, or a thrown
error) delivers nothing, so it is repeated up to `MAX_ATTEMPTS` times with a short backoff, the retry prompt telling
the agent that the earlier attempt delivered nothing and that what its tools changed stands; a failure the next
attempt would meet again (`AgentResult.failedForGood`: a refusal, a dead sign-in, a spent allowance) is not repeated.
A failed *delivery* is never repeated either, since part of the answer may already be in the chat, and a one-time task
whose chat turned the bot away before anything arrived (`DeliveryOutcome.Unreachable.begun`) is reported missed after
the return rather than run again; for the same reason a recurring task moves to its next slot once it has an answer,
before sending it, so a restart in the middle of the delivery does not run it again. Once the attempts are spent the
chat gets a "failed" notice.

A repeating task may carry a check (`ScheduledTask.check`, the `check` of `scheduleTask` and `editTask`): a
command the scheduler runs in the owner's sandbox (`SandboxClient.PersonSandbox.runToEnd`) before any turn, once
every other reason not to fire is ruled out. Exit code 0 with nothing printed moves the task to its next slot:
no model call, no history. Printed output starts the turn, which reads it in `<check_output>` ahead of the task;
a retry of that turn reuses it rather than running the check again. A script that fails (another exit code, or
`CHECK_TIMEOUT`) starts a turn as well, with what it printed and the request to repair it. Once it works, the same turn
does the task, so a daily one does not lose its day; when it cannot be made to work, whatever the cause, the turn says
so in the chat, at every such fire, since a broken check looks just like nothing new. The turn's word is not taken for
it: `TaskScheduler.fireRepair` runs the check once more afterward, and after a turn that said nothing a check that
still fails is told to the chat by a notice, and one that prints something starts the task's turn at once. The scheduler
counts a check's failures in a row and the turn is told how many and since when (`TurnInput.CheckFailure`); the count
is in memory alone, ended by a check that passes and started over by a restart or a command changed between fires; one
the repair turn itself rewrote goes on counting while it still fails. When the sandbox
did not run the command at all, the slot is skipped and the chat told so, each time; the reason is in the log. The
check's place in the queue is a
fire's, but it runs outside the conversation's turn, so `/stop` does not reach it; its time limit does. A one-time
task takes no check: one that found nothing would be gone.

A repeating task is paused after `MAX_FAILURES_IN_A_ROW` (three) failed fires in a row, and its chat told so, when the
fault is its own: a check that stays broken, or a request the model declines for its content (`AgentResult.declined`).
An outage of the model, the sandbox or the bot never pauses one, since it passes by itself and would leave everybody
resuming tasks by hand. These counts are in memory alone. A task paused this way starts from the beginning once
resumed; one paused by hand between two failures does not.

A fire that ends in `staySilent` is not stored in the history: nobody asked, and a task that fires often would
push its owner's own conversation out of it. For the same reason, once a turn has said that a check does not work, the
later fires that find it broken are not stored (`ScheduledFire.repeatsFailure`), the one that repairs it included. A
fire that ends blank without `staySilent` has failed (`AgentResult.failed`) and is tried again: nobody is waiting to
notice that nothing came.

A group task may deliver to its owner's private chat instead (`ScheduledTask.deliverPrivately`, set by
`scheduleTask` or `editTask`): it still belongs to its chat — it runs in that conversation and fires only
while the chat admits its owner — but the fire is an `AgentRequest` with `replyPrivately`, so the outbox
routes every output to the owner from the first one on, with no attribution line and without the group's
posting limits, and the missed, failed and stopped notices go the same way through
`OutputDelivery.notifyPrivately`. A private chat the owner never opened or has blocked comes back as
`DeliveryOutcome.PrivateChatClosed`: that task alone is paused and its chat is told once, since firing on
would repeat the notice at every slot. A task that is not private but whose turn chose
`replyInPrivateMessages` keeps its schedule, and its chat gets the notice an asking turn would. Either way the
task is advanced afterward — or deleted, when the recurrence has no fire left — so a persistent error cannot
re-fire it on every poll tick. A task that has fired for the last time is removed rather than kept switched
off: `/tasks` never listed one and nothing else reads one.

A tick reads every due task at once and hands them to a worker per conversation. Conversations fire side by side, at
most `MAX_PARALLEL_FIRES` at a time, so one person's long task does not make another's late, and a burst of tasks due
in the same minute leaves the rest of `MAX_CONCURRENT_TURNS` to people waiting for an answer. One conversation's
tasks go in order, and a conversation whose worker is still busy is passed over until a later tick. A task can
therefore wait behind a long fire, which leaves its owner time to pause, retime or delete it: each task is read again (`TasksRepository.findDue(id,
now)`) at the moment it would fire, by the clock of that moment rather than the tick's — judged late by the
tick's time, a task behind a long fire would be rescheduled to a slot already past and fire twice — and
skipped if it is no longer due, and the advance afterward is conditional on the fire time the run started
from, so a schedule its owner changed meanwhile is not overwritten. A stored row whose schedule or zone no
longer parses is named in the log and left due rather than fired on a guess.

A chat the bot cannot write to at all suspends all its active tasks through
`TasksRepository.pauseForChatAccess`. Either a membership update or an unreachable delivery outcome can
trigger the pause. An outcome from before the latest membership update cannot put the chat back on pause. The
scheduler sends a private notice only for each newly suspended group task whose output was configured for
private delivery. Suspended tasks stay visible in `/tasks` and count toward the per-user limit. When posting
rights return, `resumeAfterChatAccess` restores those tasks automatically, keeping future times and advancing
recurring schedules past elapsed slots. An expired one-time task comes back overdue, so the next tick runs it late or
reports it missed like any other.

A group made a supergroup refuses everything sent to its old id. Its tasks move to the new one as the change is
announced ([inbound](inbound.md#a-group-made-a-supergroup)); those of a change the bot never heard of stay suspended.

Not every return is announced: Telegram keeps an update for a day, and a group opened to its plain members again is no
change of the bot's own membership. So on the way up and every hour (`ACCESS_RECHECK_INTERVAL`) the scheduler asks
Telegram about each group with suspended tasks (`ChatMembership.canPost`), and a yes counts as a membership update
unless a real one, or a refused send, came while it asked. When the group has taken nothing since such a yes (a fire
that had nothing to send proves nothing) and
refuses a send, it is not asked about for `REFUSED_RECHECK_PAUSE`, so a wrong yes cannot buy a turn every hour. An
owner is told once of a pause after a refused send, not at every one. All of this is in memory alone. Private chats
are left out, having no membership to ask about.

A group task whose owner is no longer in the group (`request/ChatMembership`, asked of Telegram at every fire) is
paused and its owner told in private, or dropped when it is a follow-up of the bot's own: the allowlist admits a listed group's every member, and somebody removed
from it would go on reading it through their tasks. A question Telegram does not answer is no leave, and the
deployment's owner is exempt. Tasks belong to one person, so a shared account (an anonymous admin, a channel)
cannot make one, and an older one of theirs fires as nobody in particular.

A task whose owner and chat are outside `ALLOWED_IDS`, or on `BANNED_IDS`, is skipped the same way, ahead of
the lateness check, so losing access produces no "missed" notices either. Recurrence math lives in
`tasks/Recurrence.kt`. `MIN_INTERVAL` binds what repeats, and only as it is set: a stored task from when the
minimum was lower keeps its pace, and a one-time task may be due at any moment ahead.

## Whose task a fire is

In a group, a fire says whose task it is (`ScheduledTask.attribution`, written by `TelegramDelivery.deliver`); a
private chat, and a task delivering privately, gets nothing. A one-time task answers the message it was set up with,
which notifies its owner once and quotes what they asked; a recurring task stands alone from the start, since the same
old message quoted at every fire, notifying its owner every time, is what a feed posting every 40 minutes cannot
afford. Standing alone, from the start or once the one-time task's message is gone, the answer carries the
owner's button (`telegram/callback/TaskTagHandler`) under its last message that can take one: text or a single piece
of media, never an album, a sticker, a poll or a message with buttons of its own. Whatever found no place goes on a
short message of its own after the answer, named after the task's title.

`ScheduledTask.pingOwner`, set by the model when it schedules the task and changed through `editTask`, says whether a
group fire notifies its owner: true for a reminder, false for a task posting for the whole chat. The notification is a
mention on a character of no width before the answer's first words (`HiddenPing`), added as the item is sent, so
the transcript and the conversation keep the words as the model wrote them; with no words to carry it, the message of
its own does. A fire that chose silence, or whose whole answer went to the private chat, leaves the group alone,
the button included. A one-time task's reply notifies its owner whatever the flag says, and a private chat always
does, so the task tools report the flag only where it decides (the sending side is in
[delivery](delivery.md#whose-task-a-post-is)).

The button carries its owner and task in its callback data, so it still answers once the task is gone. Anyone else's
press gets an alert, in their own language: the task's number, its owner, how it repeats and when it runs next, or
that it is paused. The owner's press opens their task menu for that chat, seen by them alone, falling back to the same
alert where the client cannot show it.

## Maintenance

`infra/Maintenance` runs a pass of bounded deletes on the way up and every six hours after
that: conversations past `CONVERSATION_RETENTION_DAYS`, polls and widgets past their retention, and leave-alone
requests past their end. Each of these is also pruned where it is written, and that is enough for as long as
somebody keeps writing — the pass exists for what nobody writes to any more: a conversation the person left, a poll
never followed by another. Every step bounds its own work (a hundred conversations a round, the next round taking
the rest) and reports what it removed, and a step that throws leaves the others to run. `Main` wires the steps,
because two of them belong to `telegram/` and `infra/` may not know it. The group log and the diary are never
pruned ([group flows](groups.md)).

## Self-initiated follow-ups

`scheduleFollowUp` (`tools/tasks/FollowUpTools`) lets the agent set itself a single future turn when the conversation
gives it a reason to come back ("ask how the exam went"). It is the one scheduling tool that stays visible while the
rest wait behind the `scheduled_tasks` group: nobody asks to be checked on, so a tool the model would first have to
load for something nobody asked for is a tool it never calls. The system prompt names it as the one action that needs
no request. It is the same scheduler, store, and delivery path as `scheduleTask`, narrowed: one-time only, a limit of
its own (`MAX_FOLLOW_UPS_PER_USER`) so the agent cannot spend the user's task quota (one suspended by loss of access
or past its time is not counted, since its chat may never take the bot back), and a `self_initiated` flag on the row.
In a group it fires anchored to the message that prompted it, with no button: the bot picking up a conversation is not
a task anyone set. Only when that message is gone is the person mentioned, as a bare `@name` after the answer, which
is what notifies them. The user sees and cancels them through `/tasks` like any other task.
