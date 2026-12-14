# Architecture

The orientation map for the codebase. The application is Kotlin under
[`src/main/kotlin/com/helltar/vusan/`](../src/main/kotlin/com/helltar/vusan/), and it is the whole deployment; the
sandbox and the sites people publish belong to a Regolith server this bot is a client of.

This page is an index: open only the pages the task needs. Chasing a symptom rather than reading for orientation?
Start at [where to look when…](architecture/symptoms.md): it maps a symptom to the files that own it, and beats
searching the tree. The rules for changing the code are in [`AGENTS.md`](../AGENTS.md).

## Pages

The request, in the order it happens:

- [Receiving a message](architecture/inbound.md) — steps 1–3: long polling, the allowlist and group rules, albums,
  edits, and turning an update into agent input.
- [Running a turn](architecture/turn.md) — steps 4–6: the floor, the conversation queue, what the turn is told, the
  agent loop and its guards, and what a finished turn persists.
- [Delivery](architecture/delivery.md) — step 7: routing, reply anchors, private-message redirects, live progress,
  formatting and the send fallbacks.

What the request leans on:

- [Layers](architecture/layers.md) — the packages, what each owns, and the order they import in.
- [The prompt](architecture/prompt.md) — the blocks a model is sent, their order, and who writes each.
- [Context budget](architecture/context.md) — history compaction, continuing a request, and the budget for tool
  results.
- [Tools](architecture/tools.md) — the catalog and its groups, a tool method's contract, results between tools,
  and the files a new tool touches.
- [Model providers](architecture/models.md) — provider resolution, each vendor's wire, the ChatGPT subscription,
  pictures and videos.
- [Storage](architecture/storage.md) — the database: access, schema versions, tables and retention.

What runs beside it:

- [Group flows](architecture/groups.md) — the group log, diary, initiative, poll answers and the sticker catalog.
- [Scheduled work](architecture/scheduling.md) — the task scheduler, maintenance, and the agent's own follow-ups.
- [Commands and buttons](architecture/commands.md) — `/tasks`, `/stop`, `/clear`, `/forget`, `/sandbox` and
  agent-created inline choices.
- [Sandbox and publishing](architecture/sandbox-and-sites.md) — the Regolith client and site publishing.
- [Startup and deployment](architecture/startup.md) — `Main.kt` wiring, public downloads, the startup log, the
  command menu, the heartbeat, and what ships as a deployment.

## Request lifecycle

A normal user message travels:

1. **Receive** — `TelegramBotRunner` long-polls and funnels updates in. [inbound](architecture/inbound.md)
2. **Filter** — the allowlist, the ban list and the group rules decide whether to answer.
   [inbound](architecture/inbound.md)
3. **Normalize** — text is sanitized, voice transcribed, attachments and reply context gathered.
   [inbound](architecture/inbound.md)
4. **Run** — `AgentRunner.handle` checks the floor, queues the conversation and starts the turn.
   [turn](architecture/turn.md)
5. **Act** — the agent loop calls tools, which push results into the `BotOutbox`. [turn](architecture/turn.md)
6. **Collect** — the turn's history is persisted as one interaction. [turn](architecture/turn.md)
7. **Deliver** — `TelegramDelivery.answer` routes each `BotOutput` to the chat. [delivery](architecture/delivery.md)
