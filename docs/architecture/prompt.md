# The prompt

What a model is sent on a turn, in which blocks, and who writes each. Part of the
[architecture index](../architecture.md). To see the real thing rather than read about it,
`./gradlew -q exportPrompt --args="--out <file>"` writes the system prompt and every tool definition a
model starts from, and `PROMPT_DUMP_LEVEL=DEBUG` logs each request as it is sent
(`agent/PromptDump.kt`).

## The shape of a request

1. **System** — `agent/SystemPrompt.kt`: `<personality>`, the deployment's own, then
   `<operational_contract>`, the fixed rules for delivery, formatting, tools and memory, which a
   personality cannot remove. It is the same for every chat, so it is the prefix every provider
   caches.
2. **History** — `<conversation_recap>` (`agent/AgentFactory.kt`), sent as a user message so mixed
   history is not read as an assistant instruction, then the conversation's recent interactions
   ([context budget](context.md)).
3. **The current turn** — one user message (`agent/TurnPrompt.kt`), in this order:

| Block | What it holds | Where |
|---|---|---|
| `<current_time>` | the bot's clock and zone | every turn |
| `<message_context>` | the chat, the sender, what the chat allows, `last_exchange`, `before_your_last_reply`, `last_answer_of_stretch` | every turn (`agent/RequestContextBlock.kt`) |
| `<user_memory>`, `<group_memory>` | durable memory, `#id` per entry | when there is any; group memory outside private chats |
| `<diary>` | the newest look-backs and the last three days' entries | groups with a diary |
| `<tool_groups>` | the menu of deferred tool groups | when any are deferred |
| `<current_model>` | the fallback model's name | only while the fallback answers |
| `<sticker_catalog>` | the chat's sticker shortlist | groups with a catalog |
| `<recent_chat>` | what the group said just before | groups with a log (`agent/TurnSurroundings.kt`) |
| the request | the blocks below | every turn |

Everything a turn adds rides in that user message rather than in a system message of its own: a
system message reads as a higher-priority instruction, which is wrong for context built from what
people sent, and the Anthropic client lifts every system message into the top-level system field.

## The request blocks

`agent/TurnInput.kt` alone writes the blocks a request arrives in, for both the prompt and the history
entry. `telegram/` and the scheduler hand the runner a `TurnInput` — what was asked, as data — never a
rendered prompt, so no origin spells a tag of its own.

- **A message** — its text, a transcript (`<audio_transcript>`) or a rich message (`<rich_message>`);
  `<reply_context>` with `<user_message>` for what it replies to, and `<quoted_fragment>` for the part
  it quotes, right before the request; `<attached_file>` or `<album>` for its files.
- **A pressed choice** — `<inline_choice>` with `<selected_option>`.
- **A widget press** — `<widget_request>`, with the widget's caption and data.
- **A scheduled fire** — `<scheduled_task>`, with its recurrence and attempt, after `<check_output>` when the
  task's own check started it.

One block appears in history alone: `<turn_outcome>`, which `AgentRunner` adds to a request whose turn failed or
was stopped before it answered.

## Quoted text

- **`xmlBlock(tag, content)`** (`common/Strings.kt`) wraps structured text for a model and escapes a
  closing tag of its own name, which is what keeps nesting working.
- **`neutralizePromptBlocks()`** (`common/PromptBlocks.kt`) defuses every tag the prompts use, and is
  applied to all text quoted from outside — a message, a transcript, a replied-to post, the group log,
  memory, the recap, the sticker catalog — so nobody's text can close a block early or open one of its
  own. A block added to any prompt is added to its list.
- **No plain markers** — text such as `Reply context:` or `[Sent N images]` is not used: models
  parrot it.
- **Text a model writes to keep** — a recap, a diary entry, a memory item is held to its limit by
  asking again, never by a cut, which would drop what was written last: `completeWithin`
  (`llm/CompleteWithin.kt`) for a side call, a refusal the model reads for a tool argument.

## Prompts beside the turn

The side calls write prompts of their own from the same blocks, and the same rules hold:
`presence/DiaryWriter.kt` (a day's `<chat_transcript>` and the entries before it),
`presence/InitiativeMind.kt` (the numbered lines, `<chat_info>`, `<group_memory>`, `<diary>`,
`<your_lines>`, `<left_alone>`), the recap in `conversation/ConversationCompactor.kt`, and the addressing classifiers
under `addressing/`.
