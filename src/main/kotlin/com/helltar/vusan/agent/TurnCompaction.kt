package com.helltar.vusan.agent

import com.helltar.vusan.llm.Message
import com.helltar.vusan.llm.Part
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import com.helltar.vusan.llm.estimateTokens
import com.helltar.vusan.tools.resultLabelOrNull

internal const val FOLDED_RESULT = "[result dropped to make room in the context; its label still holds the whole of it for any argument that takes a label, or call the tool again]"

// shorter arguments say what the call was (a path, a query) and are kept whole
private const val KEPT_ARGUMENTS_CHARS = 200

/**
 * The turn's messages folded until the request fits [ceilingTokens]: the oldest batch of tool results after
 * [turnStart] becomes a stub, with the long arguments of the calls it answered, then the next. The latest
 * batch and everything before the turn are never touched. Returns `null` when nothing changed, and the best
 * effort when even that is not enough; the request then fails as it would have.
 *
 * An edited message costs the cache from there on and, on Anthropic, the thinking bound to what followed: the
 * price of not losing the turn's work.
 */
internal fun List<Message>.foldedToFit(ceilingTokens: Int, turnStart: Int): List<Message>? {
    var tokens = sumOf(::estimateTokens)
    if (tokens <= ceilingTokens) return null

    val folded = toMutableList()
    var changed = false
    val latestResults = folded.indexOfLast { it is Message.ToolResults }

    for (index in turnStart until folded.size) {
        if (tokens <= ceilingTokens) break

        val results = folded[index] as? Message.ToolResults ?: continue
        if (index == latestResults || results.isFolded()) continue

        val calls = folded[index - 1] as? Message.Assistant

        tokens -= estimateTokens(results) + calls?.let(::estimateTokens).orZero()
        folded[index] = results.folded()
        changed = true
        calls?.let { folded[index - 1] = it.withFoldedArguments() }
        tokens += estimateTokens(folded[index]) + calls?.let { estimateTokens(folded[index - 1]) }.orZero()
    }

    return folded.takeIf { changed }
}

internal fun Message.ToolResults.isFolded(): Boolean = results.all { it.output.endsWith(FOLDED_RESULT) }

// the stub keeps the label: the shelf still holds the whole result, so a later call can take it without
// rerunning the tool
private fun Message.ToolResults.folded(): Message.ToolResults =
    Message.ToolResults(results.map { result -> result.copy(output = result.output.resultLabelOrNull()?.let { "[$it] $FOLDED_RESULT" } ?: FOLDED_RESULT) })

// the call stays answered under its id; only its payload goes, and the stub says it ran as issued
private fun Message.Assistant.withFoldedArguments(): Message.Assistant =
    Message.Assistant(
        parts.map { part ->
            val arguments = (part as? Part.ToolCall)?.arguments?.toString()

            if (part is Part.ToolCall && arguments != null && arguments.length > KEPT_ARGUMENTS_CHARS) {
                part.copy(arguments = buildJsonObject { put("_dropped", "arguments of ${arguments.length} chars dropped to make room; the call ran as issued") })
            } else {
                part
            }
        },
    )

private fun Int?.orZero(): Int = this ?: 0
