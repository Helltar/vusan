package com.helltar.vusan.agent

import com.helltar.vusan.outbox.AgentResult
import com.helltar.vusan.tools.ToolActivity
import com.helltar.vusan.grouplog.GroupLogFiles
import com.helltar.vusan.request.AttachedFile
import com.helltar.vusan.conversation.*
import com.helltar.vusan.memory.MemoryRepository
import com.helltar.vusan.memory.memoryOwner
import com.helltar.vusan.llm.Message
import com.helltar.vusan.common.collapseWhitespaceAndCap
import com.helltar.vusan.common.limitTo
import com.helltar.vusan.common.rethrowIfCancellation
import com.helltar.vusan.llm.isContextOverflow
import com.helltar.vusan.llm.llmFailure
import com.helltar.vusan.config.ConversationConfig
import com.helltar.vusan.i18n.Messages
import com.helltar.vusan.outbox.BotOutbox
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.request.ChatRef
import com.helltar.vusan.request.ConversationScope
import com.helltar.vusan.request.RequestContext
import com.helltar.vusan.tools.ToolCatalogFactory
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import java.time.Instant
import java.time.temporal.ChronoUnit
import com.helltar.vusan.conversation.ConversationCompactor
import com.helltar.vusan.conversation.ConversationPlanner
import com.helltar.vusan.conversation.ConversationRepository
import com.helltar.vusan.conversation.PromptConversation
import com.helltar.vusan.conversation.SentConversations
import com.helltar.vusan.tools.TurnNarrator
import com.helltar.vusan.tools.TurnShelf
import com.helltar.vusan.tools.TurnToolBudget

private const val EMERGENCY_SUMMARY_MAX_CHARS = 1_500
private const val LOG_REPLY_MAX_CHARS = 300
private const val PROVIDER_ERROR_LOG_MAX_CHARS = 300

class AgentRunner(
    private val agentFactory: AgentFactory,
    private val toolCatalogFactory: ToolCatalogFactory,
    private val conversation: ConversationRepository,
    private val memory: MemoryRepository,
    conversationCompactor: ConversationCompactor,
    private val conversationConfig: ConversationConfig = ConversationConfig(),
    // what the chat adds to a turn's prompt: the diary, the recent chat, the sticker shortlist
    private val surroundings: TurnSurroundings = TurnSurroundings(),
    // the answering model when it is not the one the system prompt names, so a fallback turn does not claim
    // to be the primary.
    private val fallbackModelInUse: () -> String? = { null },
    // the ceiling all conversations share; each turn is an LLM call plus tools. no default, so serving one
    // turn at a time is never discovered under load.
    maxConcurrentTurns: Int,
    // how long one person may keep a group to themselves; shared with `telegram/`, which reports the chat's
    // other lines
    private val floor: ChatFloor = ChatFloor(),
    // the files of the group log's messages, which a group turn's tools take as `message:<number>`
    private val groupLogFiles: GroupLogFiles? = null,
) {

    private val planner = ConversationPlanner(conversation, conversationCompactor)
    private val admission = TurnAdmission(maxConcurrentTurns)

    // the last request of each conversation, for providers that read back only what a request repeats
    private val sentConversations = SentConversations().takeIf { agentFactory.continuesLastRequest }

    // the lock is always taken before a place: a turn holding a place is running and waits for nothing, so no
    // cycle, and one person's lines cost others no places.
    private val conversationLocks = ConversationLocks<ConversationScope>(MAX_QUEUED_TURNS_PER_CONVERSATION)
    private val running = RunningTurns<ConversationScope>()

    suspend fun handle(
        request: AgentRequest,
        onToolStarting: (activity: ToolActivity?) -> Unit = {},
        narrator: TurnNarrator? = null,
    ): AgentResult {
        val key = request.context.scope
        val messages = Messages.of(request.context.language)

        // an untagged message may not have been for the bot, so it is turned away silently: "hold on" in
        // someone else's conversation is worse than nothing.
        fun refusal(reply: String): AgentResult {
            if (!request.context.ambient) return AgentResult(outputs = emptyList(), comment = reply)

            log.info {
                "ambient message turned away unanswered: chat=${request.context.chat.id} user=${request.context.sender.id}"
            }

            return AgentResult(outputs = emptyList(), comment = null)
        }

        // decided before queuing, so an unanswered message holds no place. silent whoever sent it: the
        // stretch's last answer already said so.
        val verdict = floor.admit(request.context)
        val lastAnswerOfStretch = verdict == ChatFloor.Verdict.LAST_ANSWER

        if (verdict == ChatFloor.Verdict.CLOSED) {
            log.info {
                "floor closed: left unanswered, this sender alone has had the chat for a while; " +
                        "chat=${request.context.chat.id} user=${request.context.sender.id}"
            }

            return AgentResult(outputs = emptyList(), comment = null)
        }

        // counted before queuing too, so a turn that ends without answering (refused, silent, failed,
        // stopped) gives its count back, and a stretch never closes on an answer nobody got
        var answered = false

        // tracked from the queue on, so a stop also cancels the person's waiting messages instead of letting
        // the next start.
        val result =
            try {
                running.track(key) {
                    conversationLocks.withLockIfRoom(key) {
                        admission.admit {
                            runAgent(request, onToolStarting, narrator, lastAnswerOfStretch)
                                .also { answered = it.answeredInChat }
                        } ?: refusal(messages.overloadedReply)
                    }
                }
            } finally {
                if (!answered) floor.unanswered(request.context)
            }

        return result ?: refusal(messages.busyReply)
    }

    /** Starts the worker that recaps a conversation once a turn left it longer than it keeps raw. */
    fun launchRecapsIn(scope: CoroutineScope): Job =
        planner.launchIn(scope)

    /** Whether this conversation has a turn running or queued. */
    fun hasTurnUnderWay(scope: ConversationScope): Boolean =
        running.holds(scope)

    /** Whether anyone in this chat has a turn running or queued. */
    fun hasTurnUnderWayIn(chat: ChatRef): Boolean =
        running.holdsAny { it.chat == chat }

    /**
     * Cancels the running turn and the person's queued messages, and reports whether there was anything. The
     * model call, the tool and whatever it started are children of one job. A sandbox command outlives it on
     * its machine, bounded by its own timeout, and the model can list and cancel those.
     */
    fun stop(scope: ConversationScope): Boolean =
        running.cancel(scope)

    suspend fun handleQueued(
        request: AgentRequest,
        onToolStarting: (activity: ToolActivity?) -> Unit = {},
        narrator: TurnNarrator? = null,
    ): AgentResult {
        val key = request.context.scope

        // a queued turn waits for its place instead of being refused, and takes it after the lock as in
        // `handle`.
        return conversationLocks.withLock(key) {
            admission.admitQueued { running.track(key) { runAgent(request, onToolStarting, narrator) } }
        }
    }

    // a turn persists its history under this lock, so `/clear` must take it too or an in-flight turn would
    // append itself back. keyed per conversation, so the same person in two chats is served in both.
    suspend fun clearConversation(scope: ConversationScope) {
        conversationLocks.withLock(scope) {
            conversation.clear(scope)
            sentConversations?.forget(scope)
        }
    }

    /** Drops the requests kept for every conversation in [chat], after what they carried was erased. */
    fun forgetSentRequestsIn(chat: ChatRef) {
        sentConversations?.forgetChat(chat)
    }

    private suspend fun runAgent(
        request: AgentRequest,
        onToolStarting: (activity: ToolActivity?) -> Unit,
        narrator: TurnNarrator?,
        lastAnswerOfStretch: Boolean = false,
    ): AgentResult {
        val context = request.context
        val turn = prepare(request, narrator, lastAnswerOfStretch)
        val outbox = turn.outbox
        val record = TurnRecord()

        val answer =
            try {
                runWithOverflowRetry(turn, record, onToolStarting)
            } catch (e: Throwable) {
                e.rethrowIfCancellation()
                // logs the cause either way; the reply is used only when nothing was delivered.
                val failureReply = replyForAgentFailure(context, e)

                // an announced plan is a promise, not an answer, so a turn with nothing else owes the reason
                // it stopped; otherwise the chat sees "building it now…" followed by silence.
                if (!outbox.hasAnswered) {
                    return AgentResult(outputs = outbox.pending, comment = failureReply, failed = true)
                }

                // an answer is already queued or in the chat: keep it instead of the canned failure, and
                // finish normally so the work reaches history and a scheduled task counts the attempt as
                // delivered.
                log.warn {
                    "agent.run failed after partial delivery for chat=${context.chat.id} user=${context.sender.id}; " +
                            "finishing with what it already answered, ${outbox.pending.size} output(s) still queued"
                }

                ""
            }

        log.info {
            "token usage: chat=${context.chat.id} user=${context.sender.id} ${tokenUsageLogSummary(record.tokenUsages)}"
        }

        val outputs = outbox.pending
        val comment = extractFinalComment(answer, outputs)

        if (outputs.isEmpty() && comment.isNullOrBlank()) {
            log.info {
                "agent produced no output for chat=${context.chat.id} user=${context.sender.id}; staying silent" +
                        (if (context.ambient) " ambient=[true]" else "") +
                        outbox.silence?.let { " why=[${it.collapseWhitespaceAndCap(LOG_REPLY_MAX_CHARS)}]" }.orEmpty()
            }

            // a declared silence is an answer, kept with its message so the next turn sees it was asked to be
            // quiet. a turn that merely delivered nothing (a message not for it) leaves no trace
            if (outbox.silence == null) return AgentResult(outputs = emptyList(), comment = null)
        }

        val assistantText = assistantTextForHistory(outputs, comment)

        log.info {
            "agent reply: chat=${context.chat.id} user=${context.sender.id} " +
                    "outputs=[${outputsLogSummary(outputs)}] " +
                    "text=[${assistantText?.collapseWhitespaceAndCap(LOG_REPLY_MAX_CHARS).orEmpty()}]"
        }

        store(turn, record, assistantText)

        return AgentResult(outputs, comment, outbox.redirectToPrivate)
    }

    // everything the turn is built from, read while it holds the conversation
    private suspend fun prepare(request: AgentRequest, narrator: TurnNarrator?, lastAnswerOfStretch: Boolean): PreparedTurn {
        val context = request.context
        val prompt = request.input.prompt(context.attachedFiles, agentFactory.sandbox)
        val userMemory = if (context.sender.isPerson) memory.load(context.user.memoryOwner) else emptyList()
        val chatMemory = if (context.chat.isPrivate) emptyList() else memory.load(context.chatRef.memoryOwner)
        val memoryFingerprint = (userMemory to chatMemory).hashCode()

        // both before anything that shows the history or the log to the model
        val erasuresSeen = sentConversations?.erasuresOf(context.chatRef) ?: 0
        val historyRevision = conversation.revisionForTurn(context.scope)

        val outbox = BotOutbox(context.chat.capabilities)
        if (request.replyPrivately) outbox.useDirectMessages()

        val toolBudget = TurnToolBudget(agentFactory.liveToolResultMaxTokens)
        val shelf = TurnShelf(context.attachedFiles, loggedFile = loggedFilesOf(context))
        val toolCatalog = toolCatalogFactory.buildCatalog(context, outbox, toolBudget, shelf, narrator, request.toolGroups)

        val currentTurn =
            currentTurnPrompt(
                userInput = prompt,
                context = context,
                // the turn is stored after the run, so this still points at the previous exchange.
                previousExchangeAt = conversation.lastInteractionAt(context.scope),
                lastAnswerOfStretch = lastAnswerOfStretch,
                userMemory = userMemory,
                chatMemory = chatMemory,
                leftAloneUntil = surroundings.leftAloneUntil(context),
                diary = surroundings.diaryFor(context),
                recentChat = surroundings.recentChatFor(context),
                stickerCatalog = surroundings.stickerCatalogFor(context),
                toolGroups = toolCatalog.menu(),
                fallbackModel = fallbackModelInUse(),
            )

        val preparation = agentFactory.prepare(toolCatalog, currentTurn)
        val plan = planner.planForPrompt(context.scope, preparation.tokenBudget.conversationTokens)

        val continued =
            sentConversations?.continuation(
                scope = context.scope,
                systemPrompt = preparation.systemPrompt,
                newestStoredInteractionId = plan.newestInteractionId,
                memoryFingerprint = memoryFingerprint,
                storedHistoryTokens = plan.estimatedTokens,
                historyBudget = preparation.tokenBudget.conversationTokens,
                rawRetentionCutoff = rawRetentionCutoff(),
            )

        // the labels of the continued request are in it, so this turn's numbering carries on
        continued?.let { shelf.numberFrom(it.nextCall) }

        val turn =
            PreparedTurn(
                context = context,
                historyEntry = request.input.historyEntry(context.attachedFiles, agentFactory.sandbox),
                currentTurn = currentTurn,
                preparation = preparation,
                plan = plan,
                continued = continued,
                outbox = outbox,
                toolBudget = toolBudget,
                shelf = shelf,
                memoryFingerprint = memoryFingerprint,
                erasuresSeen = erasuresSeen,
                historyRevision = historyRevision,
            )

        log.info {
            "prompt history loaded: " +
                    turn.historySummary(agentFactory.conversationCacheKey(context.scope), prompt.length, userMemory.size, chatMemory.size)
        }

        log.info { "prompt context plan: ${turn.contextPlanSummary()}" }

        return turn
    }

    private fun loggedFilesOf(context: RequestContext): (suspend (Int) -> AttachedFile)? =
        groupLogFiles?.takeUnless { context.chat.isPrivate }?.let { files -> { id -> files.file(context.chatRef, id) } }

    // a request the window refused goes once more with the recap alone, but never after a tool ran or something
    // was queued, which would do both twice
    private suspend fun runWithOverflowRetry(
        turn: PreparedTurn,
        record: TurnRecord,
        onToolStarting: (activity: ToolActivity?) -> Unit,
    ): String {
        val conversation = turn.plan.prompt

        return try {
            run(turn, conversation, turn.continued?.messages, record, onToolStarting)
        } catch (e: Throwable) {
            e.rethrowIfCancellation()

            val emergencyConversation =
                PromptConversation(
                    summary = conversation.summary?.limitTo(EMERGENCY_SUMMARY_MAX_CHARS),
                    turns = emptyList(),
                )

            val safeToRetry =
                e.isContextOverflow() &&
                        (turn.continued != null || conversation != emergencyConversation) &&
                        record.toolEvents.isEmpty() &&
                        turn.outbox.pending.isEmpty()

            if (!safeToRetry) throw e

            log.warn { "context limit exceeded for ${turn.context.scope}; retrying once with recap only" }
            run(turn, emergencyConversation, continued = null, record, onToolStarting)
        }
    }

    private suspend fun run(
        turn: PreparedTurn,
        conversation: PromptConversation,
        continued: List<Message>?,
        record: TurnRecord,
        onToolStarting: (activity: ToolActivity?) -> Unit,
    ): String {
        val agentTurn =
            agentFactory.build(
                scope = turn.context.scope,
                conversation = conversation,
                continued = continued,
                preparation = turn.preparation,
                outbox = turn.outbox,
                toolBudget = turn.toolBudget,
                toolEvents = { record.toolEvents += it },
                tokenUsage = { record.tokenUsages += it },
                onToolStarting = onToolStarting,
                mayStaySilent = turn.context.ambient,
                shelf = turn.shelf,
            )

        return agentTurn.run(turn.currentTurn).also { record.sent = agentTurn.sent }
    }

    // the exchange into history, its request kept for the next turn where the provider needs that, and what is
    // past retention out
    private suspend fun store(turn: PreparedTurn, record: TurnRecord, assistantText: String?) {
        val context = turn.context
        val turns = buildTurns(turn.historyEntry, record.toolEvents, assistantText)

        if (turns.isNotEmpty()) {
            val stored = conversation.appendInteraction(context.scope, turns, readAtRevision = turn.historyRevision)
            if (stored != null) planner.recapLater(context.scope, turn.preparation.tokenBudget.conversationTokens)

            keepSentRequest(turn, record, stored)
        }

        val pruned =
            conversation.pruneCompacted(
                scope = context.scope,
                maxStoredInteractions = ConversationRepository.MAX_STORED_INTERACTIONS,
                rawRetentionCutoff = rawRetentionCutoff(),
            )

        if (pruned > 0) {
            log.info { "history raw retention pruned: user=${context.sender.id} interactions=$pruned" }
        }
    }

    // a run that threw left nothing to continue, and its stored history is not in the kept request
    private fun keepSentRequest(turn: PreparedTurn, record: TurnRecord, storedInteractionId: String?) {
        val kept = sentConversations ?: return
        val scope = turn.context.scope

        if (storedInteractionId == null || record.sent.isEmpty()) return kept.forget(scope)

        val oldestTurnAt = turn.continued?.oldestTurnAt ?: turn.plan.oldestIncludedAt ?: Instant.now()

        kept.remember(
            scope,
            SentConversations.Sent(record.sent, storedInteractionId, turn.shelf.nextNumber, turn.memoryFingerprint, oldestTurnAt),
            turn.erasuresSeen,
        )
    }

    private fun rawRetentionCutoff(): Instant = Instant.now().minus(conversationConfig.retentionDays.toLong(), ChronoUnit.DAYS)

    // picks the user-facing reply and logs. provider errors arrive as large JSON, so one capped WARN line; a
    // transient overload (429/503) gets "try again", anything else the generic fallback, with a full trace
    // for unexpected failures since they point at bugs.
    private fun replyForAgentFailure(context: RequestContext, e: Throwable): String {
        val messages = Messages.of(context.language)

        // a refusal is an answer, not an error, so there is no provider error to read
        generateSequence(e) { it.cause }.filterIsInstance<ModelRefusal>().firstOrNull()?.let { refusal ->
            log.warn { "model declined the request for chat=${context.chat.id} user=${context.sender.id}: reason=[${refusal.reason.orEmpty()}]" }
            return messages.contentPolicyReply
        }

        val failure = e.llmFailure()

        if (failure == null) {
            log.error(e) { "agent.run failed for chat=${context.chat.id} user=${context.sender.id}" }
            return messages.fallbackErrorReply
        }

        // a dead sign-in (an expired or revoked ChatGPT session included) is the operator's to fix, the rest
        // the provider's
        log.warn {
            "agent.run provider error for chat=${context.chat.id} user=${context.sender.id}: failure=[$failure] " +
                    e.message?.collapseWhitespaceAndCap(PROVIDER_ERROR_LOG_MAX_CHARS)
        }

        return messages.failureReply(failure)
    }

    private companion object {
        val log = KotlinLogging.logger {}

        // how many turns may wait behind a running one before the next is told to hold on.
        const val MAX_QUEUED_TURNS_PER_CONVERSATION = 3
    }
}

// whether the turn put a line of its own in the chat: a reaction adds none, what went to the private chat
// stands elsewhere, and a failed run's canned reply is no answer
private val AgentResult.answeredInChat: Boolean
    get() =
        !failed &&
                ((!comment.isNullOrBlank() && !commentToPrivate) ||
                        outputs.any { !it.toPrivate && it.output !is BotOutput.Reaction })
