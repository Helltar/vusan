package com.helltar.vusan.grouplog

import com.helltar.vusan.request.ChatRef
import java.time.Instant

/**
 * Which rows of one chat's log a read covers: sent from [from] to [to], both included, by [author] if given,
 * and matching [match], a full-text query as [fullTextQuery] writes it.
 */
data class LogFilter(
    val chat: ChatRef,
    val from: Instant,
    val to: Instant,
    val author: String? = null,
    val match: String? = null,
) {

    init {
        require(!from.isAfter(to)) { "a log window must not end before it starts" }
    }

    companion object {
        // far enough to hold every row, and short of year 10000: the column stores text, and a five-digit year sorts
        // before every real one
        private val END_OF_LOG: Instant = Instant.parse("9000-01-01T00:00:00Z")

        fun wholeChat(chat: ChatRef): LogFilter = LogFilter(chat, Instant.EPOCH, END_OF_LOG)
    }
}

/**
 * Where a paged read goes on: the rows before [logId], or with [newer] the rows after it. Handed to the
 * model as [token] and read back with [parse], so a page is continued exactly where the last one stopped.
 */
data class LogCursor(val logId: Long, val newer: Boolean) {

    val token: String
        get() = (if (newer) AFTER else BEFORE) + logId

    companion object {
        private const val BEFORE = "before:"
        private const val AFTER = "after:"

        fun parse(token: String): LogCursor? {
            val text = token.trim()

            return when {
                text.startsWith(BEFORE) -> text.removePrefix(BEFORE).toLongOrNull()?.let { LogCursor(it, newer = false) }
                text.startsWith(AFTER) -> text.removePrefix(AFTER).toLongOrNull()?.let { LogCursor(it, newer = true) }
                else -> null
            }
        }
    }
}

/**
 * The model's search words as an FTS5 query, or `null` when nothing is left to look for.
 *
 * Every word and quoted phrase is re-quoted, so punctuation in a link or a name is matched as text rather than
 * read as query syntax; a trailing `*` keeps its meaning of "starting with". `OR`, `AND` and `NOT` in capitals
 * and balanced parentheses pass through where they join two terms, and are dropped where they would not parse.
 * Terms side by side must all appear.
 */
internal fun fullTextQuery(query: String): String? {
    val tokens = TOKEN.findAll(query).mapNotNull { it.toToken() }.toMutableList()

    if (!parenthesesBalance(tokens)) tokens.removeAll { it is QueryToken.Open || it is QueryToken.Close }

    val kept = dropDanglingOperators(tokens)
    if (kept.none { it is QueryToken.Term }) return null

    return joinedGroups(kept).joinToString(" ") { it.text }
}

// FTS5 reads terms side by side as `AND`, but not a term beside a parenthesis: there the operator has to be
// written, or the whole query is a syntax error
private fun joinedGroups(tokens: List<QueryToken>): List<QueryToken> =
    tokens.flatMapIndexed { index, token ->
        val before = tokens.getOrNull(index - 1)

        val besideGroup =
            when (token) {
                is QueryToken.Open -> before is QueryToken.Term || before is QueryToken.Close
                is QueryToken.Term -> before is QueryToken.Close
                else -> false
            }

        if (besideGroup) listOf(QueryToken.Operator("AND"), token) else listOf(token)
    }

private sealed interface QueryToken {
    val text: String

    data class Term(override val text: String) : QueryToken
    data class Operator(override val text: String) : QueryToken
    data object Open : QueryToken { override val text = "(" }
    data object Close : QueryToken { override val text = ")" }
}

// a quoted phrase (its closing quote may be missing), a parenthesis, or a bare word up to the next space,
// parenthesis or quote
private val TOKEN = Regex(""""([^"]*)"?(\*?)|[()]|[^\s()"]+""")

private val OPERATORS = setOf("OR", "AND", "NOT")

private const val QUOTE = "\""

private fun MatchResult.toToken(): QueryToken? {
    val raw = value

    return when {
        raw == "(" -> QueryToken.Open
        raw == ")" -> QueryToken.Close
        raw in OPERATORS -> QueryToken.Operator(raw)
        raw.startsWith('"') -> term(groupValues[1], prefix = groupValues[2].isNotEmpty())
        else -> term(raw.trimEnd('*'), prefix = raw.endsWith('*'))
    }
}

private fun term(words: String, prefix: Boolean): QueryToken? {
    val text = words.trim().takeIf { it.isNotEmpty() } ?: return null

    // FTS5 doubles a quote inside a string
    val quoted = QUOTE + text.replace(QUOTE, QUOTE + QUOTE) + QUOTE

    return QueryToken.Term(if (prefix) "$quoted*" else quoted)
}

private fun parenthesesBalance(tokens: List<QueryToken>): Boolean {
    var depth = 0

    for (token in tokens) {
        if (token is QueryToken.Open) depth++
        if (token is QueryToken.Close && --depth < 0) return false
    }

    return depth == 0
}

// an operator needs a term or a closed group on its left and a term or an opening on its right, and of a run
// of operators only the first stays; a group left empty by that goes too, until nothing changes
private fun dropDanglingOperators(tokens: List<QueryToken>): List<QueryToken> {
    var current = tokens

    while (true) {
        val kept = mutableListOf<QueryToken>()

        current.forEachIndexed { index, token ->
            val keep =
                when (token) {
                    is QueryToken.Operator -> {
                        val left = kept.lastOrNull()
                        val right = current.drop(index + 1).firstOrNull { it !is QueryToken.Operator }

                        (left is QueryToken.Term || left is QueryToken.Close) && (right is QueryToken.Term || right is QueryToken.Open)
                    }

                    is QueryToken.Open -> current.getOrNull(index + 1) != QueryToken.Close
                    is QueryToken.Close -> current.getOrNull(index - 1) != QueryToken.Open
                    is QueryToken.Term -> true
                }

            if (keep) kept += token
        }

        if (kept.size == current.size) return kept

        current = kept
    }
}
