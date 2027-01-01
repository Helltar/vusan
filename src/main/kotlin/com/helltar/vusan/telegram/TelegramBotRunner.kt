package com.helltar.vusan.telegram

import java.time.ZoneId
import com.helltar.vusan.infra.GroupUpgrade
import com.helltar.vusan.common.FileMemory
import com.helltar.vusan.telegram.callback.ForgetMenuHandler
import com.helltar.vusan.grouplog.ChatErasure
import kotlin.time.Duration.Companion.nanoseconds
import com.helltar.heartbeat.Heartbeat
import com.helltar.vusan.agent.AgentRunner
import com.helltar.vusan.agent.ChatFloor
import com.helltar.vusan.llm.FallbackInUse
import com.helltar.vusan.addressing.AmbientAddressing
import com.helltar.vusan.grouplog.GroupLogRepository
import com.helltar.vusan.common.rethrowIfCancellation
import com.helltar.vusan.request.AccessPolicy
import com.helltar.vusan.request.ChatRef
import com.helltar.vusan.request.ConversationScope
import com.helltar.vusan.request.UserRef
import com.helltar.vusan.scheduler.TaskScheduler
import com.helltar.vusan.telegram.callback.CallbackRouter
import com.helltar.vusan.telegram.callback.InlineChoiceHandler
import com.helltar.vusan.telegram.callback.OwnViewHandler
import com.helltar.vusan.telegram.callback.TaskMenuHandler
import com.helltar.vusan.telegram.callback.TaskTagHandler
import com.helltar.vusan.telegram.callback.TurnStopHandler
import com.helltar.vusan.telegram.callback.WidgetPress
import com.helltar.vusan.telegram.callback.WidgetQueryHandler
import com.helltar.vusan.telegram.delivery.TelegramDelivery
import com.helltar.vusan.telegram.delivery.isTelegramUnavailable
import com.helltar.vusan.telegram.inbound.VoiceTranscriber
import com.helltar.vusan.telegram.inbound.forumTopicIdOrNull
import com.helltar.vusan.telegram.inbound.isBotCommand
import com.helltar.vusan.telegram.inbound.isEphemeral
import com.helltar.vusan.telegram.inbound.isPerson
import com.helltar.vusan.telegram.inbound.isPrivateChat
import com.helltar.vusan.telegram.inbound.leadingBotCommandOrNull
import com.helltar.vusan.telegram.inbound.messageTextOrNull
import com.helltar.vusan.telegram.inbound.realReplyOrNull
import com.helltar.vusan.telegram.inbound.senderIdOrNull
import com.helltar.vusan.telegram.inbound.shouldHandle
import com.helltar.vusan.telegram.inbound.toGroupLogEntry
import com.helltar.vusan.telegram.tools.sticker.StickerCatalog
import com.helltar.vusan.tools.sandbox.SandboxClient
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.telegram.telegrambots.longpolling.TelegramBotsLongPollingApplication
import org.telegram.telegrambots.longpolling.exceptions.TelegramApiErrorResponseException
import org.telegram.telegrambots.longpolling.util.DefaultGetUpdatesGenerator
import org.telegram.telegrambots.longpolling.util.ExponentialBackOff
import org.telegram.telegrambots.longpolling.util.TelegramOkHttpClientFactory
import org.telegram.telegrambots.meta.TelegramUrl
import org.telegram.telegrambots.meta.api.objects.CallbackQuery
import org.telegram.telegrambots.meta.api.objects.Update
import org.telegram.telegrambots.meta.api.objects.message.Message
import org.telegram.telegrambots.meta.api.objects.polls.PollAnswer
import org.telegram.telegrambots.meta.generics.TelegramClient
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.concurrent.Executors
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

internal class TelegramBotRunner(
    private val client: TelegramClient,
    private val botToken: String,
    private val delivery: TelegramDelivery,
    private val agent: AgentRunner,
    private val taskMenu: TaskMenuHandler,
    private val inlineChoices: InlineChoiceHandler,
    private val scheduler: TaskScheduler,
    private val chatProfiles: ChatProfiles,
    private val accessPolicy: AccessPolicy,
    private val voiceTranscriber: VoiceTranscriber?,
    private val profile: BotProfile,
    fileMemory: FileMemory,
    private val stickerCatalog: StickerCatalog? = null,
    private val groupLog: GroupLogRepository? = null,
    private val polls: PollRegistry? = null,
    fallbackInUse: () -> FallbackInUse? = { null },
    // answers untagged group messages that are meant for the bot anyway; `null` is off.
    private val ambient: AmbientAddressing? = null,
    // the sandbox server's client where one is configured: `/sandbox` reads through it, and the command menu
    // lists that command only where there is one
    private val sandboxClient: SandboxClient? = null,
    // shared with the runner, which asks what this side reports
    private val floor: ChatFloor,
    // where the bot api is served: telegram's own server, or a local one
    private val telegramUrl: TelegramUrl = TelegramUrl.DEFAULT_URL,
    // shared with the task menu, so what one status learns about custom emoji holds for every button
    private val icons: InterfaceIcons,
    private val widgets: WidgetRegistry,
    // what `/forget` erases with, where a group log is kept
    erasure: ChatErasure? = null,
    // answers the button naming whose task a post is
    private val taskTags: TaskTagHandler? = null,
) {

    private val forgetMenu = erasure?.let { ForgetMenuHandler(client, it, groupLog?.zone ?: ZoneId.systemDefault()) }

    private val heartbeat = Heartbeat()

    private val spool = UpdateSpool(SPOOL_RETENTION)

    private val logOrder = Mutex()

    private val turns =
        AgentTurns(client, agent, delivery, inlineChoices, chatProfiles, voiceTranscriber, fileMemory, fallbackInUse, icons)

    private val turnStop = TurnStopHandler(client, agent)
    private val ownViews = OwnViewHandler(client, taskMenu, sandboxClient)
    private val callbacks =
        CallbackRouter(client, taskMenu, inlineChoices, turnStop, ownViews, turns, accessPolicy, forgetMenu, taskTags)
    private val commands = TelegramCommands(delivery, agent, taskMenu, ownViews, sandboxClient, forgetMenu, accessPolicy)
    private val widgetQueries = WidgetQueryHandler(client, widgets, accessPolicy, turns::dispatchWidgetRequest)

    private val gate = MessageGate(accessPolicy, floor, ambient, agent, profile)
    private val dispatcher = MessageDispatcher(client, delivery, gate, turns, commands, voiceTranscriber)

    suspend fun start(scope: CoroutineScope): Job {
        log.info {
            "Bot started: as=[${profile.usernames.joinToString(", ").ifEmpty { profile.userId.toString() }}] allowedIds=[${accessPolicy.allowed.sorted().joinToString(", ")}]"
        }

        if (accessPolicy.banned.isNotEmpty()) {
            log.info { "Banned: ids=[${accessPolicy.banned.sorted().joinToString(", ")}]" }

            // an id on both lists is a config mistake: the ban wins, so name it.
            accessPolicy.contradictory.takeIf { it.isNotEmpty() }?.let {
                log.warn { "ids in both ALLOWED_IDS and BANNED_IDS stay banned: ${it.sorted()}" }
            }
        }

        // long polling runs on okhttp threads; a channel moves updates into coroutines for dispatch and album
        // aggregation.
        val updates = Channel<Update>(Channel.UNLIMITED)

        // library defaults except the backoff, whose default reaches fifteen minutes between attempts and
        // keeps the bot deaf that long after telegram is back. this one never gives up and stays short enough
        // that a timed-out poll plus the wait beats the heartbeat's staleness limit.
        val longPolling =
            TelegramBotsLongPollingApplication(
                ::JsonMapper,
                TelegramOkHttpClientFactory.DefaultOkHttpClientCreator(),
                Executors::newSingleThreadScheduledExecutor,
            ) {
                ExponentialBackOff.Builder()
                    .setMaxIntervalMillis(POLL_BACKOFF_CAP.inWholeMilliseconds.toInt())
                    .setMaxElapsedTimeMillis(Int.MAX_VALUE)
                    .build()
            }

        // what the last run received and never handled, queued before the first poll. telegram redelivers
        // whatever the last run never confirmed, so the poll callback drops those ids: a button press, a
        // widget vote or a poll answer has no per-message claim to stop it being handled twice.
        val owed = spool.drain()
        val replayed = owed.mapTo(HashSet()) { it.updateId }

        owed.forEach { updates.trySend(it) }

        // a start given up on takes its polling threads along; past here the job below closes them
        runCatching { registerForUpdates(longPolling, updates, replayed) }
            .onFailure { runCatching { longPolling.close() } }
            .getOrThrow()

        // handlers inherit this dispatcher instead of the single-threaded event loop of `suspend main`.
        return scope.launch(Dispatchers.Default) {
            try {
                heartbeat.start()

                // beside the updates, not ahead of them: it is a dozen calls, and an ephemeral command waiting
                // behind them can miss the fifteen seconds it may be answered in
                launch { client.publishCommandMenu(sandboxClient != null, accessPolicy.owner?.id.takeIf { forgetMenu != null }) }

                processUpdates(updates, profile)
            } finally {
                heartbeat.close()

                runCatching { longPolling.close() }
                    .onFailure { log.warn(it) { "failed to stop long polling cleanly" } }
            }
        }
    }

    private suspend fun registerForUpdates(
        longPolling: TelegramBotsLongPollingApplication,
        updates: SendChannel<Update>,
        replayed: Set<Int>,
    ) {
        // the heartbeat hooks into the generator, which the session calls before every poll: the consumer is
        // skipped on an empty batch, so a quiet bot would look dead.
        // getMe has already proved the token, so a deleteWebhook failure here is telegram's and is waited
        // out. a session whose start failed stays registered and would be refused a second time, hence the
        // unregister.
        waitingOutTelegram("deleteWebhook", isOutage = { it.isTelegramUnavailable() || it is TelegramApiErrorResponseException }) {
            runInterruptible(Dispatchers.IO) {
                runCatching {
                    longPolling.registerBot(
                        botToken,
                        { telegramUrl },
                        heartbeat.beatOn(DefaultGetUpdatesGenerator()),
                    ) { batch ->
                        // blocking on purpose: the batch must be on disk before returning, because returning
                        // lets the next request confirm it to telegram. the session polls again only after
                        // this, so nothing else waits.
                        // one replayed already is not recorded again: nothing would settle it, and the next
                        // start would replay it once more
                        val fresh = batch.filter { it.updateId !in replayed }
                        runBlocking { spool.record(fresh) }

                        fresh.forEach { updates.trySend(it) }
                    }
                }.onFailure { runCatching { longPolling.unregisterBot(botToken) } }.getOrThrow()
            }
        }
    }

    // for select's onTimeout, experimental but long-stable.
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun processUpdates(updates: ReceiveChannel<Update>, profile: BotProfile) = supervisorScope {
        val batches = MessageBatches()

        // a run of lines is one message to the agent when any of them calls the bot. an unaddressed run is
        // handled line by line, so ambient addressing judges single lines.
        fun launchLines(parts: List<Message>) {
            if (parts.size > 1 && parts.any { shouldHandle(it, profile.userId, profile.usernames) })
                launchHandling(parts.last()) { dispatcher.handleTextBatch(parts, profile) }
            else
                parts.forEach { part -> launchHandling(part) { dispatcher.dispatch(part, profile) } }
        }

        // the updates of a batch are settled only here: until its turn starts it is work nobody began, and a
        // restart still owes it
        suspend fun launchBatch(batch: MessageBatches.Batch) {
            batch.updateIds.forEach { spool.settle(it) }

            when (batch.kind) {
                MessageBatches.Kind.ALBUM -> launchHandling(batch.parts.first()) { dispatcher.handleGalleryUpdate(batch.parts, profile) }
                MessageBatches.Kind.LINES -> launchLines(batch.parts)
            }
        }

        while (isActive) {
            val update =
                if (batches.isEmpty) {
                    updates.receiveCatching().getOrNull() ?: break
                } else {
                    // select resolves receive vs timeout atomically; canceling a suspended receive (as
                    // withTimeout would) can drop an element already taken. null on both timeout and close.
                    select {
                        updates.onReceiveCatching { it.getOrNull() }
                        onTimeout(batches.nextDueIn) { null }
                    } ?: run {
                        if (updates.isClosedForReceive) break

                        batches.takeDue().forEach { launchBatch(it) }
                        continue
                    }
                }

            // settled before it is handled: an interrupted turn is never replayed, and the spool only carries work
            // nobody started. a part of a batch waits for the rest, and is settled with them.
            val batchKey = update.message?.batchKeyOrNull()
            if (batchKey == null) spool.settle(update.updateId)

            val widgetQuery = update.widgetQuery?.let(::WidgetPress) ?: update.sharedWidgetQuery?.let(::WidgetPress)

            if (widgetQuery != null) {
                launchWidgetQueryHandling(widgetQuery)
                continue
            }

            val pollAnswer = update.pollAnswer

            if (pollAnswer != null) {
                recordPollAnswer(pollAnswer)
                continue
            }

            val callback = update.callbackQuery

            if (callback != null) {
                launchCallbackHandling(callback)
                continue
            }

            val membership = update.myChatMember

            if (membership != null) {
                chatProfiles.forget(membership.chat.id)
                handleBotMembership(scheduler, membership)
                continue
            }

            val edited = update.editedMessage

            if (edited != null) {
                if (!gate.passesAllowlist(edited)) continue

                recordGroupLog(edited, edited = true)

                if (edited.startsTurnOnEdit())
                    launchHandling(edited) { dispatcher.dispatch(edited, profile) }

                continue
            }

            val message = update.message ?: continue

            // ahead of the allowlist, which does not name the new id yet, and of anything said under that id
            val upgrade = message.groupUpgradeOrNull()

            if (upgrade != null) {
                followGroupUpgrade(upgrade)
                continue
            }

            // ahead of the allowlist: lines from people the bot does not answer still show the chat is awake.
            message.reportToFloor()

            if (!gate.passesAllowlist(message)) {
                spool.settle(update.updateId)
                continue
            }

            recordGroupLog(message)
            learnSticker(message)

            // anything else from this person comes after their pending lines.
            if (batchKey?.kind != MessageBatches.Kind.LINES)
                message.linesKeyOrNull()?.let(batches::take)?.let { launchBatch(it) }

            if (batchKey != null)
                batches.add(batchKey.kind, batchKey.key, message, update.updateId)?.let { launchBatch(it) }
            else
                launchHandling(message) { dispatcher.dispatch(message, profile) }
        }

        batches.takeAll().forEach { launchBatch(it) }
    }

    private suspend fun followGroupUpgrade(upgrade: GroupUpgradeNotice) {
        val (from, to) = upgrade

        // the ban names the old id alone: moved, the group's tasks would fire again under one it does not name
        if (accessPolicy.bans(from, null)) {
            log.warn { "banned chat=[$from] is a supergroup now: its data stays behind, and BANNED_IDS must name its new id=[$to] too" }
            return
        }

        runCatching { GroupUpgrade.move(from.id, to.id) }
            .onSuccess { log.info { "group upgraded: from=[$from] to=[$to] tasks=[${it.tasks}] logLines=[${it.logLines}]" } }
            .onFailure {
                it.rethrowIfCancellation()
                log.error(it) { "could not move what is kept of chat=[$from] to its new id=[$to]" }
            }

        if (accessPolicy.allows(from, null) && !accessPolicy.allows(to, null)) {
            log.warn { "chat=[$from] is a supergroup now and is not answered until ALLOWED_IDS names its new id=[$to]" }
        }
    }

    private class BatchKey(val kind: MessageBatches.Kind, val key: String)

    // the album or the run of lines this message is a part of, or null when it stands alone
    private fun Message.batchKeyOrNull(): BatchKey? =
        mediaGroupId?.let { BatchKey(MessageBatches.Kind.ALBUM, "album:$chatId:$it") }
            ?: linesKeyOrNull()?.takeIf { joinsTextBatch() }?.let { BatchKey(MessageBatches.Kind.LINES, it) }

    // one person's lines in one chat and topic; a message without a sender of its own joins no run.
    private fun Message.linesKeyOrNull(): String? =
        senderIdOrNull()?.let { "lines:$chatId:${forumTopicIdOrNull ?: 0}:$it" }

    // recorded before [shouldHandle], because the messages worth recapping are the ones nobody addressed to
    // the bot, and before album buffering so each part is logged.
    private fun CoroutineScope.recordGroupLog(message: Message, edited: Boolean = false) {
        val repository = groupLog ?: return
        // an ephemeral command was said to the bot alone, not to the chat.
        if (message.isPrivateChat || message.isEphemeral) return

        val entry = message.toGroupLogEntry() ?: return

        // an edit changes what the chat said; otherwise a later recap keeps quoting text that is gone.
        // in the order they came: an edit written ahead of its message would find nothing to change and be lost.
        // started on the loop itself, each takes its place at the lock before the next one is read
        launchHandling(message, CoroutineStart.UNDISPATCHED) {
            logOrder.withLock { if (edited) repository.recordEdit(entry) else repository.record(entry) }
        }
    }

    // every person's group line, addressed or not, allowed or not: anyone but the one the bot has been
    // answering hands the floor back. shared accounts (an anonymous admin, a linked channel, another bot)
    // hand nothing back.
    private fun Message.reportToFloor() {
        if (isPrivateChat || senderChat != null) return
        val sender = from?.takeUnless { it.isBot } ?: return

        floor.lineFrom(ChatRef(chatId), forumTopicIdOrNull, UserRef(sender.id))
    }

    // a vote reaches no dispatch path, so without this the bot would ask a question in a group and never
    // learn the answers. it goes into the transcript like a message.
    private fun CoroutineScope.recordPollAnswer(answer: PollAnswer) {
        val repository = groupLog ?: return
        val registry = polls ?: return

        launch {
            runCatching {
                registry.find(answer.pollId)
                    ?.let { answer.toGroupLogEntry(it) }
                    ?.let { repository.record(it) }
            }.onFailure {
                it.rethrowIfCancellation()
                log.warn(it) { "failed to record an answer to poll id=[${answer.pollId}]" }
            }
        }
    }

    // learned even from messages not addressed to the bot: in a group, the stickers people send each other
    // are the only view of what they use. only the set is recorded, never who sent it.
    private fun CoroutineScope.learnSticker(message: Message) {
        val catalog = stickerCatalog ?: return
        val sticker = message.sticker ?: return

        launchHandling(message) { catalog.observe(message.chatId, sticker) }
    }

    // one bad update must neither kill the polling loop nor cancel sibling handlers.
    private fun CoroutineScope.launchHandling(
        message: Message,
        start: CoroutineStart = CoroutineStart.DEFAULT,
        block: suspend () -> Unit,
    ) {
        launch(start = start) {
            runCatching { block() }
                .onFailure { e ->
                    e.rethrowIfCancellation()
                    log.error(e) { "update handling failed for chat=${message.chatId} msg=${message.messageId}" }
                }
        }
    }

    private fun CoroutineScope.launchCallbackHandling(callback: CallbackQuery) {
        launch {
            runCatching { callbacks.route(callback) }
                .onFailure { error ->
                    error.rethrowIfCancellation()
                    log.error(error) {
                        "callback handling failed for data=[${callback.data}] chat=${callback.message?.chatId} " +
                                "msg=${callback.message?.messageId} user=${callback.from?.id}"
                    }
                }
        }
    }

    // telegram shows the widget a timeout after 15 seconds without an answer, so a press never waits behind
    // the update loop.
    private fun CoroutineScope.launchWidgetQueryHandling(query: WidgetPress) {
        launch {
            runCatching { widgetQueries.handle(query) }
                .onFailure { error ->
                    error.rethrowIfCancellation()
                    log.error(error) { "widget query handling failed for data=[${query.data}] user=[${query.from.id}]" }
                }
        }
    }

    private fun Message.startsTurnOnEdit(): Boolean =
        startsTurnOnEdit(
            sentAt = Instant.ofEpochSecond(date.toLong()),
            editedAt = editDate?.let { Instant.ofEpochSecond(it.toLong()) },
            now = Instant.now(),
            window = EDIT_TURN_WINDOW,
            isCommand = messageTextOrNull()?.let(::isBotCommand) == true,
            inAlbum = mediaGroupId != null,
        )

    private companion object {
        // how long an edit may still start a turn. the reply anchors to the original message, so past this
        // the exchange has moved on.
        val EDIT_TURN_WINDOW = 5.minutes

        // the oldest leftover message from the previous run still answered; an answer hours late reads worse
        // than the silence already given. shorter than telegram's 24-hour hold on purpose.
        val SPOOL_RETENTION = 30.minutes

        // the longest wait between failed polls before jitter, which adds up to half. with the 100-second
        // read timeout, a cycle stays under the heartbeat's three minutes.
        val POLL_BACKOFF_CAP = 30.seconds

        val log = KotlinLogging.logger {}
    }
}

/**
 * Whether an edited message should start a turn: only when the edit is what addressed the message to the bot,
 * someone adding a forgotten mention.
 *
 * The caller still applies `shouldHandle` and the one-turn-per-message claim, so this decides only what the
 * edit itself changes.
 */
internal fun startsTurnOnEdit(
    sentAt: Instant,
    editedAt: Instant?,
    now: Instant,
    window: Duration,
    isCommand: Boolean,
    inAlbum: Boolean,
): Boolean {
    // without an edit_date this is not an edit at all.
    if (editedAt == null) return false

    // the reply lands under the message, so the message's own age decides; a redelivered old message reads
    // the same. edit_date is never earlier, so this bounds the edit too.
    if (now.isAfter(sentAt.plusMillis(window.inWholeMilliseconds))) return false

    // a command is invoked by sending it: an edited-in `/clear` would wipe a history nobody asked to.
    if (isCommand) return false

    // an album is answered as a whole, off the captioned part.
    return !inAlbum
}

/**
 * Whether this message joins a person's run of lines: a plain text on its own, so not a command, reply,
 * forward, edit, media or ephemeral message. Lines from one person in one chat and topic within
 * `LINES_QUIET_PERIOD` of each other are one message to the agent. A shared sender (anonymous admins,
 * channels) never joins: two people would be read as one.
 */
internal fun Message.joinsTextBatch(): Boolean =
    text != null &&
            from?.isPerson == true &&
            editDate == null &&
            !isEphemeral &&
            forwardOrigin == null &&
            realReplyOrNull == null &&
            messageTextOrNull()?.leadingBotCommandOrNull() == null

/** A group that became a supergroup, by its old id and its new one. */
internal data class GroupUpgradeNotice(val from: ChatRef, val to: ChatRef)

// telegram says so twice, in the old chat and in the new one, and either may be the only one to arrive
internal fun Message.groupUpgradeOrNull(): GroupUpgradeNotice? =
    migrateToChatId?.let { GroupUpgradeNotice(ChatRef(chatId), ChatRef(it)) }
        ?: migrateFromChatId?.let { GroupUpgradeNotice(ChatRef(it), ChatRef(chatId)) }

internal fun Message.senderRefOrNull(): UserRef? = senderIdOrNull()?.let(::UserRef)

internal fun Message.conversationScopeOf(userId: Long): ConversationScope =
    ConversationScope(UserRef(userId), ChatRef(chatId))
