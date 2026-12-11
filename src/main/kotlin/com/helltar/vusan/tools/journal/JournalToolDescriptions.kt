package com.helltar.vusan.tools.journal

import com.helltar.vusan.agent.presence.OwnJournal

internal object JournalToolDescriptions {

    const val WRITE_JOURNAL =
        "Writes one entry into your own journal for this chat: what you did in this turn of your own and what you make of it, in a few sentences and in your own voice. " +
                "It is yours alone: nobody in the chat sees it, and the last few entries come back to you in `<journal>` whenever you look at this chat or take a turn here, so write what you will want to know tomorrow. " +
                "Call it once, when the turn's work is done."

    const val ENTRY =
        "The entry, as plain text of at most ${OwnJournal.MAX_ENTRY_CHARS} characters; a longer one is refused, not cut."

    const val READ_JOURNAL =
        "Reads your own journal for this group: what you wrote down for yourself after turns of your own here, back to the first entry. " +
                "Use it when something reaches past the last few entries your `<journal>` block shows: someone asks what you have been up to lately or what came of a thing you were into, or you want to pick an old thread of your own back up. " +
                "Only a group has one."

    const val READ_JOURNAL_FROM =
        "First day to read, as `yyyy-MM-dd`, or a whole month as `yyyy-MM`. " +
                "Omit to start from the first entry."

    const val READ_JOURNAL_TO =
        "Last day to read, included, as `yyyy-MM-dd` or `yyyy-MM`. " +
                "Omit to read just the day or month `from` names; omit both to read the whole journal, as much of it as fits, newest kept."

    const val READ_JOURNAL_CONTAINS =
        "Only entries that mention this text, whatever its case: a name, a title, a word for the topic. " +
                "A single word finds more than a phrase."
}
