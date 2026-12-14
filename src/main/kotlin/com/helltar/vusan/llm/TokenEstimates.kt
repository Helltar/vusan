package com.helltar.vusan.llm

import kotlin.math.ceil

// bytes/3 overestimates typical latin text while staying usable for cyrillic, CJK, emoji, JSON and code. real
// tokenizers differ, so a budget built on these keeps a separate safety reserve.
internal const val ESTIMATED_BYTES_PER_TOKEN = 3

// what a message costs beyond its text: role, ids, the provider's framing
internal const val MESSAGE_OVERHEAD_TOKENS = 12

// what a tool schema costs beyond its text: the JSON framing of its parameters
internal const val TOOL_SCHEMA_OVERHEAD_TOKENS = 32

internal fun estimateTokens(text: String): Int {
    if (text.isEmpty()) return 0

    return ceil(text.encodeToByteArray().size.toDouble() / ESTIMATED_BYTES_PER_TOKEN).toInt().coerceAtLeast(1)
}

/** A message's cost in the budget's estimate; an image is a size, not a text. */
internal fun estimateTokens(message: Message): Int =
    MESSAGE_OVERHEAD_TOKENS +
            when (message) {
                is Message.System -> estimateTokens(message.text)
                is Message.User -> message.parts.sumOf(::estimateTokens)
                is Message.Assistant -> message.parts.sumOf(::estimateTokens)
                is Message.ToolResults -> message.results.sumOf { estimateTokens(it.output) + MESSAGE_OVERHEAD_TOKENS }
                // its schemas count with the tools the model is shown
                is Message.ToolsOffered -> message.names.sumOf(::estimateTokens)
            }

internal fun estimateTokens(tools: List<ToolDefinition>): Int =
    tools.sumOf { estimateTokens("${it.name} ${it.description} ${it.parameters}") + TOOL_SCHEMA_OVERHEAD_TOKENS }

private fun estimateTokens(part: Part): Int =
    when (part) {
        is Part.Text -> estimateTokens(part.text)
        is Part.ToolCall -> estimateTokens(part.arguments.toString()) + MESSAGE_OVERHEAD_TOKENS
        is Part.Reasoning -> estimateTokens(part.raw.toString())
        is Part.Image -> part.bytes.size / ESTIMATED_BYTES_PER_TOKEN
    }
