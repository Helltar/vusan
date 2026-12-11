package com.helltar.vusan.tools.journal

import com.helltar.vusan.agent.presence.OwnJournal
import com.helltar.vusan.request.RequestContext
import com.helltar.vusan.tools.Arg
import com.helltar.vusan.tools.Tool
import com.helltar.vusan.tools.ToolSet
import com.helltar.vusan.tools.requireToolText
import com.helltar.vusan.tools.suspendToolGuard

/**
 * The bot's own journal, written from a turn of its own: an entry is filed under the chat the turn runs in and
 * comes back there alone. Registered only for such a turn, since an entry written for a person's request would
 * be that person's words in the bot's memory of itself.
 */
class JournalTools(
    private val journal: OwnJournal,
    private val context: RequestContext,
) : ToolSet {

    @Tool(JournalToolDescriptions.WRITE_JOURNAL)
    suspend fun writeJournal(
        @Arg(JournalToolDescriptions.ENTRY)
        entry: String,
    ): String = suspendToolGuard {
        journal.write(context.chatRef, entry.requireToolText("Entry", OwnJournal.MAX_ENTRY_CHARS))

        "Written down. It is shown to you alone, in this chat."
    }
}
