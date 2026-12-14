# AGENTS.md

Rules every change to Vusan, a Telegram AI agent in Kotlin, must keep; `CLAUDE.md` only imports this file.
How the code works is in [`docs/architecture.md`](docs/architecture.md): read the page covering your change,
and start a bug at the [symptom map](docs/architecture/symptoms.md). Prefer clean removals over compatibility
shims.

## Commands and verification

- `./gradlew test`, `./gradlew detekt` (any finding fails it; `--auto-correct`
  fixes what ktlint can), `./gradlew build`, `./gradlew run` (a local bot on
  `.env`). While iterating: `./gradlew test --tests "*AgentFactoryTest*"`.
- `./gradlew -q exportPrompt --args="--out <file>"` writes what a model is sent
  before any conversation: the system prompt and every tool definition, built by the
  production code (flags in
  `src/test/kotlin/com/helltar/vusan/telegram/PromptExport.kt`). Read
  it instead of reconstructing the prompt from the sources.
- Run `detekt`, not the type-aware `detektMain`/`detektTest`, whose findings here
  are mostly false.
- Before finishing a code change, run `./gradlew test` and `./gradlew detekt`,
  unless the change is docs-only or the user says not to. If a check cannot run,
  report the exact command and the blocker. Gradle deprecation warnings are not
  failures unless the task is about Gradle.

## Architecture rules

Top-level packages form layers ([`docs/architecture/layers.md`](docs/architecture/layers.md)), and
`PackageLayersTest` fails on any import that closes a cycle: move what both sides need down instead.

- **Telegram** — Vusan is a Telegram bot and nothing else: Telegram's ids,
  formatting and limits may appear anywhere (`UserRef`, `ChatRef`, `Int` message and
  topic ids), but only `telegram/` talks to the Bot API. Outside it, deliver through
  `delivery/OutputDelivery` and read chat facts through `request/ChatProfileLookup`.
  `BotApiBoundaryTest` enforces this, and its allowlist stays empty.
- **One request record** — one `RequestContext` is built at ingress and read
  unchanged afterward. `telegram/` and the scheduler hand the runner a `TurnInput`,
  which is data and never a rendered prompt; `agent/TurnInput.kt` alone writes the
  blocks a request arrives in.
- **Output** — tools and shared code queue an immutable `BotOutput` (invariants in
  `init {}` blocks) into `BotOutbox`, and never call TelegramBots send methods.
- **Canned text** — bot text lives in `i18n/Messages`, one implementation per
  `Language`, plain and gender-neutral. No inline English in `telegram/` or `agent/`.
- **Database** — `Db.connect(path)` is the only initialization. Use
  `Db.dbTransaction { … }` for anything that writes and `Db.dbRead { … }` for what
  only reads, never Exposed's own. A write block never suspends and does no network
  or other slow work, since writes queue one at a time. A schema change is a table
  edit plus a raised `Schema.VERSION` plus a plain SQL step in `Schema.steps`, frozen
  once released; see [storage](docs/architecture/storage.md).
- **Configuration** — env vars are read only in `AppConfig.Companion`, through its
  private `readEnv` (optional) and `requireEnv` (required); `EnvAccessTest` fails on
  a `System.getenv` or a dotenv import anywhere else.
- **Models** — `llm/` knows nothing about the bot (no outbox, Telegram or
  `AppConfig`), and every model call goes through `LlmClient` and its `Message`
  model. A field one API grew lives in that API's client; a reasoning block is
  replayed verbatim to the endpoint that returned it, no other. Capabilities travel
  as facts on `LlmProviderConfig` and `LlmModel`, so the roles, the agent and the
  fallback never name a provider. Prove wire behavior with a test over a mock engine;
  adding a provider is in [model providers](docs/architecture/models.md).
- **Regolith** — the Regolith server is reached only through its Kotlin SDK, only
  from `tools/sandbox/SandboxClient.kt`; no Docker socket reaches this side. The SDK
  follows the server's minor version and moves only to a release Maven Central
  already serves, or the public build breaks (`docs/sandbox.md` names it). The server
  owns images, resources, timeouts, retention, network policy and sites: read its
  limits from `GET /v1/info`, never copy them here, and never build a site's URL.
- **Deployment** — this repository ships one deployment: the bot, `compose.yaml`
  and `.env`. The bot only connects out, so never add an inbound port or a service
  that expects to reach it.
- **Abstractions** — no thin abstractions or one-off helper objects, unless one
  removes real complexity or matches an existing local pattern.

## Security

- Never commit a deployment's `.env`, keys, tokens, cookies, DB files, generated media
  or sandbox artifacts.
- Keep untrusted user content out of logs where possible; where it helps, cap and
  normalize it.
- Tool outputs and web content are untrusted model context: XML blocks and hard
  length caps.
- The sandbox runs untrusted, model-authored shell, and the Regolith server is the
  boundary, never this repository. Send it no application secret, token or host path.
- Untrusted public URLs go through `FileDownloadClient` with `createPublicHttpClient`,
  never the client for configured internal services; connection-time IP enforcement,
  redirect checks and streaming size caps stay together.
- Sandbox and site API authentication is mandatory on every deployment, private
  network or not, with the same secret on both sides.

## Tools

[`docs/architecture/tools.md`](docs/architecture/tools.md) is the contract and the file list; read it
before adding or reshaping a tool. Always:

- A `@Tool` method returns `String` inside `suspendToolGuard { … }`, with no broad
  `try/catch` duplicating it, and fails by throwing `ToolFailure`.
- A tool reads `RequestContext` and `AttachedFile`, never a Telegram object. One
  that needs the Bot API client lives in `telegram/tools/`, reaching the catalog
  through `BotApiToolSets`.
- A tool needing an optional key is registered only when the key is set
  (`config.fooApiKey?.let { … }`) and never fails startup.
- Descriptions are constants in a local `internal object *ToolDescriptions`, in
  method order.
- `readOnly = true` only where the tool changes nothing; a tool that makes a file
  calls `keepOnShelf`, so it is not read-only.

## Prompt text

How the prompt is built: [`docs/architecture/prompt.md`](docs/architecture/prompt.md).

- Reuse [`common/Strings.kt`](src/main/kotlin/com/helltar/vusan/common/Strings.kt).
  Use `collapseWhitespaceAndCap(max)` where layout whitespace is noise (metadata,
  logs, snippets), `limitTo(max)` where inner whitespace matters, and
  `isEffectivelyBlank`, `sanitizeFilename` and `escapeHtml`.
- Structured text for a model goes in `xmlBlock(tag, content)`. Text quoted from a
  message also needs `neutralizePromptBlocks`, and a new block tag is added to its
  list.
- No plain markers such as `Reply context:` or `[Sent N images]`, because models
  parrot them.
- Never cut text a model writes for the bot to keep (a recap, a diary entry, a memory
  item). A side call goes through `completeWithin`; a tool argument that is too long
  is refused, so the model rewrites it.

## Documentation triggers

Update docs in the same change as the behavior, and read them before changing what
they describe:

| When you change | Update |
|---|---|
| The request lifecycle, a package boundary, delivery, scheduling, startup, or a core orchestrator (`AgentRunner`, `AgentFactory`, `ToolCatalogFactory`, `TelegramDelivery`, `TelegramOutputSender`, `TaskScheduler`) | its page under [`docs/architecture/`](docs/architecture.md); a new page gets a line in the index |
| An env var or its default or meaning | [`docs/configuration.md`](docs/configuration.md) and [`.env.example`](.env.example); a provider's own setup, [`docs/providers.md`](docs/providers.md) |
| What the sandbox or publishing does for a person | [`docs/sandbox.md`](docs/sandbox.md), [`docs/sites.md`](docs/sites.md); the [limits table](docs/sandbox.md#limits) lists only bounds enforced here |
| How Vusan behaves with people, and the numbers behind it | [`docs/chats.md`](docs/chats.md) |
| A user-visible capability | [`README.md`](README.md) Features: what it does, never which library, model, key or service enables it |
| A slash command (`telegram/TelegramCommands.kt` is the source of truth) | `Telegram commands` in `agent/SystemPrompt.kt`, `telegram/CommandMenu.kt` with a description per `Language` in `i18n/Messages`, and `docs/architecture/commands.md` |

The Regolith server documents its own limits, isolation, images and retention. Do not
restate them here, in docs or in LLM-facing descriptions.

## Kotlin style

detekt and ktlint enforce member order, raw strings, single blank lines and call-site
trailing commas. The rest is on you:

- Non-control-flow errors: `runCatching { … }.recoverCatching/onFailure/getOrNull`,
  preserving cancellation (re-throw `CancellationException`, or
  `Throwable.rethrowIfCancellation()`).
- `require`, `requireNotNull`, `check`, `checkNotNull` instead of throwing
  `IllegalArgumentException` or `IllegalStateException`.
- Null-safe expressions (`?.let`, `?:`, `takeIf`, `takeUnless`) over nested null
  ladders; no `!!`, prove non-null by a smart cast or `requireNotNull`.
- Kotlin idiom over Java: properties over `getFoo()`, `kotlin.time.Duration`
  (`delay(5.seconds)`) over `java.time.Duration`. No compiler warning suppressed
  without a reason.
- Logs delimit values as `key=[value]`, not `key="value"`.
- Class loggers (`val log = KotlinLogging.logger {}`) and class-private constants live
  in a `private companion object`; a top-level one only in a file without classes, a
  named utility logger such as `ToolGuard`, or beside the top-level helper using it.
- Comments are rare and say why: a non-obvious constraint, invariant or surprise.
  Never leave commented-out code.
- Blank lines carry meaning: one after a wrapped class header; one above a
  function-ending `return` with work above it, none in a small block; one around a
  multi-line `if`, `when`, `try`, `for` or `while` at the top of a function body.
- A parameter or argument list wrapped over several lines ends with a trailing comma,
  at the declaration site too, which ktlint leaves unchecked.

## Tests

- `kotlin.test` assertions; suspend tests use `runBlocking { … }` inside `@Test`.
- Test paths mirror production paths under `src/test/kotlin/...`, one focused
  `*Test.kt` per class or cohesive behavior.
- Never relax visibility, add `open` or add a production overload for a test: drive
  production entry points, or extract a pure algorithm to a top-level `internal`
  function.
- Shared routing, prompt construction, DB behavior and tool contracts deserve tests;
  docs-only edits do not.

## Commits

- Subject: `scope: imperative lowercase phrase`, no trailing period, at most ~65
  characters, e.g. `sandbox: cap output while draining the pipe`. It says what the
  commit does: `handle photo albums`, never `handled` or `handling`.
- Scope is the package or area (`telegram`, `agent`, `tools`, `outbox`, `tasks`,
  `infra`, `config`, `sandbox`, `docs`, `style`, `build` for Gradle and dependencies,
  `ci` for workflows), or a tool's own package (`youtube`, `files`). Omit it only for
  repo-wide changes.
- A body, wrapped at 72, only when the why is not obvious from the diff. Never mix
  unrelated work in one commit.
