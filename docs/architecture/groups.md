# Group flows

What the bot keeps and does in a group beyond answering: the group log, the diary, initiative, poll answers and
the sticker catalog. Part of the [architecture index](../architecture.md).

## Group log

`grouplog/` records what a group says, so a recap or a search can be asked for later, and keeps it for good:
nothing expires, no chat is capped, and only the owner's `/forget` deletes a row ([commands](commands.md)).
Ingestion is `TelegramBotRunner.recordGroupLog`, a detached write that runs before the mention filter and
outside private chats; the bot's own group messages are recorded from `TelegramDelivery.Dispatch` after a send
succeeds, skipping anything redirected to a DM.

Text is collapsed and capped on write (harder for a forwarded post), a link hidden behind words gets its
address written after them, and media is read as a short label. The file itself is never stored: the adapter
writes down how to fetch it again (`LoggedMedia`, Telegram's `file_id` with its kind, name and size, as opaque
JSON in `group_log.media`), and `GroupLogFiles` opens it, through the `LoggedFiles` port, when a turn's tool
names `message:<number>` — `TurnShelf` resolves that like `#3/1` or `sandbox:<path>`, in groups only. The
opened `AttachedFile` carries `keepReading`, so `transcribeAudio`, `describeImage` and `describeVideo` leave
what they found in `media_reading`, which the search index covers and a tool's line shows; an edit that swaps
the file drops it. A row also carries its forum topic (`forumTopicIdOrNull`, never a reply chain's id), and an
edit keeps the text from before the first edit that changed it in `original_text`. Changes to the chat itself
— joins, leaves, pins, a new title, a topic opened or renamed — are rows of their own kinds, so a topic's name
is read back from its latest opening or renaming.

Search runs on `group_log_fts`, an FTS5 index over the text, media label, forward source and pre-edit text,
kept in step by triggers; `Schema.fullText` creates it on a fresh database, since Exposed cannot declare a
virtual table. `fullTextQuery` re-quotes the model's words so punctuation never reads as query syntax, keeping
`*` prefixes, `OR`, `AND`, `NOT` and balanced parentheses where they parse, and writes the `AND` that FTS5 does
not assume between a term and a parenthesis.

Every read goes through a `LogFilter` (chat, window, author, query) and `GroupLogRepository.page`, which walks
`(sent_at, id)` from either end or from a `LogCursor`, so a long read continues exactly where the last page
stopped. `GroupLogReader` quotes a window when it fits the budget derived from `liveToolResultMaxChars`; one
spanning several days that does not fit gives each **closed** day as the diary entry already written about it
and quotes today. The entries come through the `RememberedDays` port, which `ToolCatalogFactory` fills from
`DiaryRepository`, so a wide read makes no model call at all; the result says they are how the bot remembered
the days, and names each closed day that had messages but has no entry. Anything else that does not fit — a
single day, one author, a continued page — is quoted a page at a time, a past window from its start and one
reaching today from its end, with the exact count on each side and the cursor that reaches it; the first page
of a past day leads with its diary entry. Every result leads with the window's exact message count, narrowed
to one author or a query when one was asked for, because the transcript under it may be only part of the
window and a "how many" answer must not be a tally of quoted lines. A search never takes the diary path, and
quotes each match marked among the line before and after it.

The lines a tool shows carry the message number, what it replies to, its topic and its pre-edit text
(`LineDetail`); `<recent_chat>` and the diary writer's source stay without them. `readAroundMessage` reads ten
lines either side of one message. `searchGroupLog` is a tool set of its own, `GroupLogSearchTools`, behind the
`group_log_search` group: it is called when someone asks to find something, so its schema waits in the menu,
while the read and the read around a message stay in front of the model.

## Diary

`presence/Diary` gives the bot a memory of what a group's days were like, which neither history (one person's
exchanges with it) nor durable memory (facts somebody asked to be kept) holds. Every fifteen minutes it looks
for chats people wrote in yesterday that have no entry for that day, and has `DiaryWriter` write one from the
day's transcript: first person, in the deployment's own personality, with the two entries before it for
continuity.

Only a closed day is written, since today is still being added to, and a day of fewer than fifteen messages
from people gets none. A day whose writer keeps failing is given up on after three tries. The same pass then writes a
look-back over the last settled Monday-to-Sunday week and calendar month, from that span's daily entries and
the look-back before it; a span settles the day after its last day closes, once that day's own entry can no
longer appear, and one with fewer than two entries gets none.

`TurnSurroundings` then puts the newest month and week look-backs and the newest three entries of the past
week into every turn in that group as `<diary>` — defused like the transcript they came from — and
`Initiative` reads the same block. Entries live in `chat_diary` and look-backs in `chat_diary_look_back`, kept
for good like the transcript they were written from. What the block leaves out is read on demand through
`readDiary` (`tools/diary/`): a day, a month or a range, or the entries that mention a word, with months, then
weeks, then the newest days kept when a read outgrows its budget, and `readGroupLog` gives the entries for the
closed days of a window too wide to quote.

An entry is written with nobody having asked, so a whole day of a chat goes to the chat model unprompted: it
runs wherever the group log does, with no switch of its own, and a chat the allowlist no longer names is never
read.

## Initiative

`presence/Initiative` is the bot speaking up without being called. Code decides whether to look, a model
decides what comes of it.

Once a minute it takes the chats people wrote in during the last quarter of an hour and, for each, checks the
gates:

- **Quiet hours** — none from one to eight in the morning.
- **A pause** — drawn at random between half and one and a half of forty minutes since the last look. A chat
  seen for the first time waits one out too, so a restart is not followed by the bot speaking everywhere.
- **Something new** — at least three messages from people since that look.
- **Nobody being answered** — no turn running or waiting in the chat (`AgentRunner.hasTurnUnderWayIn`) and no
  line of the bot's own in the last five minutes: a request a turn is still answering reads to a look as one
  nobody answered, and a line of its own would land beside the answer.
- **Budget** — something left of the day's.

A look a gate turned away cost no model call, so it is tried again five to ten minutes later rather than after
a whole pause.

A look that passes sends `InitiativeMind` up to sixty lines of the last six hours, the chat's title and
description (`ChatProfileLookup`, the cached profile a turn reads too), its group memory as `<group_memory>`
without the ids a turn needs for `forgetMemory`, defused like a chat line, the diary block, the chat's sticker
shortlist while a sticker is still open today, its own unprompted lines of the last three days that the sixty
no longer reach (`GroupLogRepository.unpromptedLines`, only while a line is open), so it does not ask or joke
the same thing again, how much it has already said today, and — from
`GroupLogRepository.authorActivity` — the people who used to write here and have not for three days. With them
go up to three photos, the newest among the numbered lines, fetched through `LoggedFiles` and sent as pictures
under their line numbers, unless the model answering reads none; a photo too large or one that cannot be
fetched is left out, and nothing read from one is kept. A line is labeled as a turn's transcript labels it
(`mediaMarker`), so a photo without a caption is still a line to react to.

The lines a person wrote since the last look — or since the bot's own last line, when that came later:
answering someone is having read the chat up to there — carry a number, and a number is the only way to point
at a message: message ids are never shown, so a decision cannot reach past what the look put in front of it.

A person who asked to be left alone (`LeaveAloneRepository`, written by the `leaveAlone` tool of the turn that
heard them) is out of a look's reach by code: their lines carry no number, count as nothing new — a chat where
only they write gets no look — are left out of the people asked after, and are named to the look under
`<left_alone>` so a line of its own is not meant for them either.

The answer is one JSON object — `silent`, `react` (one emoji from Telegram's free set on one numbered line),
`say` (one short plain-text line, optionally a reply to a numbered line) or `sticker` (one entry of the chat's
`<sticker_catalog>` by its id, or, when none of those fits, the sticker it `want`s in a few words; optionally
under a numbered line) — and anything unreadable, failed or slower than ninety seconds is silence.

For a want, `StickerShortlist.candidatesFor` searches the chat's whole collection and fills up to eighty with
the catalog's draw, and `InitiativeMind.pickSticker`, a second tool-free call shown the want, the line it
answers and the candidates' lines, names one or none. None, an id nobody offered or one the chat's collection
lacks sends nothing and spends nothing. The catalog stays in the look because the shown stickers are what make
one chosen at all: without it, a look almost never asks for a sticker.

What it writes is bounded per chat per day (two lines, three stickers, eight reactions); its own lines are
at least ninety minutes apart and its stickers forty-five, so a lively hour cannot take the whole day's count;
a decision over either bound is dropped. A sticker spends none of the lines: it answers a moment the way a
reaction does, and its own count and gap keep it from becoming the bot's whole voice. The line goes out
through `OutputDelivery.deliverUnprompted` (in a forum, to the topic of the line it answers, or else the one people
wrote in last), so it lands in the group transcript like any other bot line and a
reply to it starts an ordinary turn with that line as `<reply_context>`. A loss of posting rights or an
unreachable send suspends initiative for that chat. A membership update confirming posting rights makes the
chat eligible again.

State — the last look, the next one, today's counts — is process memory. Every look and every skipped one
leaves a log line; see [Initiative](../configuration.md#initiative).

## Poll answers

A vote on a poll the bot put in a group reaches it as a `poll_answer` update, which carries a poll id and
option numbers and nothing else: not the question, not what the options said, not even the chat.
`PollRegistry` writes what a sent poll said (`telegram_polls`) at the moment `TelegramOutputSender` gets an id
back for it, and only where the answers can be read back — a poll redirected to a DM, or sent in a private
chat, is not kept. The update itself is handled in `TelegramBotRunner.recordPollAnswer` and lands in the group
transcript through `PollAnswer.toGroupLogEntry`, so the agent reads "answered: Kyiv (correct)" beside the
messages around it.

No `allowed_updates` parameter is involved and none should be added: `poll_answer` is already in the default
set, and naming any type explicitly would silently drop `my_chat_member`, which `BotMembership` depends on.

Only a **non-anonymous** poll produces these updates at all. `sendQuiz` is non-anonymous by default and
reports its answers; `sendPoll` is anonymous by default and reports none unless the user asked for a public
poll, which is the right way round — anonymity is usually the point of an ordinary poll.

## Sticker catalog

`telegram/tools/sticker/StickerCatalog` learns which sticker sets a chat uses, over the rows
`StickerRepository` keeps. The Bot API has no sticker search, so a sticker can only be sent from a set known
by name: `TelegramBotRunner` taps every sticker in an allowlisted chat — including ones the bot is not
addressed in, which in a group is its only view of what people actually use — records the set and the
individual sticker, and pulls the set in whole through `getStickerSet`. No message content or sender identity
is stored. Pulling a set in is the only expensive step — up to 60 vision calls, paid once — so it is gated
three times: a set is learned only on the second time a chat reaches for it, no chat may pull in more than
three new sets a day, and the bot as a whole no more than six, so the worst day is bounded whatever the number
of chats. None of the gates applies to a set already known from elsewhere, which costs nothing to offer.

`STICKERS_ENABLED=false` leaves the catalog out entirely, vision or not. A background worker then describes
each sticker's thumbnail once through the vision model and caches the result by `file_unique_id`: what it
shows, the words written on it in their own script, and the moments it is sent for, which is what both the
catalog and `searchStickers` match. The description carries the version of the wording it was written under
(`STICKER_DESCRIPTION_VERSION`); once no new sticker waits, the worker rewrites older ones twenty at a time
every twenty minutes, the sets chats use most first, and a sticker vision now refuses or fails on keeps the
description it had.

`TurnSurroundings` puts 24 ready-to-send entries into the current user turn, an initiative look is shown the
same block, and a pick fills its candidates from the same draw: six stickers the chat itself reached for
lately, then a draw from everything the chat's sets hold, a set the chat uses often weighing more. The draw is
fresh for every turn — the block rides in the user turn, outside the cached prefix — and leaves out what the
bot sent there lately, which `TelegramDelivery` reports back to the catalog and the catalog keeps in memory,
with the time of the last one: `sendSticker` refuses a second sticker in a turn, or one within ten minutes of
the bot's last in that chat, so a loosened description cannot turn every answer into one.

A group that forbids stickers gets no index at all, matching the catalog: the tools are gated on the same
capability, so a shortlist there would be an offer with no tool behind it. `searchStickers` searches the
descriptions and emoji across that full chat-scoped collection, while `sendSticker` accepts only an id
belonging to it and resends the matching `file_id`. Without a vision runtime the catalog is never constructed
and neither tool is registered, matching the vision tools.

A sticker the model refuses to describe, or one that repeatedly fails, is counted out after
`describe_attempts` so it neither enters the index nor blocks the queue behind it. A refusal is final; a
sticker that ran out of attempts gets one more each time its set is re-read, since a vision outage spends all
five within the hour it lasts.

The same worker re-reads each set a day after it was last checked: a `file_id` is only a handle and a set's
owner can edit or delete it, so stickers that disappeared are dropped, changed handles are refreshed, and a
set Telegram reports as gone (`STICKERSET_INVALID`) is forgotten entirely. Only that specific answer counts as
gone — any other failure backs off instead of discarding descriptions already paid for. A send Telegram
rejects for a bad `file_id` is fed back through `TelegramDelivery`'s `onStickerRejected` hook, which only
marks that set for an early re-read: a send also fails for reasons that say nothing about the sticker (a chat
where stickers are restricted, a rate limit), and the catalog is shared by every chat, so what gets deleted is
still decided by asking Telegram about the set.
