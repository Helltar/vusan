# Delivery

Step 7 of the [request lifecycle](../architecture.md#request-lifecycle): how a turn's outbox reaches the chat.
Before it: [running a turn](turn.md).

`TelegramDelivery.answer` routes each `BotOutput` to the chat, or to the user's private chat when a tool asked for
it, anchoring replies to the original message. Text queued with `sendMessage(replyTo = …)` carries its own anchor
(`OutboxItem.replyTo`), a message of the chat the model found in the group log, and hangs under that message
instead; it is a bubble of its own, never merged with text under another anchor, and a redirect to the private chat
drops it. `BotOutbox.useDirectMessages()` sends to the private chat what is queued after it, not what came before,
and a reaction is never redirected.

## Live progress

An indicator runs through the whole turn (`telegram/TelegramProgress.kt`, `withLiveProgress`). The loop reads
the `ToolActivity` each tool it is about to run declares (`@Activity` beside its `@Tool`,
`tools/ToolActivity.kt`), and the Telegram layer renders it two ways: as a chat action (`chatActionFor`, e.g.
`upload_photo` while an image generates) and, once there is something to name, as the turn's status message
(`telegram/TurnStatus.kt`, the words of `Messages.progressLabel` behind an emoji per activity). Only one is on
screen — both announce the same turn — so the action carries the turn until the status message lands and then
stands down, and it keeps the turn to itself when there is no status. A tool too fast to read a caption for is
left unmapped and reads as `null`: plain `typing`, and nothing named.

During delivery each item is still preceded by the action matching its own content (`botActionFor`). A turn
with nothing to show for a while — one that joins the person's line behind a running turn, or one in a
slow-mode chat, where no bubble opens for an activity — marks its message as received with a 👀 reaction the
moment it is admitted (`TurnStatus.acknowledge`) and takes it off when the status closes; the reply, and any
reaction the model chose, land after that.

## The status message

One silent message per turn, the same in every kind of chat, carrying the running line and a stop button.
Telegram's own surface for a generating agent, `sendMessageDraft`, is accepted for **private chats only**, so
it could never be half of this; an ordinary message is what a group can have too. It opens lazily — on a named
activity that has outlasted its grace, or the moment `announcePlan` says something — and, unlike a draft or a
chat action, it does not expire, so it is written only when something actually changes.

The grace is per activity (`statusGraceFor`), and it is what decides which turns become a progress UI at all:
a job the user waits through — a search, a build, a download, a drawing — earns a message after `JOB_GRACE`,
while an activity that is part of the exchange, vision on a photo or `sendMessage` itself, waits
`CONVERSATION_GRACE` and in a normal turn never opens one, leaving the chat action to say the same thing the
way a person typing does. The clock runs from the start of the turn, so a run of quick searches adds up. Once
a message is open every activity fills it, light or not, since naming the next step is the edit it would make
anyway (`showActivity`'s `mayOpen`). Its writes are `NonCancellable`, because a send canceled in flight can
still have created the message, leaving a bubble whose id nobody holds.

Its body is block by block (`statusMessageText`): the plan, the steps already done folded into an expandable
quote, then, after a blank line, the running line under the activity's icon. A private chat's bubble quotes
nothing, since there is only the one conversation; a group's quotes the message it answers. `finish` deletes
it, or, when the model put its own words in it, leaves those words over every step, folded, under how long the
turn took and, when any of it ran on the fallback, which model answered (`recordText`; the usual one goes
unnamed, so a name there is news), without the running line and without the button; either way that happens in
`withLiveProgress`'s `finally`, so a turn canceled by `/stop` still takes its bubble off the screen. In a
slow-mode group the bot's messages are rationed, so an activity alone never opens one — only words the model
chose to send do.

## The interface's icons

Each activity has a looping monochrome animation before its running line, a finished step a check, and the
stop button and the task menu's buttons monochrome icons, all custom emoji from the public pack
`vusan_ui_by_VusanAgent` (`InterfaceIcons`, which holds their ids and the plain emoji each falls back to; the
texts in `i18n/Messages` carry no icon).

A bot may send custom emoji only while its owner has Telegram Premium, and nothing says so up front: without
it Telegram keeps the plain emoji in a text and drops the entity, while a button's icon vanishes leaving the
bare word, with nothing in the answer to show it. So the first status carrying a custom emoji settles it for
the process (`InterfaceIcons.learnFrom` reads the sent or edited message): until then buttons keep their plain
emoji, and if the entity was dropped, everything stays plain — the activity's colored emoji with an ellipsis
after the line, ✓ for a step, ⏹, ⏸, ▶️, 🗑 — until a restart. A status that loses its markup to broken HTML in
a plan draws them plain too, its steps as plain lines. The pack is shared by every deployment, so an icon in
it is never deleted; a redrawn one goes in beside it under a new id.

## Announcing a plan before the work

Every output a tool produces is queued and delivered when the turn is over, which for a long turn means the
plan arrives after the thing it planned. `announcePlan` (`MessageTools`) is the way out: it writes into the
live status through `TurnNarrator` — a neutral interface in `tools/`, so no Telegram type reaches it — and
then records the text in the outbox as an already `delivered` `OutboxItem`.

Delivery skips such an item instead of sending it twice, and the history carries it like any other assistant
text. Its transcript row is written the moment the words are in the chat — `TurnStatus` reports them and
`AgentTurns` hands them to `TelegramDelivery.recordPostedMidTurn` — not by delivery: stamped at the end, the
row would sit after messages written while the work ran, and a turn queued behind this one reads the
transcript before that delivery is over. One announcement per turn (`BotOutbox.hasAnnounced`): a second would
rewrite what the user has already read. A turn with no live status — a scheduled run — queues the words with
the rest of the reply instead.

## A result worth reading early

`sendMessageNow` (`MessageTools`) posts a message of its own through
`TurnNarrator.send`, which stays in the chat. The old bubble keeps only the plan, closed the way `finish` closes
it (or is deleted when it held no plan), and a new one under the newest message carries the running line and the
button, so the chat reads plan, progress, status in that order; in slow mode the running line alone opens no new
one. It is recorded as a delivered item that is an answer rather than an announcement
(`BotOutbox.hasAnswered`), so the turn owes no further delivery, and reaches the transcript the same way the plan
does; a few per turn, and queued like any text when
nobody is watching.

## HTML and its fallbacks

Text and captions go out with Telegram's `HTML` parse mode; `agent/SystemPrompt.kt`
instructs the agent to use only the supported tags and escape `<`/`>`/`&`. Models still slip in `<br>`, and
cheaper ones answer in Markdown code anyway, so `TelegramSendFallbacks` repairs what maps onto HTML one to one
before the send: `<br>`-style tags become real newlines, a fenced block becomes `<pre>` and a backticked span
`<code>`, with bare `<`/`>`/`&` escaped inside, and a `<` that opens none of the tags Telegram takes is escaped
wherever it stands (`a < b`, `<-` in a listing, `<h1>`) — a message that would have gone out with literal
backticks, or been rejected whole, arrives formatted. What is left to reject is mostly a tag never closed. Rejected reply text is re-sent as a `message.html` document (`telegram/delivery/HtmlReplyDocument.kt` — a
standalone, responsive, light/dark page with a no-script CSP) so the formatting still arrives; a rejected caption
resends the media captionless and delivers the caption the same way, a failure there never sending the media again; localized notices fall back to plain text.

## Rich messages

Opt-in Bot API 10.1 (`BotOutput.RichMessage`, github-flavored markdown) via the
`sendRichMessage` tool, resent as a `message.md` document if rejected. Opt-in because some third-party clients
(e.g. Telegram X) render rich messages as unsupported.

## Spoilers

A tool that sends a photo, a video or an animation takes `spoiler`, carried on the `BotOutput`
and sent as `has_spoiler`, per photo in an album. No other kind has one, so the document fallback of a
rejected photo or video arrives uncovered. Text hides a part of itself with `<tg-spoiler>`.

## A photo Telegram cannot process

`IMAGE_PROCESS_FAILED` (`TelegramErrors.isImageProcessFailed`) comes back
for valid images inside every documented limit too, so before degrading to a document `TelegramOutputSender`
sends the same pixels once more as a plain RGB JPEG (`common/Images.kt`, `reencodedAsJpeg`), no longer on its
long side than the 2560 pixels Telegram shows a photo at. Only when that is refused as well, or the image
cannot be decoded at all, does the photo go out as a document, carrying the original file; the log line
then names its format and size. The JPEG codec is native and comes with Alpine's full `openjdk25-jre` alone,
so the startup summary's `Image codecs:` line warns when a runtime lacks it.

## Widgets

Bot API 10.4's HTML widgets (`BotOutput.Widget`, and `BotOutput.SharedWidget` posting a shared one
again) go out through `telegram/delivery/TelegramWidgetRequests.kt`. A widget telegram actually created is
written to `telegram_widgets` (`WidgetRegistry.remember`, through `onWidgetSent`), with its topic, purpose and
state, since a later press names only the message and the Bot API reads no state back. A refused widget is
resent as a `widget.html` document, and failing that as its caption. Telegram checks a widget like a photo, so a
chat refusing photos refuses widgets at the outbox; Bot API 10.4 takes a bot's widget in private chats only, so
from a group `sendWidget` refuses until the turn has switched to the person's private chat
(`replyInPrivateMessages`), and the widget is remembered there.

## A send that fails after every fallback

The kind's own fallbacks and the text-as-document one have all
been tried by then, so `TelegramDelivery` treats the item as not sent: no transcript row is written for it, and a
comment that was to ride on it as a caption goes out as a message of its own, since the words are the answer and
the media only what they rode on. A poll has no shape to fall back to and fails the same way.

## A text over the limit

`sendMessage` holds the model to `MAX_TEXT_MESSAGE_CHARS`, but the closing text of a turn and a wrap-up answer are as
long as the model made them, and Telegram refuses an over-long message whole. `AgentResult.withLongTextsSplit`
(`telegram/delivery/LongText.kt`) runs ahead of it all, so the ping, the button and the transcript see ordinary
items: the text is cut between paragraphs, else lines, else words, never inside a tag or an entity, and a tag open at
a cut is closed there and opened again in the next message. Past `MAX_TEXT_MESSAGES` messages it goes as one
`message.html` instead.

## A send that never left

No DNS, a refused connection or no route (`TelegramErrors.isUnsent`) means Telegram never saw the request, so
`withSendRetry` repeats it whole after each of `RECONNECT_WAITS`. The fallbacks rethrow it: a photo turned into a
document needs the same connection.

## A send nobody answered

A timeout or a dropped connection with no API error behind it
(`TelegramErrors.isUnanswered`), or a 5xx from Telegram's gateway, is not a rejection: Telegram may have delivered the message and only the answer
was lost, which is common for a video it is still processing. The fallbacks rethrow it rather than send the
payload again in another shape, and `TelegramDelivery` treats the item as possibly arrived — no transcript row,
and the caption that rode on it is not repeated as a message. The client waits `TELEGRAM_IO_TIMEOUT` (`Main.kt`)
for an answer instead of OkHttp's ten seconds, so this stays rare, and `LOCAL_BOT_API_IO_TIMEOUT` behind a local
Bot API server, which answers an upload only once it has passed the file on to Telegram.

## Gone targets and blocked DMs

A reply whose target no longer exists is retried without the anchor
(`DeliveryTarget.withoutReply`); a chosen anchor that is gone leaves the turn's own anchor in use for the rest; a private chat the bot cannot write to produces a notice in the group instead. For a scheduled fire the notice is
the scheduler's to send: `OutputDelivery.deliver` and `notifyPrivately` only answer
`DeliveryOutcome.PrivateChatClosed`, because whether the task goes on decides what the chat is told.

## Whose task a post is

A group task's answer carries its owner's button and, for a reminder, a hidden ping
([scheduled work](scheduling.md#whose-task-a-fire-is) says when). `DeliveryPlan` settles both before anything is
sent: the ping on the first words that reach the chat, the button on the last item that can carry buttons
(`acceptsReplyMarkup`), and the comment, sent last on its own, takes whatever of the two has not landed by then.
`TelegramOutputSender.send` takes them as `replyMarkup` and `ping` and keeps the button through every fallback that
still sends a message. The ping (`HiddenPing`) is different: it goes only on an attempt sent as HTML, and only
such an attempt that went out marks it carried, since in a file it would notify nobody and in plain text it would
show as typed. A media item refused in every shape, with no caption left to send instead, now fails rather than
returning as if it had arrived, so its button is known to be lost. Whatever did not land goes on a short message
of its own after the answer, and only when something of the answer reached the chat itself: a turn that went
entirely to the private chat, sent only a reaction, or chose silence leaves the group alone.

## Unreachable chats

A chat that refuses the bot rather than the payload (kicked, left, blocked, deleted, write rights taken away —
`TelegramErrors.isChatUnreachable`) is answered differently from every other rejection: no fallback can help,
so the send cascade stops instead of buying one more rejection per degradation step, the rest of the queued
outputs are abandoned, and the delivery port answers `DeliveryOutcome.Unreachable` so `TaskScheduler` can park
the chat's tasks; a task's tag message or a follow-up's mention refused that way says so too. `begun` on it
says that an item had arrived first, so a one-time task is over rather than reported missed. That outcome type
deliberately has no `Partial`: an item refused for its own content is retried through the fallback chain and
can still land in another shape, so delivery cannot honestly report one, and a caller branching on it would be
branching on a lie.

A refusal of one output kind ("not enough rights to send photos", or `VOICE_MESSAGES_FORBIDDEN` from a
recipient who takes voice and video messages only from contacts) is deliberately *not* this, and keeps its
normal fallback — which is why `isForbidden` matches only a leading `Forbidden:` and not the word wherever it
appears.

## Forum topics

Every send names the topic it belongs to (`Destination`, carried through the sender and the
raw builders). A reply anchored to a message would land in the right topic on its own, but nothing else would: a
scheduled fire, a notice, an item sent after the anchor turned out to be gone, and the live status bubble all
address the chat directly. The id comes from `Message.forumTopicIdOrNull`, which is `message_thread_id` *only*
when `is_topic_message` is set — outside a forum the same field identifies a reply chain, and sending with one of
those is rejected. `ScheduledTasksTable.creatorThreadId` is what lets a task keep firing into its topic after the
message that created it is gone, and it also rides into the turn as `RequestContext.chat.threadId`, so a
follow-up that fire schedules inherits the topic instead of being anchored to General.

## Rate limits

Consecutive sends are paced (`INTER_MESSAGE_DELAY`) to stay under Telegram's per-chat limit, and a send that
trips the limit anyway waits the number of seconds Telegram names in `parameters.retry_after` and goes again,
once (`withSendRetry`, capped at `MAX_FLOOD_WAIT`). The fallbacks rethrow a 429 rather than degrading the
payload, the same way they do for an unreachable chat: flood control says nothing about the content, so a
photo turned into a document would only spend a second rejected request. The retry repeats the whole send
because each attempt rebuilds its payload — the byte streams the first one consumed cannot be sent twice.

Upstream, `BotOutbox` coalesces consecutive `sendMessage` text into the trailing bubble while it fits
(`MAX_TEXT_MESSAGE_CHARS`), so a model that splits one answer into many messages produces few real sends, and
caps the resulting bubbles (`MAX_TEXT_MESSAGES`) so a looping model cannot flood the chat. Consecutive tracks
are coalesced the same way, into an `AudioGroup` album of up to ten: one track per tool call would otherwise
arrive as one message per track, each repeating the reply quote. Anything queued between them ends the run.

## Sender split

`TelegramOutputSender.kt` maps each `BotOutput` kind to a Bot API call and picks the fallback
wrapping it, `TelegramSendFallbacks.kt` holds the output-kind-agnostic rejection handling (plain-text retry,
media-to-document, text-as-document, an ephemeral reply sent again without the anchor Telegram refused), `TelegramRequests.kt` the raw request builders.
