package com.helltar.vusan.agent

import com.helltar.vusan.common.collapseWhitespaceAndCap
import com.helltar.vusan.llm.Message
import com.helltar.vusan.llm.Part
import com.helltar.vusan.tools.message.MAX_SILENCE_REASON_CHARS
import com.helltar.vusan.tools.message.MessageTools
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

// a flaky model sometimes writes a tool call out as its reply's text instead of making it. nothing ran, and the
// text is not an answer, so it must not reach the chat as one.

// the tags models wrap a call in, some prefixed by their vendor, inside an outer one or not, with the name in an
// attribute or right after the tag, bare or as json
private val taggedCallRegex =
    Regex(
        """(?:<[^<>\s]*?(?:tool|function)_calls?>\s*)*""" +
                """<[^<>\s]*?(?:tool_call|function_call|function|invoke)(?:=|\s+name\s*=\s*|>\s*(?:\{\s*"name"\s*:\s*)?)["']?(\w+)""",
    )

// the name alone or with its arguments, and nothing else in the reply: inside a sentence it is only a word
private val bareCallRegex = Regex("""^[\s`]*(\w+)\s*(?:\(.*\)|\{.*\})?[\s`]*$""", RegexOption.DOT_MATCHES_ALL)

private val tagRegex = Regex("""<[^<>]*>""")

private val closingTagRegex = Regex("""</[^<>]*>""")

/** A call to [tool] found in a reply's text, from [start] on. */
internal data class WrittenToolCall(val tool: String, val start: Int)

/** The first call to a tool [isTool] knows that this text spells out, or `null` for ordinary words. */
internal fun String.writtenToolCallOrNull(isTool: (String) -> Boolean): WrittenToolCall? =
    (taggedCallRegex.findAll(this) + bareCallRegex.findAll(this))
        .firstOrNull { isTool(it.groupValues[1]) }
        ?.let { WrittenToolCall(tool = it.groupValues[1], start = it.range.first) }

/** What the text says before a call it spells out, the whole text when there is none. */
internal fun String.withoutWrittenToolCall(isTool: (String) -> Boolean): String =
    writtenToolCallOrNull(isTool)?.let { take(it.start).trimEnd() } ?: this

/**
 * This reply with a `staySilent` it only wrote out made into a real call, when it says nothing besides: the
 * intent needs no second request to be understood, and the history then shows the call in its proper shape.
 */
internal fun Message.Assistant.withWrittenSilenceCalled(isTool: (String) -> Boolean): Message.Assistant {
    if (toolCalls.isNotEmpty()) return this

    val silence = MessageTools::staySilent.name
    val written = text.writtenToolCallOrNull(isTool)?.takeIf { it.tool == silence && text.take(it.start).isBlank() } ?: return this

    val arguments = text.drop(written.start).substringAfter(silence)

    // words or another call after it are what the reply is about, which a silence would throw away
    val end = closingTagRegex.findAll(arguments).lastOrNull()?.range?.last
    if (end != null && arguments.drop(end + 1).any { it.isLetterOrDigit() }) return this
    if (arguments.writtenToolCallOrNull { it != silence && isTool(it) } != null) return this

    val reason =
        arguments.substringAfter("reason", arguments)
            .replace(tagRegex, " ")
            .trim { !it.isLetterOrDigit() }
            .collapseWhitespaceAndCap(MAX_SILENCE_REASON_CHARS)
            ?: "no reason given"

    val call = Part.ToolCall("call_${UUID.randomUUID()}", silence, buildJsonObject { put("reason", reason) })

    return Message.Assistant(parts.filterNot { it is Part.Text } + call)
}
