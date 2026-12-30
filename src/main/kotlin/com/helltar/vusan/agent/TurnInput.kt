package com.helltar.vusan.agent

import com.helltar.vusan.common.asFileSize
import com.helltar.vusan.common.collapseWhitespaceAndCap
import com.helltar.vusan.common.xmlBlock
import com.helltar.vusan.request.AttachedFile
import com.helltar.vusan.request.AttachedFileKind
import com.helltar.vusan.common.neutralizePromptBlocks

// the blocks the current request is wrapped in. `telegram/` fills them, but the tags and wording live here,
// beside the contract that defines them, so they cannot drift from what the system prompt promises.

private const val MAX_REPLIED_STORED_TEXT_CHARS = 600

/**
 * The message a request replies to, as far as `telegram/` could read it. Any of it may be someone else's text
 * (a display name, a file name, a caption) and is defused where the block is written, so `telegram/` only
 * caps it.
 */
data class RepliedMessageSummary(
    val type: String,
    val textOrCaption: String?,
    // the replied message's author, `you` for the bot. in a group the replier is often not who that message
    // was for, so this block is all the model gets about it.
    val author: String? = null,
    val metadata: List<String> = emptyList(),
    val transcript: String? = null,
)

/**
 * The request as the model sees it, with what it replies to and the part the sender quoted.
 * [currentMessageText] is already defused by `telegram/`, while the blocks it wrapped around it (a
 * transcript, an album) are meant to stay blocks, so nothing here defuses it again.
 */
internal fun formatAgentInput(
    currentMessageText: String,
    repliedMessage: RepliedMessageSummary?,
    quotedFragment: String?,
): String =
    buildReplyContextPrompt(currentMessageText, repliedMessage, quotedFragment) { it }

/** The same request as history keeps it, with the replied text capped. */
internal fun formatConversationInput(
    currentMessageText: String,
    repliedMessage: RepliedMessageSummary?,
    quotedFragment: String?,
): String =
    buildReplyContextPrompt(currentMessageText, repliedMessage, quotedFragment) {
        it.collapseWhitespaceAndCap(MAX_REPLIED_STORED_TEXT_CHARS).orEmpty()
    }

private fun buildReplyContextPrompt(
    currentMessageText: String,
    repliedMessage: RepliedMessageSummary?,
    quotedFragment: String?,
    transformText: (String) -> String,
): String {
    if (repliedMessage == null && quotedFragment == null) return currentMessageText

    // a quote of the whole message adds nothing and would read as a second piece of context.
    val fragment = quotedFragment?.takeUnless { it.trim() == repliedMessage?.textOrCaption?.trim() }

    return buildString {
        if (repliedMessage != null) {
            appendLine("<reply_context>")
            repliedMessage.author?.let { appendLine("- author: ${it.neutralizePromptBlocks()}") }
            appendLine("- type: ${repliedMessage.type}")

            if (repliedMessage.metadata.isNotEmpty()) {
                appendLine("- metadata:")
                repliedMessage.metadata.forEach { appendLine("  - ${it.neutralizePromptBlocks()}") }
            }

            // the replied message is someone else's and never went through inbound sanitizing.
            repliedMessage.textOrCaption?.let {
                appendLine(xmlBlock("text_caption", transformText(it).neutralizePromptBlocks()))
            }

            repliedMessage.transcript?.let {
                appendLine(xmlBlock("audio_transcript", transformText(it).neutralizePromptBlocks()))
            }

            appendLine("</reply_context>")
            appendLine()
        }

        // last before the request: the fragment is what the request is about.
        fragment?.let {
            appendLine(xmlBlock("quoted_fragment", it.neutralizePromptBlocks()))
            appendLine()
        }

        append(xmlBlock("user_message", currentMessageText))
    }
}

// without a sandbox there is no `runCommand`, and pointing the model there would have it promise a look it
// cannot take
private const val SANDBOX_COPY_NOTE =
    "The sandbox command or file-writing tool copies this file into the turn's own directory under `turns/` and returns its exact path. "

internal fun attachedFileContextBlock(file: AttachedFile, sandbox: Boolean): String =
    xmlBlock(
        "attached_file",
        buildString {
            appendLine("name: ${file.name}")
            file.fileSizeBytes?.let { appendLine("size: ${it.asFileSize()}") }
            file.durationSeconds?.let { appendLine("duration: ${it}s") }

            when (file.kind) {
                AttachedFileKind.IMAGE -> {
                    if (sandbox) append(SANDBOX_COPY_NOTE)
                    append("It is an image: call `describeImage` to answer about what is visible")
                    if (sandbox) append(", or work on it with `runCommand` (resize, filter, colors, dimensions)")
                    append('.')
                }

                // the GIF line lives here, not in the no-caption prompt: a caption replaces that prompt, and
                // a reaction still is not something to review.
                AttachedFileKind.VIDEO ->
                    if (file.isAnimation)
                        append("It is a GIF: a short soundless loop, usually thrown into a chat as a reaction rather than as something to review. Call `describeVideo` only when the user asks what is in it, and never narrate it unasked.")
                    else {
                        append("It is a video: call `describeVideo` when your answer depends on what happens in it or what is said in it.")
                        if (sandbox) append(" To convert, cut or re-encode it, use the sandbox; its command or file-writing tool copies the file into the turn's own directory under `turns/` and returns its exact path.")
                    }

                AttachedFileKind.OTHER ->
                    if (file.mimeType?.startsWith("audio/") == true) {
                        if (sandbox) append(SANDBOX_COPY_NOTE)
                        append("It is a recording: call `transcribeAudio`, where it is offered, for what is said in it.")
                    } else if (sandbox) {
                        append(SANDBOX_COPY_NOTE)
                        append("Read it there with `runCommand` instead of asking the user to resend it.")
                    } else {
                        append("Its contents cannot be opened here: answer from its name and what the user says about it, and say so when the request depends on what is inside.")
                    }
            }
        },
    )

/** Several items sent as one message, and which tools see which. */
internal fun albumContextBlock(
    itemCount: Int,
    photoCount: Int,
    videoCount: Int,
    attachedFiles: List<AttachedFile>,
    sandbox: Boolean,
): String {
    val otherCount = itemCount - photoCount - videoCount
    val attachedImages = attachedFiles.count { it.kind == AttachedFileKind.IMAGE }
    val attachedVisuals = attachedFiles.count { it.kind != AttachedFileKind.OTHER }

    return xmlBlock(
        "album",
        buildString {
            append("User sent an album of $itemCount item(s): ")
            append("$photoCount photo(s), $videoCount video(s), $otherCount other file(s). ")

            if (attachedFiles.isEmpty()) {
                append("None of the items is available as an attached file; mention this if the request depends on them.")
                return@buildString
            }

            // the sender picked every one of these names.
            val names = attachedFiles.withIndex().joinToString(", ") { (index, file) -> "`${file.name.neutralizePromptBlocks()}` (`#0/${index + 1}`)" }

            if (attachedFiles.size < itemCount)
                append("Only ${attachedFiles.size} of them are attached, and the rest cannot be opened: $names. ")
            else
                append("All of them are attached: $names. ")

            if (sandbox) append("The sandbox command or file-writing tool copies every attached item into the turn's own directory under `turns/` and returns each exact path. ")

            if (attachedImages > 1)
                append(
                    "`editImage` works on all $attachedImages images together — combining them, " +
                            "putting one into another, building a collage. ",
                )

            if (attachedVisuals > 1)
                append("`describeImage` and `describeVideo` look at one item per call, the first unless `file` names another: `#0/2` is the second.")
        }.trim(),
    )
}

/**
 * The turn a scheduled task runs, with no message behind it: the task's title, recurrence and [body], the
 * words it was set up with, defused like any user text.
 */
internal fun scheduledTaskBlock(title: String?, recurrence: String, body: String): String =
    xmlBlock(
        "scheduled_task",
        buildString {
            title?.let { appendLine("title: ${it.neutralizePromptBlocks()}") }
            appendLine("recurrence: $recurrence")
            appendLine()
            append(body.neutralizePromptBlocks())
        },
    )

// a rich message flattened to markdown never went through the sanitizing ordinary text gets.
internal fun wrapRichMessage(markdown: String): String =
    xmlBlock("rich_message", markdown.neutralizePromptBlocks())

internal fun wrapAudioTranscript(text: String): String =
    xmlBlock("audio_transcript", text.neutralizePromptBlocks())

/** A pressed button the model offered: its question and the chosen option. */
internal fun inlineChoiceInput(question: String, option: String): String =
    xmlBlock(
        "inline_choice",
        buildString {
            appendLine(xmlBlock("question", question))
            append(xmlBlock("selected_option", option))
        },
    )

/**
 * A press inside one of the bot's widgets that asks for a turn: which widget (its message and caption), the
 * data its code sent, and the state it shows now. The answer is a new state; words in the chat are optional.
 */
internal fun widgetRequestInput(
    messageId: Int,
    caption: String,
    data: String,
    chatData: String?,
    publicData: String?,
): String =
    xmlBlock(
        "widget_request",
        buildString {
            appendLine("A tap in your widget, message $messageId, sent it this data. Answer by calling `setWidgetState` with `messageId` $messageId and the `chatData` or `publicData` the widget should show next, in the format its code reads; the person sees the widget change. Write in the chat only if a line there adds something, and otherwise end with `staySilent`.")
            appendLine(xmlBlock("widget_caption", caption.neutralizePromptBlocks()))
            appendLine(xmlBlock("widget_data", data.neutralizePromptBlocks()))
            chatData?.let { appendLine(xmlBlock("widget_chat_data", it.neutralizePromptBlocks())) }
            publicData?.let { appendLine(xmlBlock("widget_public_data", it.neutralizePromptBlocks())) }
        }.trimEnd(),
    )

// for a message with no words: media alone, a bare mention. it names tools, so it is prompt text and lives
// here, not in `telegram/`
    internal const val MENTION_ONLY_PROMPT = "User mentioned the bot with no text. Respond naturally and briefly."

    // an uncaptioned media message is a conversation move, not a request for a report; the describe tools are
    // for when the answer depends on the content.
    internal const val MEDIA_ONLY_PROMPT =
        "User sent this with no caption, so the media itself is their whole message. " +
                "Reply the way a person would at this point in the conversation. " +
                "Open or process it only when your answer depends on what is inside, " +
                "and do not narrate what you saw unless the user asked what is in it."

    // a gif is a reaction, like a sticker, not something to review.
    internal const val ANIMATION_ONLY_PROMPT =
        "User answered with a GIF and no caption, the way one reacts with a sticker instead of typing. " +
                "Treat it as their reaction, match its mood, and keep the conversation going in your own voice. " +
                "Call `describeVideo` only if they ask what is in it; never describe or narrate it unasked."

    // a round video message is the user talking: the speech is the message, not the picture.
    internal const val VIDEO_NOTE_ONLY_PROMPT =
        "User sent a video note (a round video message) with no caption — it is them speaking to you. " +
                "Call `describeVideo` to get what they said, then answer that. " +
                "Do not describe how the video looks unless they ask."

/**
 * What a turn was asked, as data: `telegram/` and the scheduler fill it in, and the runner writes from it both
 * what the model is sent and what history keeps, so no origin spells a block of its own. [attachedFiles] are the
 * turn's own, and [sandbox] whether there is one to point the model to.
 */
sealed interface TurnInput {

    /** What the model is sent for this turn. */
    fun prompt(attachedFiles: List<AttachedFile>, sandbox: Boolean): String

    /** What history keeps of it: what was asked, without what only this run needed. */
    fun historyEntry(attachedFiles: List<AttachedFile>, sandbox: Boolean): String

    /** A message someone sent: what it says, what it replies to, and the part of that it quotes. */
    data class Said(
        val body: Body,
        val repliedMessage: RepliedMessageSummary? = null,
        val quotedFragment: String? = null,
    ) : TurnInput {

        override fun prompt(attachedFiles: List<AttachedFile>, sandbox: Boolean): String =
            withAttachedFile(attachedFiles, sandbox, formatAgentInput(body.text(attachedFiles, sandbox), repliedMessage, quotedFragment))

        override fun historyEntry(attachedFiles: List<AttachedFile>, sandbox: Boolean): String =
            formatConversationInput(body.text(attachedFiles, sandbox), repliedMessage, quotedFragment)
    }

    /** A pressed button the model offered: its question and the chosen option. */
    data class Choice(val question: String, val option: String) : TurnInput {

        override fun prompt(attachedFiles: List<AttachedFile>, sandbox: Boolean): String =
            withAttachedFile(attachedFiles, sandbox, inlineChoiceInput(question, option))

        override fun historyEntry(attachedFiles: List<AttachedFile>, sandbox: Boolean): String =
            inlineChoiceInput(question, option)
    }

    /** A press inside one of the bot's widgets that asks for a turn; see [widgetRequestInput]. */
    data class WidgetPress(
        val messageId: Int,
        val caption: String,
        val data: String,
        val chatData: String?,
        val publicData: String?,
    ) : TurnInput {

        override fun prompt(attachedFiles: List<AttachedFile>, sandbox: Boolean): String =
            widgetRequestInput(messageId, caption, data, chatData, publicData)

        override fun historyEntry(attachedFiles: List<AttachedFile>, sandbox: Boolean): String =
            prompt(attachedFiles, sandbox)
    }

    /**
     * A scheduled task firing, with no message behind it. History keeps the task as its owner wrote it; the
     * prompt adds how to run it, where its answer goes, on a retry that the last attempt delivered nothing, and
     * how the task's own [check] ended when that is what started this fire.
     */
    data class ScheduledFire(
        val title: String?,
        val recurrence: String,
        val task: String,
        val deliverPrivately: Boolean,
        val attempt: Int,
        val check: CheckRun? = null,
    ) : TurnInput {

        /** Whether an earlier fire already wrote that this check does not work, and the history holds it. */
        val repeatsFailure: Boolean
            get() = check?.failed?.told == true

        override fun prompt(attachedFiles: List<AttachedFile>, sandbox: Boolean): String {
            val request =
                scheduledTaskBlock(
                    title,
                    recurrence,
                    buildString {
                        appendLine("This is a scheduled task you set up earlier. Execute it now without asking for confirmation.")
                        if (deliverPrivately) appendLine(PRIVATE_DELIVERY_HINT)
                        check?.let { appendLine(it.hint()) }
                        appendLine(SAY_WHAT_IS_BROKEN_HINT)
                        append("Task: ").append(task)
                        if (attempt > 1) append('\n').append(RETRY_HINT)
                    },
                )

            return check?.let { xmlBlock("check_output", it.output.ifBlank { "(nothing)" }.neutralizePromptBlocks()) + "\n\n" + request } ?: request
        }

        override fun historyEntry(attachedFiles: List<AttachedFile>, sandbox: Boolean): String =
            scheduledTaskBlock(title, recurrence, task)
    }

    /** What a task's check left for the turn it started: what it printed, and how it broke off when it [failed]. */
    data class CheckRun(val command: String, val output: String, val failed: CheckFailure? = null) {

        internal fun hint(): String =
            if (failed == null) CHECK_NEWS_HINT else "The check of this task, `$command`, failed: ${failed.describe()} $CHECK_FAILED_HINT"
    }

    /**
     * How a check broke off, [inARow] times now, the first of them at [since]. The history keeps only the first fire that
     * [told] of it, so a turn learns from here alone how long it has been going on.
     */
    data class CheckFailure(val how: String, val inARow: Int, val since: String, val told: Boolean = false) {

        init {
            require(inARow >= 1) { "a failed check has failed at least once" }
        }

        internal fun describe(): String = if (inARow == 1) "$how." else "$how. It has now failed $inARow times in a row, since $since."
    }

    /** What a message says, by the shape it came in. */
    sealed interface Body {

        fun text(attachedFiles: List<AttachedFile>, sandbox: Boolean): String

        /** Words, already sanitized by `telegram/`. */
        data class Text(val text: String) : Body {

            override fun text(attachedFiles: List<AttachedFile>, sandbox: Boolean): String = text
        }

        /** A voice or audio message heard as [transcript], with what was typed beside it. */
        data class Transcript(val caption: String, val transcript: String) : Body {

            override fun text(attachedFiles: List<AttachedFile>, sandbox: Boolean): String {
                val wrapped = wrapAudioTranscript(transcript)
                val trimmedCaption = caption.trim()

                return if (trimmedCaption.isEmpty()) wrapped else "$trimmedCaption\n\n$wrapped"
            }
        }

        /** A sticker with no words: its emoji, its set and what kind it is. */
        data class Sticker(val emoji: String?, val setName: String?, val kind: String) : Body {

            override fun text(attachedFiles: List<AttachedFile>, sandbox: Boolean): String =
                buildString {
                    appendLine("User sent a Telegram sticker instead of text.")
                    appendLine("Sticker emoji: ${emoji ?: "unknown"}.")
                    appendLine("Sticker pack: ${setName ?: "unknown"}.")
                    append("Sticker kind: $kind sticker.")
                }
        }

        /** A rich message, flattened to markdown. */
        data class RichMessage(val markdown: String) : Body {

            override fun text(attachedFiles: List<AttachedFile>, sandbox: Boolean): String = wrapRichMessage(markdown)
        }

        /** Several items sent as one message, and its caption; the turn's files are the items that open. */
        data class Album(val itemCount: Int, val photoCount: Int, val videoCount: Int, val caption: String) : Body {

            override fun text(attachedFiles: List<AttachedFile>, sandbox: Boolean): String =
                "${albumContextBlock(itemCount, photoCount, videoCount, attachedFiles, sandbox)}\n\n$caption"
        }
    }
}

// the file travels with the turn, and the model is told what it is and which tools take it
private fun withAttachedFile(attachedFiles: List<AttachedFile>, sandbox: Boolean, input: String): String =
    attachedFiles.firstOrNull()?.let { "${attachedFileContextBlock(it, sandbox)}\n\n$input" } ?: input

// what an earlier attempt did with its tools stands in the history; that it delivered nothing is said here, and
// is usually a run that spent its whole budget researching.
private const val PRIVATE_DELIVERY_HINT =
    "Everything this task sends goes to its owner's private chat, not to this chat. " +
            "That is already arranged, so send as usual."

private const val CHECK_NEWS_HINT =
    "The check set for this task has just run and printed what is in `<check_output>` above, which is why this fire runs at all. " +
            "Work from it instead of finding out again whether there is anything new."

private const val CHECK_FAILED_HINT =
    "What it printed is in `<check_output>` above. Repair the check first, then go on with the task. " +
            "When the fault is in its script, correct that in the sandbox and run it. Keep what it counts as news, and leave saving the state it compares with to the task. " +
            "It must exit 0 and print nothing when nothing is new, and exit with an error when it cannot find what it looks for: never make a failure pass for no news. " +
            "When there is no room left on the disk, delete only caches and temporary files this task made. Everything else is the person's: if that is not enough, tell them the disk is full and what takes the most, and ask what may go. " +
            "Once the check works, do the task below now for what is new since the state it had saved. What it prints only because your repair changed or reset that state is not news: save it as seen, the way the task does. When nothing else is new, end with `staySilent`. " +
            "When you cannot make it work, or the fault lies outside the script, such as a site that refuses it, leave the task undone and do not end with `staySilent`. " +
            "Write the person one short message instead: that this task is not working and why, in plain words without quoting what it printed, since when and how many times in a row if it is not the first, and that it tries again on schedule until they pause or delete it in `/tasks`."

// a task's own text may ask for silence on an error, and nobody would learn that it stopped working
private const val SAY_WHAT_IS_BROKEN_HINT =
    "When something it needs does not work and you cannot get around that, say so in one short message, at every such fire, even if you said it before or the task asks for silence on an error: silence passes for no news."

private const val RETRY_HINT =
    "An earlier attempt at this task ended without delivering anything. " +
            "Whatever its tools changed still stands, so look at the conversation before doing it again. " +
            "Get to the result faster this time: gather only what the task needs, then send it."
