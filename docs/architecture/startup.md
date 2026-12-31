# Startup and deployment

How `Main.kt` wires the application, what the startup log says, and what ships as a deployment. Part of the
[architecture index](../architecture.md).

## Wiring

`Main.kt` builds everything in this order:

1. **Configuration and storage** — `AppConfig` from the environment, `Db.connect`, the `Http` client and the
   public download client.
2. **The ChatGPT sign-in** — only where a model or the pictures run on `codex`: claim a client version and
   build the `CodexAuthStore`. A plan that only draws proves its sign-in here, in place of a model check.
3. **Every model checked** — `config/llm/ModelPreflight` asks each configured model's vendor about it, so a
   typo fails before the first turn: the chat model and its fallback here, the vision and addressing models as
   they are built. What each provider reads is in [model providers](models.md); Jev is asked one question of
   its own.
4. **The model runtime** — its client is what everything downstream shares, wrapped in
   `llm/FallbackLlmClient` when `LLM_FALLBACK_PROVIDER` names a second runtime, so a spent subscription hands
   every call to it until the deadline its refusal named, and a diary entry or a history recap the primary
   declines (`RequestOptions.fallBackOnRefusal`) is asked of it once. Vision resolves next (`VisionRuntime`).
5. **Telegram** — the client and its `BotProfile`: `getMe`, then `getChat` on the bot itself for every active
   handle (a premium `@name_agent` beside the `@name_bot` one). The runner matches mentions of any of them,
   and `AgentFactory` puts them in the system prompt. Both calls and the long-polling registration's
   `deleteWebhook` are asked again with a growing pause while Telegram answers 5xx or not at all
   (`waitingOutTelegram`), so an outage holds the start instead of ending it.
6. **The reference photo** — only with image generation, video generation or `ELEVENLABS_API_KEY`, the three
   things that draw the bot: `resolveSelfImage` (`tools/imagegen/SelfImage.kt`) reads `SELF_IMAGE_FILE`, or
   else the bot's avatar through one `getUserProfilePhotos` (`telegram/BotAvatar.kt`); a failure there is a
   warning, not a failed start.
7. **Shared clients** — the image vision client, speech to text and the Regolith client; the
   `StickerCatalog` with vision and `STICKERS_ENABLED`; the `WidgetRegistry`.
8. **The agent** — `TelegramDelivery`, `ChatProfiles`, `TelegramToolSets`, `ToolCatalogFactory`,
   `AgentFactory`, the compactor, `AgentRunner`, the task menu and inline-choice handlers, the voice
   transcriber, `TaskScheduler`, and the diary and initiative where the group log is on.
9. **Running** — `StartupSummary` writes the summary, then the jobs start: `TelegramBotRunner` (which builds its
   own `MessageGate`, `MessageDispatcher`, `AgentTurns`, `CallbackRouter` and `WidgetQueryHandler`), the
   scheduler, the sticker description worker, `Maintenance`, the `Diary` loop, the `Initiative` one unless
   `INITIATIVE_ENABLED=false`, and the recap worker. `Main` then blocks on the runner until it is told to stop.

## Shutdown

A JVM ends on SIGTERM without unwinding a single coroutine, so `Main.stopOnSignal` registers a shutdown hook that
cancels the whole bot and holds the exit until it wound down, for at most `SHUTDOWN_WAIT` (8 seconds, inside the ten
Docker waits before it kills). In that time every turn under way takes its live status and stop button out of the
chat and says it was cut short (`Messages.turnInterruptedNotice`; an ambient turn, which nobody was promised, says
nothing), the background jobs end, and `Main`'s `finally` closes the clients and the database. A turn cut off is not
taken up again after the restart ([receiving a message](inbound.md#nothing-lost-on-a-restart)); a scheduled fire
cut off keeps its slot, so the next start runs it.

## Public downloads

Public URL downloads have their own `createPublicHttpClient` (`infra/PublicHttp.kt`), also closed at shutdown.
Its OkHttp DNS resolver supplies only validated public addresses to the actual connection; literal IPs are
guarded separately because OkHttp bypasses DNS for them. Proxies and automatic redirects are disabled.
`FileDownloadClient` owns bounded streaming and explicit redirect validation, shared by file downloads, image
search and Telegram channel pages/images. Do not give these downloaders the internal-service HTTP client or
replace connection-time enforcement with a separate DNS preflight.

## The startup log

What that leaves in the log, in order: a `Starting Vusan <version>` banner (read from the jar manifest, `dev`
on a classpath run), then whatever the Codex preflight and the optional-tool checks have to say, then one
summary block from `StartupSummary` just before the runner starts — the LLM line (provider, model, reasoning
effort, service tier), context window, vision, database file, enabled tools. `TelegramBotRunner` closes it
with the bot's own handle and the allowlist.

## The command menu

Beside the first updates the runner calls `publishCommandMenu` (`telegram/CommandMenu.kt`): a `setMyCommands` call per
`Language`, so the menu Telegram shows follows `TelegramCommands` without an operator step, `/sandbox`
included only where a Regolith server is configured, `/forget` only in the owner's private chat. It writes the
same list BotFather's `/setcommands` edits, which means a manual edit there is replaced on the next start. A
rejected call is a warning, not a failed startup — an out-of-date menu is not worth refusing to serve over.

## The heartbeat

Registration also wraps the session's `getUpdates` generator, so every poll cycle beats a `Heartbeat` (the
`com.helltar:heartbeat` library), which keeps `/tmp/health` fresh for as long as the loop turns; the image's
`HEALTHCHECK` reads nothing but that file's age, and the runner cancels the heartbeat when it shuts down. The
hook belongs on the generator rather than the update consumer because the session skips the consumer entirely
when a batch comes back empty — a bot nobody writes to would otherwise look dead within minutes. Freshness
follows the loop rather than whether Telegram answers, so an outage upstream does not mark the bot unhealthy
over something a restart cannot fix. The session gets a backoff of the runner's own for that: the library's
default, fifteen minutes into an outage, retries only every fifteen minutes, which keeps the bot deaf up to
that long after Telegram came back. The runner's never stops retrying and waits at most `POLL_BACKOFF_CAP` (30
seconds, up to half again with randomization), so a timed-out poll plus the wait stays inside the heartbeat's
three minutes. See [Health check](../configuration.md#health-check).

## Deployment layouts

One deployment ships from this repository: the bot, a compose file and the `.env` beside it. Everything else it talks to is
somebody else's deployment — the Regolith server that runs sandboxes and publishes sites, wherever the operator put it,
reached with one URL and one token.

The bot sits on Compose's default network and publishes no port. It connects out and nothing connects in, so it runs
behind CGNAT as happily as on a public machine.

In CI the deployment has to resolve from the example file a reader starts with: `.github/workflows/image.yml` copies
`.env.example` to `.env` and runs `docker compose config`.
