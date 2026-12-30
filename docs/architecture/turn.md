# Running a turn

Steps 4–6 of the [request lifecycle](../architecture.md#request-lifecycle): the agent loop, its tools and what a
finished turn leaves behind. Before it: [receiving a message](inbound.md); after it: [delivery](delivery.md).

## 4. Run

### The floor

`AgentRunner.handle` first asks `agent/ChatFloor` whether this person may still be answered in this group: ten
answers in a row to one person while nobody else wrote in the chat (or forum topic) close the floor to them,
the tenth carrying `last_answer_of_stretch` in `<message_context>` so the model rounds the exchange off
itself, and every message after it is turned away in silence — no reply, no reaction — until anybody else
writes there or an hour passes without an answer.

A turn is counted when it is admitted, so a turn that ends without a line of its own in the chat — turned
away, silent, failed, stopped, or answered in the private chat — gives its count back, and the next message carries the last answer instead.

`telegram/` reports every person's line to the floor from the polling loop, ahead of the allowlist
(`TelegramBotRunner.reportToFloor`, shared accounts and bots excepted), and asks it at the acceptance gate,
before a message is claimed and before anything is transcribed, downloaded or classified for it
(`MessageGate.isFloorClosed`); private chats and the `OWNER_ID` are never limited, and `handleQueued` — a
scheduled fire or a pressed button — never asks.

### One turn per conversation

It then joins the conversation's line in `agent/ConversationLocks` and takes a place from
`agent/TurnAdmission`. One turn per conversation runs at a time, because a turn reads the history when it
starts and appends to it when it ends: the next message waits with its typing indicator and starts with the
answer before it already in its history. Three messages may wait that way, in the order they arrived, and the
one after that is answered "busy" — or, for an ambient message, turned away without a word, since "hold on"
dropped into someone else's conversation is worse than silence; the same goes for "overloaded".

Admission is the ceiling every conversation shares — `MAX_CONCURRENT_TURNS` turns at once, the rest waiting
the same way, and only a queue several times that long answered "overloaded" instead of queued; a queued turn
(a scheduled fire, a pressed button) waits in both rather than being refused. The lock is taken **before** the
place in every path: a turn that holds a place is running and waits for nothing, so nothing can wait in a
circle, and a person's line costs everybody else no places.

### What the turn is told

The runner then loads durable memory (`memory/MemoryRepository` — the sender's user memory always, the group's
memory outside private chats) and builds the turn's user message, request last; the blocks and their order
are in [the prompt](prompt.md). A few of them carry decisions worth knowing here:

- **`last_exchange`** in `<message_context>` — how long ago this person last spoke with Vusan in this chat,
  only once the gap is long enough to be worth noticing, so ordinary back-and-forth stays free of it.
- **`before_your_last_reply`** — set when the message was written before the exchange ahead of it was stored,
  having waited in the line behind it (`RequestContext.writtenAt`): replayed history alone puts the message
  after a reply its author had not seen yet, and the agent would answer it again instead of letting that reply
  stand.
- **`<recent_chat>`** — in a group, a hard-capped slice of what the chat was saying just before, so a question
  with no subject ("and what do you think?") still has one. It leaves out the triggering message and this
  person's own exchanges with the bot, which the prompt already carries as the request and as replayed turns;
  other people's messages and the bot's replies to *them* stay. An ambient turn keeps this person's exchanges
  too and cuts the slice right before the message (`recentChatSlice`): with no mention and no reply, the order
  of the lines is the only thing that says whether a bare "which one?" follows the bot's last reply or somebody
  else's line in between.
- **`<diary>`** — where the deployment keeps a [diary](groups.md#diary), the bot's own entries about the chat's
  last written-up days.

### Chat capabilities

In a group the turn also carries what the chat lets the bot post, read through `telegram/ChatProfiles.kt`: one
cached `getChat` + `getChatMember` pair yields the chat's title and description, the permissions binding a bot
that is a plain member (an administrator is bound by none of them, slow mode included), the slow-mode delay,
and an administrator's rights to change the chat's info and, in a forum, to manage topics. Anything the lookup
could not answer counts as unrestricted, since guessing "forbidden" would strip real abilities.

`ChatCapabilities` travels in `RequestContext.chat` and is read in three places:

- **Registration** — `ToolCatalogFactory` leaves out only what does nothing but post (reactions, polls, GIFs by
  address). A tool that makes something stays registered, since with `send: false` it is an input for a later
  call, and checks `refusedByChat` (`tools/CallShelf.kt`) before spending an image generation or a download on
  a send the chat would drop.
- **The outbox** — `BotOutbox` refuses a queued output the chat does not accept, which covers the mixed-output
  paths (a text-first search queues photos, the sandbox sends whatever files it was asked for); those tools
  report the refusal to the model rather than claiming a send nobody will see, and image search checks first
  and never queries its provider at all.
- **The prompt** — `<message_context>` names the restrictions, so the agent knows why, and answers in one
  message under slow mode.

### History and the window

The runner builds the per-request tool catalog before the turn text, because what the catalog defers goes into
that text as `<tool_groups>`; `AgentFactory.prepare` then estimates the fixed system/tool/current-turn cost —
from the visible tools alone, so a group loaded later is spent from the agent reserve rather than from the
history budget.

The history planner reserves room for output, future tool calls, and estimation error, then admits only
complete interactions. The part of them replayed as text, which the next turn replays the same way, and the
whole of them are the request's stable prefixes (`ChatRequest.stablePrefixes`): a provider that takes cache
breakpoints gets one at the end of each, since the current message is stored in a shorter shape than it is
sent and the next turn's request stops repeating this one's right there. A provider that takes none gets the
conversation's last request continued instead, where it still stands on the stored history ([context
budget](context.md)).

If an older prefix no longer fits, `LlmConversationCompactor` merges it into the persisted
`<conversation_recap>` before `AgentFactory.build` creates the `AgentTurn`; one that only the count of recent
interactions asks for is recapped after the turn is stored ([context budget](context.md)). Every turn is
capped on the way into that recap prompt, and a user turn budgets its `<user_message>` first: reply metadata
and a quoted fragment are written ahead of the request and can outrun the cap between them, so capping from
the front alone would recap what the user was replying to and not what they asked.

An Anthropic model's window comes from the vendor's model list at startup, a compatible server's from that
server's list where it states one, and an OpenAI model's is assumed to be its generation's;
`LLM_CONTEXT_WINDOW_TOKENS` supplies what nobody stated or overrides any of them, and a chat model whose
window nobody stated stops the startup rather than run on a guess. With a fallback provider the history is
planned against the smaller of the two windows, since a fallback taking over mid-turn is sent the same prompt.

## 5. Act

During the agent loop, tools run and push results into the request's `BotOutbox`; tool calls/results are
recorded for history. Live textual tool results share a cumulative bound derived from the reserved
agent-growth budget before later LLM calls; the runner opens that bound as a `TurnToolBudget` the loop spends
and the `checkContextBudget` tool reports, so a turn can narrow a long read instead of discovering the ceiling
by getting an empty result back.

Once a quarter of the reserve is left the run states it without being asked, once, in a note that follows the
batch of tool results — nothing may come between an assistant's tool call and that call's result.

The calls of one batch run in order, except that read-only ones standing next to each other (`@Tool(readOnly =
true)`: a search, a page, a file read) run side by side; results are recorded in batch order either way.

### The shelf

Every call takes a place on the turn's shelf (`tools/TurnShelf.kt`) before it runs, so what one call makes
another can take: a result reaches the model as `[#3]`, its kept files as `#3/1`, and a file or a text
parameter that opts in takes such a label, `sandbox:<path>` or, in a group, `message:<number>`. The rules are
in [tools](tools.md#results-between-tools).

Files on it and in the outbox count against the memory all turns share ([large files](tools.md#large-files)).

### Folding a long turn

A turn whose own pile of results would no longer fit the window has its oldest result batches folded into a
stub — under the result's own label, since the shelf still holds the whole of it there — before the next
request, together with the long arguments they answered (`agent/TurnCompaction.kt`), the latest batch and the
stored history never — so a long build goes on instead of dying on the context limit.

### Guards against flaky models

The loop (`agent/AgentTurn.kt`) answers a bad call with a result the model reads, never a crashed turn:

- **Empty arguments** — a call with no arguments for a tool that takes them (flaky models emit empty siblings
  when they try to call tools in parallel) gets a validation error instead of running, so the follow-up
  request stays well-formed. A call missing a required argument gets the decoder's own complaint, and one
  naming a tool nothing answers to gets the names that exist.
- **A cut reply** — a reply the output ceiling cut short runs none of its tool calls, since the last may have
  been cut with it and reads like a whole one: each is answered with the reason, and the model reissues it
  smaller.
- **A refusal** — a reply the model or a provider's classifier declined ends the turn (`ModelRefusal`): what it
  holds is not an answer, and the same prompt would be declined again. The runner answers with the
  content-policy reply.
- **Nothing delivered** — a turn that ends with no `sendMessage`, media or reaction and empty text (flaky
  providers return an empty completion after a batch of tool results) gets one nudge to deliver; when the
  next call is the last, the wrap-up below takes its place. An ambient turn is exempt on its first reply only
  (`owesDelivery`): it may end at once, empty, when the message turns out to be for someone else or already
  answered.
- **A call written as text** — a reply that spells a call out instead of making it (`<tool_call>webSearch(…)</tool_call>`,
  or a tool's bare name and nothing else) ran nothing and is no answer, so it never reaches the chat
  (`agent/WrittenToolCall.kt`). A written `staySilent` standing alone is made into the real call, since the intent
  is clear; any other tool gets the turn's one nudge, naming it. A call written again after the nudge, or in the
  wrap-up below, is cut from the text along with whatever follows it, both in the chat and in what the next turn
  reads.
- **Chosen silence** — when the message asked the bot to be quiet, or is an insult it will not dignify, the
  model declares silence through `staySilent` (`MessageTools`) with a reason for the log, which `BotOutbox`
  accepts only while nothing is queued or in the chat. The turn ends with that batch, so no closing line
  follows, and the runner stores the call and its reason in the history, so the next message from that
  person is read knowing the bot was asked to be quiet. A silent scheduled fire is not stored
  ([scheduled work](scheduling.md#task-scheduler)).
- **A promise unkept** — a turn that announced its plan (`announcePlan`) and then ended without a single tool
  call after it is sent back to the work once (`PROMISE_NUDGE`): the user is waiting on exactly what it
  promised.

### Landing a long turn

A turn that runs long is landed instead of crashing. `AGENT_MAX_MODEL_CALLS` bounds the model
calls one turn may make, and the last of them is reserved: once a batch of tool results would be answered by
that call, the results go to a wrap-up request in which no tool may be called — the tools stay defined, since
the calls the turn made are replayed with them — so the model cannot spend the call on one more search, and
its answer, written from what it gathered and saying what it could not finish, is queued into the outbox like
any other message, so it survives even a turn that already reacted or sent something (trailing agent text is
otherwise dropped as duplicate chatter). Without that, a research turn would die with every search it paid for
still unanswered.

## 6. Collect

`AgentRunner` persists the produced history as one interaction through `ConversationRepository` while it still
holds the turn lock, and where the provider takes no cache breakpoints keeps the turn's last request beside it
for the next turn to continue. Delivery tools whose payload already became assistant history are omitted;
other tool events are stored as bounded complete call/result pairs. Only the newest two interactions replay
those raw pairs, while older recent interactions replay user/assistant text. Summarized raw interactions are
pruned by whole interaction after the configured count or age.

Persisting inside the lock is what makes a concurrent `/clear` safe: no caller can append a turn into a
history that was just wiped.

A run that dies with outputs already queued is collected all the same: the queued answer is delivered and
stored instead of being replaced by the canned failure reply, with a line after it that it may be incomplete
(`Messages.answerCutShortNotice`), and the turn does not count as failed — so a
scheduled task keeps what it produced rather than paying for the whole run again on a retry. A failure with an
empty outbox still answers with the canned reply (`AgentResult.failed`).

A turn that failed or was stopped before it answered is stored too (`AgentRunner.storeUnfinished`): the request
with a `<turn_outcome>` block saying how it ended, and the tool events that did run, so "try again" has something
to point at and a retry sees what is already done. An ambient message and a scheduled fire are stored only when a
tool ran. A request declined for its content or too long for the window is not stored, since replaying it would
fail every later turn. `AgentResult.failedForGood` marks a failure the same request would meet again.
