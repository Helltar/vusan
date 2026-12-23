package com.helltar.vusan.tools.grouplog

import com.helltar.vusan.tools.Activity
import com.helltar.vusan.tools.ToolActivity
import com.helltar.vusan.grouplog.GroupLogReader
import com.helltar.vusan.grouplog.LogCursor
import com.helltar.vusan.grouplog.LogFilter
import com.helltar.vusan.grouplog.fullTextQuery
import com.helltar.vusan.request.RequestContext
import com.helltar.vusan.tools.Arg
import com.helltar.vusan.tools.Tool
import com.helltar.vusan.tools.ToolSet
import com.helltar.vusan.tools.requireToolText
import com.helltar.vusan.tools.suspendToolGuard
import java.time.Instant
import java.time.ZoneId

/** Every tool whose result quotes the log, for whoever erases a log and what was read out of it. */
val GROUP_LOG_TOOLS: Set<String> =
    setOf(GroupLogTools::readGroupLog.name, GroupLogTools::readAroundMessage.name, GroupLogSearchTools::searchGroupLog.name)

/** The group's own record, kept for good: read by date, and read around one message. */
class GroupLogTools(
    private val reader: GroupLogReader,
    private val context: RequestContext,
    private val zone: ZoneId,
    private val clock: () -> Instant = Instant::now,
) : ToolSet {

    @Tool(GroupLogToolDescriptions.READ_GROUP_LOG, readOnly = true)
    @Activity(ToolActivity.READING_CHAT_LOG)
    suspend fun readGroupLog(
        @Arg(GroupLogToolDescriptions.READ_GROUP_LOG_FROM) from: String,
        @Arg(GroupLogToolDescriptions.READ_GROUP_LOG_TO) to: String? = null,
        @Arg(GroupLogToolDescriptions.AUTHOR) author: String? = null,
        @Arg(GroupLogToolDescriptions.PAGE) page: String? = null,
    ): String = suspendToolGuard {
        if (context.chat.isPrivate)
            return@suspendToolGuard NO_LOG_IN_PRIVATE

        val now = clock()
        val (first, last) = logWindow(from, to, zone, now)

        reader.read(LogFilter(context.chatRef, first, last, author.orNullIfBlank()), cursorOf(page), now)
    }

    @Tool(GroupLogToolDescriptions.READ_AROUND_MESSAGE, readOnly = true)
    @Activity(ToolActivity.READING_CHAT_LOG)
    suspend fun readAroundMessage(
        @Arg(GroupLogToolDescriptions.READ_AROUND_MESSAGE_ID) messageId: Int,
    ): String = suspendToolGuard {
        if (context.chat.isPrivate)
            return@suspendToolGuard NO_LOG_IN_PRIVATE

        reader.around(context.chatRef, messageId)
    }
}

/**
 * The same record searched by words. Apart from [GroupLogTools] because a turn rarely needs it and someone who
 * does names it, so it waits under its own group.
 */
class GroupLogSearchTools(
    private val reader: GroupLogReader,
    private val context: RequestContext,
    private val zone: ZoneId,
    private val clock: () -> Instant = Instant::now,
) : ToolSet {

    @Tool(GroupLogToolDescriptions.SEARCH_GROUP_LOG, readOnly = true)
    @Activity(ToolActivity.READING_CHAT_LOG)
    suspend fun searchGroupLog(
        @Arg(GroupLogToolDescriptions.SEARCH_GROUP_LOG_QUERY) query: String,
        @Arg(GroupLogToolDescriptions.SEARCH_GROUP_LOG_FROM) from: String? = null,
        @Arg(GroupLogToolDescriptions.SEARCH_GROUP_LOG_TO) to: String? = null,
        @Arg(GroupLogToolDescriptions.AUTHOR) author: String? = null,
        @Arg(GroupLogToolDescriptions.PAGE) page: String? = null,
    ): String = suspendToolGuard {
        if (context.chat.isPrivate)
            return@suspendToolGuard NO_LOG_IN_PRIVATE

        val match = requireNotNull(fullTextQuery(query.requireToolText("query", MAX_QUERY_CHARS))) { "`query` has no words to look for" }
        val (first, last) = logWindow(from, to, zone, clock())

        reader.search(LogFilter(context.chatRef, first, last, author.orNullIfBlank(), match), cursorOf(page))
    }

    private companion object {
        const val MAX_QUERY_CHARS = 200
    }
}

private const val NO_LOG_IN_PRIVATE = "No group chat log in a private chat — this conversation is already your history."

private fun cursorOf(page: String?): LogCursor? =
    page.orNullIfBlank()?.let { requireNotNull(LogCursor.parse(it)) { "`page` must be the value a previous read gave, not `$it`" } }

private fun String?.orNullIfBlank(): String? = this?.trim()?.takeIf { it.isNotEmpty() }
