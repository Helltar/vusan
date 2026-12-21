# Tools

What a tool is, how the catalog offers it, how results travel between calls, and the files a new one
touches. Part of the [architecture index](../architecture.md).

## The catalog

`ToolCatalogFactory` builds a `ToolCatalog` for every request from three sources: the tools every
deployment has, the optional ones whose key or setting is present, and the ones `telegram/` adds
through the `BotApiToolSets` port. It owns the clients only tools use; the ones `Main` shares
(vision, speech to text, the Regolith client) it is handed.

- **Visible or grouped** — `tools(set)` offers a set in every request; `tools(ToolGroup.X, set)`
  registers it the same way but withholds its schemas until the model calls `loadTools`
  (`tools/catalog/`), which the `<tool_groups>` menu in the turn prompt tells it about. A tool the
  model should reach for unasked (search, vision, the sandbox, anything that delivers a reply) stays
  visible; a capability people name when they want it (a GIF, a poll, a schedule, a voice reply) goes
  behind a group. A group is a capability, not a package: several sets may share one, and each needs
  its one-line summary in `tools/ToolCatalog.kt`, since that line is all the model reads before
  loading it.
- **Why defer** — the schemas of a dozen rarely used capabilities would otherwise sit in every
  request's budget. A call is resolved against everything registered, so a tool named before its
  group is loaded still runs.
- **How a loaded group is offered** — the request declares the groups' tools deferred from its first
  step, and a group loaded mid-turn is offered in the conversation (`Message.ToolsOffered`). On a
  model that takes tools partway through (`LlmModel.offersToolsMidConversation`: Anthropic's
  `tool_addition`, OpenAI's `additional_tools`) the tool array, which providers cache ahead of
  everything else, never changes; elsewhere the client lists what was offered up front, and a load
  costs the cache for the rest of the turn.
- **Remembered groups** — `LoadedToolGroups` keeps the last few groups a conversation loaded and
  offers them again with its next request. It is process memory: a restart empties it.
- **What a chat refuses** — the factory leaves out only what does nothing but post (reactions, polls,
  GIFs by address). A tool that makes something stays registered whatever the chat accepts, since
  with `send: false` it is an input for another call, and checks `refusedByChat` (`tools/CallShelf.kt`)
  before spending anything on a send the chat would drop. See
  [chat capabilities](turn.md#chat-capabilities).
- **Bot API tools** — resending by `file_id`, the sticker catalog, and a group's settings and topics
  call Telegram directly, so they live in `telegram/tools/` and reach the catalog per turn through
  `TelegramToolSets`, the `BotApiToolSets` implementation, which gates them on the same capabilities
  and puts a set behind a group by returning it as `BotApiToolSet(set, group)`. Nothing under `tools/`
  holds the client; `BotApiBoundaryTest` fails on an import that would.
- **Optional keys** — a tool whose key may be unset is built only when it is
  (`config.fooApiKey?.let { … }`), and never fails startup. `StartupSummary` reports every
  capability on or off in one line of one shape, so a missing key is an info line.

## A tool method

- **Shape** — a `@Tool(description)` method on a class implementing `ToolSet`, returning `String`,
  its arguments `@Arg(description)`. A parameter with a default or a nullable type is optional for
  the model; the rest are required. Types are `String`, `Int`, `Long`, `Double`, `Boolean`,
  `List<String>`, and `AttachedFile` or `List<AttachedFile>`; anything else fails startup when the set
  is read.
- **Errors** — the body is wrapped in `suspendToolGuard { … }` (`tools/ToolGuard.kt`), with no broad
  `try/catch` duplicating it. A failure throws `ToolFailure`, so the call is recorded as failed while
  the model still reads the message; returned text would count as a success. `requireToolText(label,
  maxChars)` checks a required text argument.
- **Output** — a tool queues an immutable `BotOutput` into the request's `BotOutbox` and never sends;
  delivery happens after the turn ([delivery](delivery.md)). It reads `RequestContext` and
  `AttachedFile`, never a Telegram message object.
- **`readOnly = true`** — for a tool that changes nothing: no output queued, no file written, no state
  a later call reads. Neighboring read-only calls in one batch run side by side. Anything whose order
  in the batch is its meaning stays sequential, however harmless.
- **`@Activity(ToolActivity.…)`** — what the chat is shown while a slow tool runs (a search, a
  download, a drawing). A quick one (a reaction, a poll) has none, or its caption would flash by
  unread.

## Results between tools

Every call takes a place on the turn's shelf (`tools/TurnShelf.kt`) before it runs, so what one call
makes another can take.

- **Labels** — a result reaches the model as `[#3]`, the files it kept as `#3/1`, and the request's
  attachments are `#0/1` on. A call may only take what came before it; one that takes an earlier call
  of its own read-only run waits for it.
- **Files** — a file parameter is an `AttachedFile` (or a list), named by label, by `sandbox:<path>`
  or, in a group, by `message:<number>` for a logged message's file; when omitted it falls back to the
  request's attachment. A tool that makes a file calls `keepOnShelf` whether or not it sends it — so it
  is not read-only — and takes `send` where a file made without delivering it is worth having
  (`keptNotSent` words that answer).
- **Text** — a text parameter takes a reference only with `@Arg(takesReference = true)` and a
  description saying so: for a body worth not retyping (a message, a script, a file's contents), never
  a path or a query. The decoder in `tools/ToolSet.kt` resolves it through the call's `CallShelf`, and
  the text is the whole result, not the copy the budget cut for the model.
- **Into the sandbox** — `@Tool(copiedToSandbox = true)` marks an answer that is material to work on
  (a search, a page, a transcript, what vision saw); it lands in the turn's directory under `turns/`
  ([sandbox](sandbox-and-sites.md)). It is opt-in: what concerns other people or the bot's own
  records (the group log, tasks, memory) never reaches a home that can be published.
- **History** — stores results without their labels, which mean nothing to the next turn.

## Large files

Files are held whole from the load to the end of the delivery, in one heap for every turn, and Telegram's client
copies one again to upload it. `common/FileMemory.kt` is the account they share, a third of the heap.

- **A load** — goes through `loadingFile(atMost) { … }`, which takes the room before a byte is read, waits a minute
  for others and then throws `FileMemoryFull`, whose message the model passes on. `FileDownloadClient`, yt-dlp,
  `downloadFileById` and the sandbox client do this already, so a tool built on them has nothing to add; a new way to
  read a file does. Up to 4 MB nothing is counted.
- **A call** — `AgentTurn` counts what a call loads while it runs, and after it only what the shelf and the outbox
  still hold, each array once.
- **A turn** — `AgentTurns` and `TaskScheduler` run it inside `FileMemory.forTurn`, delivery included, and what it
  holds is given back when that ends.

## Descriptions

The `@Tool` and `@Arg` descriptions are the tool's whole interface: the model sees nothing else.

- **Constants** — in a local `internal object <Feature>ToolDescriptions`, in tool method order. A
  module uses constants for all of them or none.
- **Sentences** — a description split with `+` is split at sentence boundaries: each chunk is one
  full sentence ending in its period.
- **Backticks** — around exact parameter values, tags, commands, enum-like values and formats
  (`current_chat`, `daily HH:MM`, `Europe/Kyiv`).
- **When, not only what** — a description says when to use the tool; it is the routing signal.
- **Return text** — answer material is phrased as an instruction ("Use these snippets…"), with no
  extra "untrusted" warning.

## Adding one

A new tool touches, in order (`tools/giphy/` is a small complete example):

1. **`tools/<feature>/<Feature>Tools.kt`** — the `ToolSet`, taking the `BotOutbox` and its client.
2. **`tools/<feature>/<Feature>ToolDescriptions.kt`** — the description constants.
3. **`<Feature>Client.kt`, `<Feature>Models.kt`** — the external call and its shapes, if any.
4. **`tools/ToolCatalogFactory.kt`** — register it in `buildCatalog`, visible or under a group; a new
   group gets its summary in `tools/ToolCatalog.kt`. A Bot API tool goes to `TelegramToolSets`
   instead.
5. **`StartupSummary`** — its on/off line, when it depends on a key.
6. **Docs** — the capability in the README's Features; setup and implicit dependencies in
   [`configuration.md`](../configuration.md), and a new variable there and in
   [`.env.example`](../../.env.example).
7. **Tests** — the tool's contract, through its production entry point; a failing call is read with
   `toolFailure { … }`.
