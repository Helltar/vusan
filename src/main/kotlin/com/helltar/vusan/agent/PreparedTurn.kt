package com.helltar.vusan.agent

import com.helltar.vusan.conversation.ConversationPlan
import com.helltar.vusan.conversation.SentConversations
import com.helltar.vusan.llm.Message
import com.helltar.vusan.llm.TokenUsage
import com.helltar.vusan.outbox.BotOutbox
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.outbox.OutboxItem
import com.helltar.vusan.request.RequestContext
import com.helltar.vusan.tools.TurnShelf
import com.helltar.vusan.tools.TurnToolBudget

/**
 * A turn ready to ask the model: what it is sent, what its tools write into, and how storage stood when it
 * began, which decides whether it may write back what it was built from.
 */
internal class PreparedTurn(
    val context: RequestContext,
    // what history keeps of the request
    val historyEntry: String,
    val currentTurn: String,
    val preparation: AgentPromptPreparation,
    val plan: ConversationPlan,
    // the last request this turn continues instead of replaying [plan]
    val continued: SentConversations.Sent?,
    val outbox: BotOutbox,
    val toolBudget: TurnToolBudget,
    val shelf: TurnShelf,
    // what a continued request must have been sent with, since each of its messages carries its own turn's
    val memoryFingerprint: Int,
    // read before building, so a log erased during this turn keeps its request from being kept, and a history
    // cleared during it keeps the turn from writing back what it was built from
    val erasuresSeen: Long,
    val historyRevision: Long,
) {

    val historyTokens: Int
        get() = continued?.historyTokens ?: plan.estimatedTokens
}

/** What a turn's run leaves behind for history, the kept request and the log. */
internal class TurnRecord {

    val toolEvents = mutableListOf<ToolEvent>()
    val tokenUsages = mutableListOf<TokenUsage>()

    // what the last request held, once the run returned; empty after one that threw
    var sent: List<Message> = emptyList()
}

internal fun PreparedTurn.historySummary(cacheKey: String?, promptChars: Int, userMemory: Int, chatMemory: Int): String =
    "user=${context.sender.id} chat=${context.chat.id} " +
            "cacheKey=[${cacheKey ?: "none"}] " +
            "storedInteractions=${plan.stats.storedInteractions} storedMessages=${plan.stats.storedMessages} " +
            "storedChars=${plan.stats.storedChars} unsummarized=${plan.stats.unsummarizedInteractions} " +
            "includedInteractions=${plan.includedInteractions} turns=${plan.prompt.turns.size} " +
            "summaryChars=${plan.prompt.summary?.length ?: 0} exactToolInteractions=${plan.exactToolInteractions} " +
            "continued=${continued?.let { "[${it.messages.size} messages]" } ?: "[no]"} " +
            "userMemory=$userMemory chatMemory=$chatMemory " +
            "promptChars=$promptChars historyChars=${historyEntry.length} " +
            "attachedFiles=${context.attachedFiles.size}"

internal fun PreparedTurn.contextPlanSummary(): String =
    with(preparation.tokenBudget) {
        "user=${context.sender.id} chat=${context.chat.id} " +
                "contextTokens=$contextWindowTokens " +
                "fixedTokens=$fixedPromptTokens " +
                "historyBudget=$conversationTokens " +
                "conversationTokens=$historyTokens " +
                "responseReserve=$responseReserveTokens " +
                "agentReserve=$agentReserveTokens " +
                "safetyReserve=$safetyReserveTokens " +
                "plannedInputTokens=${fixedPromptTokens + historyTokens} " +
                "contextPercent=${contextPercentFor(historyTokens)}"
    }

internal fun tokenUsageLogSummary(usages: List<TokenUsage>): String {
    fun List<Int?>.sumOrNa(): String =
        filterNotNull().let { if (it.isEmpty()) "n/a" else it.sum().toString() }

    val inputs = usages.mapNotNull { it.inputTokens }
    val promptTokens = inputs.lastOrNull()

    return "calls=${usages.size} promptTokens=${promptTokens ?: "n/a"} " +
            "minPromptTokens=${inputs.minOrNull() ?: "n/a"} maxPromptTokens=${inputs.maxOrNull() ?: "n/a"} " +
            "inputTokens=${usages.map { it.inputTokens }.sumOrNa()} " +
            "cacheReadTokens=${usages.map { it.cacheReadTokens }.sumOrNa()} " +
            "cacheWriteTokens=${usages.map { it.cacheWriteTokens }.sumOrNa()} " +
            "cacheWriteLongTokens=${usages.map { it.cacheWriteLongTokens }.sumOrNa()} " +
            "outputTokens=${usages.map { it.outputTokens }.sumOrNa()} " +
            "runTotal=${usages.map { it.totalTokens }.sumOrNa()}"
}

internal fun outputsLogSummary(outputs: List<OutboxItem>): String =
    outputs.joinToString(", ") { item ->
        when (val output = item.output) {
            is BotOutput.Reaction -> "reaction ${output.emoji}"
            is BotOutput.PhotoGroup -> "photoGroup(${output.photos.size})"
            is BotOutput.DocumentGroup -> "documentGroup(${output.documents.size})"
            is BotOutput.AudioGroup -> "audioGroup(${output.audios.size})"
            else -> output::class.simpleName ?: "?"
        }
    }
