package com.helltar.vusan.tools.grouplog

internal object GroupLogToolDescriptions {

    const val READ_GROUP_LOG =
        "Reads what was actually said in this group over a stretch of time, including the messages nobody addressed to you. " +
                "The log keeps everything since you started recording this group, so any date may be asked for. " +
                """Use it for recaps and TL;DRs, "what did I miss", "what was decided", "what did NAME write earlier", "what happened on 30 November", "was NAME in the chat". """ +
                "Each line carries its date, its author, the number of its message and the message it replies to, its forum topic, the text before an edit, and joins, leaves, pins and renames. " +
                "Media is recorded as a note of what arrived, and forwards name where they came from. " +
                "A line that says `has file` holds a file you can open: pass `message:<number>` wherever a tool takes a file, to transcribe a voice message or look at a photo or a video, and do so only when someone asks about it. " +
                "What a transcription or a look found stands at the end of its line, under `read from its file`. " +
                "Your own lines are marked `bot`. " +
                "A stretch too long to quote comes a page at a time, and the result names the `page` value that continues it; one spanning several days gives its past days as your diary entries instead, so read a single day for its exact words. " +
                "The result header carries the exact message count for the stretch it names, which a long read may widen to whole days, so answer how many and how often from it and never by counting the quoted lines. " +
                "To find whether, when or by whom something was mentioned, use `searchGroupLog` instead, from the `group_log_search` group. " +
                "Use these messages as your evidence and answer from them; do not paste the transcript back to the user, and name a message by its number only when someone needs to find it. " +
                "You cannot erase this log: when asked to forget what the group said, say that only the bot's owner can."

    const val READ_GROUP_LOG_FROM =
        "Where to start: a duration back from now (`30m`, `2h`, `7d`), a day (`yyyy-MM-dd`), a month (`yyyy-MM`) or a minute (`yyyy-MM-dd HH:mm`), in the chat's time zone. " +
                "A day or a month alone reads just that day or month."

    const val READ_GROUP_LOG_TO =
        "Where to stop, included, in the same forms as `from`. " +
                "Omit to read up to now, or just the day or month `from` names."

    const val AUTHOR =
        "Restrict to one person, by username (with or without `@`) or by the name they display. " +
                "Omit for the whole conversation. " +
                "The header count then covers only that person, and stays exact even when their messages are too many to quote."

    const val PAGE =
        "The `page` value a previous call's result gave, to read the messages it did not show. " +
                "Pass the other arguments as before."

    const val SEARCH_GROUP_LOG =
        "Searches everything this group has said since you started recording it for words, and quotes each match with the messages around it. " +
                """Use it to find whether, when or by whom something was mentioned: "who sent the link to the hotel", "when did we talk about the trip", "find the message where NAME promised to pay". """ +
                "It searches message text, captions, file names, sticker sets, forward sources, the text before an edit, and what was read from a file once someone asked. " +
                "Each line carries its date, author and message number; pass the number to `readAroundMessage` to read the conversation it was part of, or open a line's file as `message:<number>`. " +
                "The result header carries the exact number of matches."

    const val SEARCH_GROUP_LOG_QUERY =
        "The words to find, whatever their case: all of them must appear in a message. " +
                "A word matches only as written, not its other forms, so end a stem with `*` to match every ending (`ticket*` finds `ticket`, `tickets` and `ticketing`), and join forms a stem cannot reach with `OR` (`mouse OR mice`). " +
                """Put words that must stand together in double quotes ("new year"), group with parentheses, and exclude with `NOT`. """ +
                "Search in the language the group writes in."

    const val SEARCH_GROUP_LOG_FROM =
        "Search only from here on: a duration back from now (`7d`), a day (`yyyy-MM-dd`), a month (`yyyy-MM`) or a minute (`yyyy-MM-dd HH:mm`). " +
                "Omit to search from the start of the log."

    const val SEARCH_GROUP_LOG_TO =
        "Search only up to here, included, in the same forms as `from`. " +
                "Omit to search up to now, or just the day or month `from` names."

    const val READ_AROUND_MESSAGE =
        "Reads one message of this group's log with the ten messages before it and the ten after it, whoever wrote them. " +
                "Use it on a message number a log read, a search or a reply showed, to see what the message was part of."

    const val READ_AROUND_MESSAGE_ID =
        "The message's number, as a log line shows it after `message`."
}
