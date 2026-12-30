# Vusan in a chat

How Vusan behaves with people, in private chats and in groups. None of it needs a setting unless a
section points to one in [the configuration](configuration.md).

## History and memory

History is kept per person **and per chat**, and holds only the exchanges Vusan took part in.
Someone active in a DM and two groups has three threads, each with its own recap.

- **What the model sees** — the last 40 interactions word for word, as many as fit the window; older
  ones are folded into a running recap.
- **`/clear`** — removes the transcript and recap of the chat it was sent in, for that person only.
  Memory and scheduled tasks stay.
- **Memory** — outlives `/clear`. Personal entries follow a person into every chat; group entries
  belong to the chat. Each holds up to twenty entries and drops the oldest past that. An entry is at
  most 500 characters; a longer one is refused rather than cut, so Vusan writes it again shorter.
- **Across chats** — what someone said in a DM is not replayed in a group, and two groups never see
  each other's exchanges, so asking Vusan to remember something is how it follows you everywhere. A
  person's [sandbox](sandbox.md) is shared across chats too.
- **Shared accounts** — an anonymous group admin or a linked channel gets no personal memory and no
  sandbox; the group's memory still applies.

## Scheduled tasks

The agent schedules tasks in three forms:

- **`once <datetime>`** — fires once, at any time ahead, even a minute from now, then is deleted.
- **`every <interval>`** — a fixed interval of at least 15 minutes, independent of time zone.
- **`cron <UNIX expr>`** — clock times, in the task's time zone, also at least 15 minutes apart.

How they run:

- **How many** — ten per person. The agent's own follow-ups ("ask how the exam went") have a limit
  of their own, three per person, and appear in `/tasks` where they can be canceled. One suspended
  because Vusan lost the group does not count toward it.
- **Watching for a change** — a repeating task can have a check: a small script in its owner's
  [sandbox](sandbox.md) that runs first, for up to two minutes. While it finds nothing new, Vusan is not
  started at all and the chat hears nothing; `/tasks` marks such a task with 🔎. Ask for it with something like "tell me when this page
  changes". If the script breaks, Vusan repairs it and goes on with the task in the same run. If it cannot,
  because the site refuses it for example, it says so at every run, and after three failures in a row the
  task is paused until the person resumes it in `/tasks`. If the sandbox is unavailable, the run is skipped and the chat is told, each time.
- **Missed runs** — a task that could not fire within an hour of its time, because Vusan was offline,
  is not run late: the chat gets a missed notice and the schedule moves on.
- **Access** — a task whose owner and chat both lost access does not fire. A recurring one skips
  those runs and resumes when access returns; a one-time one waits, or is reported missed if that is
  over an hour late.
- **Leaving a group** — when a task comes due and its owner is no longer in the group, the task pauses
  and its owner is told in private. If they come back, they resume it in `/tasks`. The bot's owner is
  exempt.
- **Who can have one** — a person. Anonymous admins and channels all post under shared accounts, so
  Vusan asks them to write from their own.
- **Private delivery** — a task made in a group can send what it produces to its owner's private chat
  instead; ask for it when setting the task up, or later. The task still belongs to the group and
  fires only while the group has access. If the owner has not opened a private chat with Vusan, the
  task pauses at its next run and the group is told once.
- **Removal from a group** — when Vusan loses posting access, it pauses the group's active tasks. It
  privately tells the owners of tasks configured for private delivery. When posting access returns, the
  tasks suspended for that reason resume automatically, at once, or after an hourly check of the group
  if Telegram never announced the return. Recurring tasks skip missed runs. A one-time reminder still
  runs up to an hour late, and past that, or when the group refused its answer, it is reported missed; a
  check-in Vusan planned by itself is then dropped without a word.
- **Whose task it is** — in a group, a recurring task's posts stand alone with a button under them naming
  its owner; pressing it tells anyone whose task it is and when it runs next, and gives the owner
  the buttons to pause or cancel it. A one-time reminder replies to the message that set it up. A
  task meant for its owner, such as a reminder, notifies them at every run, without a visible
  mention; a task posting for the whole chat, such as an article every hour, notifies nobody. Ask
  for either when setting the task up, or later.
- **`/tasks` in a group** — shows only the tasks its sender made in that chat, seen by them alone.
  When an older app sends the command so that Vusan cannot answer just its sender, the chat gets a
  button instead: whoever presses it sees their own tasks there, and nobody else does. `/sandbox`
  works the same way.

## Commands

None of them goes through the model.

| Command    | Where                    | What it does                                                                         |
|------------|--------------------------|--------------------------------------------------------------------------------------|
| `/start`   | anywhere                 | A short greeting.                                                                    |
| `/tasks`   | anywhere                 | Your scheduled tasks, with buttons to pause, resume or cancel each one.              |
| `/stop`    | anywhere                 | Ends your running answer, and the messages you sent while it was running.            |
| `/clear`   | anywhere                 | Removes your history and recap in this chat. Memory and tasks stay.                  |
| `/sandbox` | with a sandbox           | Your sandbox at a glance: running or not, until when it is kept, snapshots and site. |
| `/forget`  | the owner's private chat | Erases a group's log and diary, or everything about the group.                       |

In a group, `/tasks`, `/clear` and `/sandbox` answer only the person who sent them, and `/stop` stays
visible so the chat sees why Vusan went quiet.

## While it is busy

- **One person, one at a time** — one person's messages in a chat are answered in order, so a
  follow-up sent mid-answer starts with that answer already known. A voice message holds its place
  while it is transcribed. Up to three wait like that; the next is told to hold on.
- **An answer that broke off** — a request that failed or was stopped stays in the conversation with
  what was already done for it, so "try again" works. One refused for its content is not kept.
- **Many people** — past the limit on requests at once, people wait their turn with the usual typing
  indicator. Only when the queue is several times the limit does Vusan say it is overloaded.
- **Scheduled tasks** — always wait instead of being refused, since refusing one would skip the run.

## In a group

### What it hears

With the [group log](configuration.md#group-log) on, Vusan records every message it receives.

- **Every turn** — a group turn carries the last fifteen messages of the past hour.
- **How far back** — everything since Vusan started recording the group, kept for good. Asked about
  a date, it reads that day; a day too long to quote comes a page at a time, its diary entry first.
- **Long ranges** — when a range of several days is too big for the context, Vusan reads each past
  day in it from its [diary](configuration.md#diary) entry and quotes only the current day. A day
  with messages but no entry yet is named as such.
- **Searching** — asked whether, when or by whom something came up, Vusan searches every recorded
  message for its words, whatever the case, a word's beginning or several words at once, and quotes
  each match with the messages around it. Words edited away are still found.
- **Pointing at a message** — every line it reads carries the message's number and what it replied
  to, so Vusan can read the conversation around a message it found, answer as a reply to that
  message so a tap on the quote leads there, or, in a supergroup, give a link to it.
- **Files on request** — a voice message, video note, photo, video, sticker or document from the log
  is opened only when someone asks about it: then Vusan transcribes it, looks at it or reads it in
  the sandbox, and keeps what it heard or saw beside the message, so a later search finds it.
  Nothing is sent to a model as it arrives, except the newest photos an initiative look is shown.
  Files sent before Vusan began keeping them cannot be opened, and Telegram serves a bot only files
  up to its download limit.
- **What a row holds** — the text (up to 2,000 characters, 1,000 for a forwarded post), with the
  address of a link hidden behind words; sender and time; a short label for anything else
  (`🐤 UtyaDuck`, `0:14`, `report.pdf`); where a forward came from, what it replied to, its forum
  topic, and the text before an edit. Who joined or left, what was pinned and new names of the chat
  and its topics are recorded too. Vusan's own replies are recorded; replies sent to someone's DMs
  are not.
- **Forgetting** — only the bot's owner can erase it, with `/forget` in their private chat: either
  the group's log and diary, or everything about the group, its memory and every person's
  conversation with Vusan there included. With the first, conversations stay but lose what Vusan had
  read out of the log for them; a recap already written from it keeps its words. Scheduled tasks
  stay. Asking Vusan to forget does nothing, and `/clear` does not touch the log, since it belongs
  to the group, not to whoever ran the command.

### Answering without a mention

With [answering without a mention](configuration.md#answering-without-a-mention) on:

- **Names** — a name matches at the start of a word, in any case, so a grammatical ending still
  counts.
- **What is asked about** — a message that names Vusan, one from someone it is still answering, and
  any message within five minutes of its reply while that reply is among the last six lines.
- **What is skipped** — voice messages, stickers, forwards, commands, and messages from bots or
  channels. An edit counts only when it adds the name, within the same five minutes.
- **Limits** — at most twenty verdicts a minute per chat; past that, on an error or a verdict slower
  than five seconds, Vusan stays out.
- **While Vusan is busy** — a message that called it waits its turn like a mention. If the answer
  before already covered it, or it was for someone else, Vusan may stay silent.

### Speaking on its own

Most [looks](configuration.md#initiative) end in nothing, which is the point: it should feel like a
member of the chat, not a notification.

- **When it looks** — at a chat someone wrote in during the last fifteen minutes, after a random
  pause of twenty minutes to an hour, with at least three new messages since its last look or
  line. Not while it is answering someone there, and not within five minutes of its own last line.
- **What it may do** — nothing, one reaction, one short message — a joke on what was just said, an
  opinion, a question about someone who has gone quiet, once a day something from its own day — or one
  sticker from the chat's catalog.
- **What it sees** — the chat's recent lines, and the newest photos among the new ones, up to three
  a look; the group's title, description and what it was asked to remember about the group, but
  nobody's personal memory. It also sees what it wrote there unasked over the last three days, so
  as not to repeat itself. A video, a voice message or a link is only its label.
- **How often** — at most two lines a day per chat, at least ninety minutes apart, three stickers
  at least forty-five minutes apart, and eight reactions; no looks from one to eight in the morning.
  In a conversation, a sticker is never sent within ten minutes of its last one in that chat.
- **Telling it to stop** — it reads the chat first and stays out when someone asked it to be quiet.
- **Removal from a group** — initiative stops when Vusan loses posting access and becomes available
  again when Telegram reports that Vusan can post there.
- **After a restart** — the day's counts start over, and the first look waits one pause.
- **Forum groups** — a reply lands in that message's topic; a standalone line goes to General.

### One person alone

Somebody chatting with Vusan alone at four in the morning leaves the rest of the group a hundred
messages to scroll past at breakfast. So once Vusan has answered one person ten times in a row with
nobody else writing in that chat or topic, its tenth reply rounds things off and says it will pick up
later, and that person's next messages go unanswered.

The floor opens again as soon as anybody else writes in the chat, or after an hour without an answer
from Vusan. Scheduled tasks, initiative, commands and buttons are not affected. Private chats are
never limited, and neither is the owner.

### What the group allows

Before each turn Vusan reads what the group lets it post: a chat that forbids photos is never sent
one, one that forbids polls gets no poll tools, and slow mode makes the answer one message instead
of several Telegram would drop. A lookup that fails counts as unrestricted, so a
Telegram hiccup never strips tools. What a group admin can change is in
[Rights in a group](configuration.md#rights-in-a-group).

### Group settings and topics

Anyone in a group may ask Vusan to show the group's current photo or to start from it, to describe,
redraw or edit it, since any member can see it. Where Vusan is an admin with the right to, it changes
the group's photo, title or description, and
opens, renames, closes or reopens forum topics, but only when someone asks and only for someone who
could do it themselves. A member may ask to change the group's info where every member may (never in
a public group, where Telegram leaves that to admins) and to open a topic where every member may
open one; renaming, closing and reopening a topic take an admin who may manage topics. An anonymous
admin or a channel gets a refusal, since nobody's rights stand behind the request. A new topic can start with a message from Vusan in it, while the answer
to the request stays where it was asked. It never deletes a topic, as that takes every message in it
along.

## Widgets

Vusan can send a widget in a private chat: a small page drawn and run inside the message, such as a chart,
a game or a poll. Telegram does not take a bot's widget in a group yet, so one asked for in a group goes to
the asker's DMs, and a widget cannot be forwarded. Apps that do not draw widgets show only its caption.
What a press inside it does was chosen when it was sent:

- **Nothing reaches Vusan** — a calculator, a chart or a game played alone keeps everything in the widget.
- **A poll that counts itself** — each person holds one choice, a new press replaces it and the same press
  takes it back. Anyone who sees the widget can vote, people Vusan does not answer included, since counting
  needs no model; a poll posted again counts into the same tally.
- **Played against Vusan** — a press is that person's next turn, answered by changing what the widget
  shows; only people Vusan answers, and one press at a time per person.

Vusan remembers its widgets for 90 days; after that a press in one is answered with nothing.

## Leaving someone alone

Anyone can tell Vusan not to write to them — «leave me alone», «stop writing to me» — and it keeps to
that in the chat it was said in: until the end of the day and for at least twelve hours, or for as
long as they asked, up to a week. Meanwhile nothing of its own reaches them: no reactions to their
messages, no unprompted replies, no follow-ups on their lines, and planned check-ins are dropped. In a
private chat, the check-ins are what stops.

- **Talking to it anyway** — a message they send it themselves is answered as usual.
- **Lifting it** — «you can write to me again» ends the request early. It survives a restart.
- **Silence as an answer** — told to be quiet, or insulted, Vusan may also answer with nothing at
  all, and the next message from that person is read knowing it was asked to be quiet.

## Banned people

A [banned](configuration.md#who-vusan-answers) person gets no reply, dead buttons, nothing in the
group log and no stickers learned; their tasks stay in place but do not fire. Lifting the ban
restores all of it.
