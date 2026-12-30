package com.helltar.vusan.tools.message

internal object MessageToolDescriptions {

    const val SEND_MESSAGE =
        "Sends a text message to the user, for an answer with substance: facts, explanations, search results, news digests, lists. " +
                "Format it as Telegram HTML with the listed tags; Markdown is for `sendRichMessage` alone."

    const val TEXT =
        "The message, up to $MAX_MESSAGE_CHARS characters; a longer answer goes over several calls. " +
                "A label (`#4`) or `sandbox:<path>` instead sends the whole text it names, such as a report written in the sandbox, under the same limit."

    const val REPLY_TO =
        "The number of an earlier message in this chat to answer instead of the one you were asked in, as a group log line shows it after `message`. " +
                "Use it to point at a message you found, such as the link someone asked about, so a tap on the quote takes them there. " +
                "Omit it to answer as usual."

    const val SEND_RICH_MESSAGE =
        "Sends a structured reply as a rich message written in Markdown: an answer that needs a table or headings, a long explanation in sections, a step-by-step guide. " +
                "Everything else goes through `sendMessage`, since some clients show a rich message as unsupported. " +
                "Do not send the same content again with `sendMessage`."

    const val RICH_MARKDOWN =
        "Message body in GitHub-Flavored Markdown: " +
                "`#` to `######` headings, `**bold**`, `*italic*`, `~~strikethrough~~`, `` `code` ``, `||spoiler||`, `[text](url)` links, " +
                "`-` / `1.` lists, `- [ ]` / `- [x]` task items, `>` quotes, `---` divider, fenced code blocks, and `| a | b |` tables with a `| --- | --- |` separator row. " +
                "Up to 32768 characters. " +
                "A label (`#4`) or `sandbox:<path>` instead sends the whole text it names, such as a report written in the sandbox."

    const val ANNOUNCE_PLAN =
        "Tells the user, before long work starts, what you are about to make, and they read it while you work. " +
                "Call it once, before the first slow tool call, and only when the work will really take a while: a sandbox build, a long download, a series of searches. " +
                "Say what you are going to make, not how, and do not repeat it in your final answer. " +
                "Telegram HTML, never Markdown."

    const val PLAN_TEXT =
        "What you are about to make, in one or two sentences in the user's language."

    const val SEND_MESSAGE_NOW =
        "Sends a message to the user while your turn keeps running, and it stays in the chat. " +
                "Use it during long work for something worth reading before the rest is done: the address of a first working version, a finding that changes what you will do next, one step finished in a job of several. " +
                "At most $MAX_INTERIM_MESSAGES per turn; everything else waits for the final answer, which does not repeat what was sent this way. " +
                "Telegram HTML, never Markdown."

    const val NOW_TEXT = "The message to send now, in the user's language."

    const val REPLY_IN_PRIVATE_MESSAGES =
        "Sends everything you queue from this call on, your closing text included, to the user's private chat with the bot instead of this one; a reaction still lands here. " +
                "Use it when the user asks for something in DMs or privately, and call it before queuing anything meant for them alone. " +
                "The user must have sent `/start` there once; otherwise the send fails and a notice appears here."

    const val STAY_SILENT =
        "Ends your turn without answering, on purpose: nothing is sent, not even a reaction. " +
                "It is for a message that asks you to be quiet or not to write to its author, for an insult you choose not to dignify, and for a request that itself allows it, such as a scheduled task that found nothing new or a `<widget_request>` the widget itself answers. " +
                "A question you would rather skip, or something you doubt or cannot do, gets an answer instead, or a word on what is in the way. " +
                "Call it before anything is sent: a call that only records something, such as `leaveAlone`, may come first, and once a message, a reaction or an announcement is on its way it is refused."

    const val SILENCE_REASON =
        "A few words for the operator's log saying what made you stay silent. " +
                "The chat never sees it."
}
