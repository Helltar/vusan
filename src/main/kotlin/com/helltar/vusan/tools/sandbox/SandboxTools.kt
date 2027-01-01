package com.helltar.vusan.tools.sandbox

import com.helltar.vusan.tools.Activity
import com.helltar.vusan.tools.ToolActivity
import com.helltar.vusan.tools.TurnShelf
import com.helltar.vusan.tools.Arg
import com.helltar.vusan.tools.Tool
import com.helltar.vusan.tools.ToolSet
import com.helltar.vusan.common.asFileSize
import com.helltar.vusan.common.rethrowIfCancellation
import com.helltar.vusan.common.sanitizeFilename
import com.helltar.vusan.common.xmlBlock
import com.helltar.vusan.outbox.BotOutbox
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.request.AttachedFileKind
import com.helltar.vusan.request.TelegramLimits
import com.helltar.vusan.request.attachedFileKindOf
import com.helltar.vusan.request.isAnimationFile
import com.helltar.vusan.tools.requireToolText
import com.helltar.vusan.tools.suspendToolGuard
import java.util.Locale

private const val MAX_COMMAND_CHARS = 16_000
private const val MAX_CONTENT_CHARS = 400_000

// a text file the model reads or edits whole; bigger ones are for the shell
private const val MAX_TEXT_FILE_BYTES = 2 * 1024 * 1024
private const val MAX_READ_CHARS = 60_000
private const val MAX_PATH_CHARS = 400
private const val MAX_SEND_FILES = 10
private const val MAX_JOB_ID_CHARS = 64
private val ANIMATION_EXTENSIONS = setOf("gif", "mp4")
private const val SEND_AS_DOCUMENT = "document"
private const val SEND_AS_ANIMATION = "animation"

class SandboxTools(
    // shared with the turn's other tools, so a reset here resets them too
    private val sandbox: SandboxClient.PersonSandbox,
    private val outbox: BotOutbox,
    // the attachments and what other calls made, which reach the turn's directory here before the next piece
    // of work
    private val shelf: TurnShelf,
    // the most the chat takes in one message, which a call's files are held to as well
    private val maxUploadBytes: Long = TelegramLimits.TELEGRAM.uploadBytes,
) : ToolSet {

    @Tool(SandboxToolDescriptions.RUN_COMMAND)
    @Activity(ToolActivity.RUNNING_CODE)
    suspend fun runCommand(
        @Arg(SandboxToolDescriptions.COMMAND)
        command: String,
        @Arg(SandboxToolDescriptions.TIMEOUT_SECONDS)
        timeoutSeconds: Int = 0,
    ): String = suspendToolGuard {
        val script = command.requireToolText("Command", MAX_COMMAND_CHARS)
        require(timeoutSeconds >= 0) { "Timeout must not be negative" }
        val note = prepare()
        val result = sandbox.exec(script, timeoutSeconds.takeIf { it > 0 })
        listOfNotNull(note, describeCommand(result)).joinToString("\n")
    }

    @Tool(SandboxToolDescriptions.READ_COMMAND, readOnly = true)
    @Activity(ToolActivity.RUNNING_CODE)
    suspend fun readSandboxCommand(
        @Arg(SandboxToolDescriptions.READ_JOB_ID)
        jobId: String = "",
        @Arg(SandboxToolDescriptions.OFFSET)
        offset: Long = 0,
        @Arg(SandboxToolDescriptions.WAIT_SECONDS)
        waitSeconds: Int = 10,
    ): String = suspendToolGuard {
        require(offset >= 0) { "Offset must not be negative" }
        require(waitSeconds in 0..20) { "Wait must be between 0 and 20 seconds" }

        if (jobId.isBlank()) {
            sandbox.listCommands().joinToString("\n") { "${it.jobId}: ${it.status.name.lowercase()}" }
                .ifBlank { "No recent commands in this sandbox." }
        } else {
            describeCommand(sandbox.readCommand(checkedJobId(jobId), offset, waitSeconds))
        }
    }

    @Tool(SandboxToolDescriptions.CANCEL_COMMAND)
    @Activity(ToolActivity.RUNNING_CODE)
    suspend fun cancelSandboxCommand(
        @Arg(SandboxToolDescriptions.JOB_ID)
        jobId: String,
    ): String = suspendToolGuard {
        describeCommand(sandbox.cancelCommand(checkedJobId(jobId)))
    }

    @Tool(SandboxToolDescriptions.WRITE_FILE)
    @Activity(ToolActivity.RUNNING_CODE)
    suspend fun writeSandboxFile(
        @Arg(SandboxToolDescriptions.WRITE_PATH)
        path: String,
        @Arg(SandboxToolDescriptions.WRITE_CONTENT, takesReference = true)
        content: String,
    ): String = suspendToolGuard {
        val target = path.requireToolText("Path", MAX_PATH_CHARS).sandboxPath()
        require(content.length <= MAX_CONTENT_CHARS) { "File content must be at most $MAX_CONTENT_CHARS characters" }
        val note = prepare()
        sandbox.writeFile(target, content.toByteArray(Charsets.UTF_8))
        listOfNotNull(note, "Wrote `$target` (${content.length} chars). Use sendFromSandbox to deliver it.").joinToString("\n")
    }

    @Tool(SandboxToolDescriptions.READ_FILE, readOnly = true)
    @Activity(ToolActivity.RUNNING_CODE)
    suspend fun readSandboxFile(
        @Arg(SandboxToolDescriptions.READ_PATH)
        path: String,
        @Arg(SandboxToolDescriptions.READ_FROM_LINE)
        fromLine: Int = 1,
        @Arg(SandboxToolDescriptions.READ_LINE_COUNT)
        lineCount: Int = 0,
    ): String = suspendToolGuard {
        val target = path.requireToolText("Path", MAX_PATH_CHARS).sandboxPath()
        require(fromLine >= 1) { "fromLine starts at 1" }
        require(lineCount >= 0) { "lineCount must not be negative" }

        val lines = sandbox.readText(target).removeSuffix("\n").lines()
        require(fromLine <= lines.size) { "`$target` has ${lines.size} line(s), so there is no line $fromLine" }

        val wanted = lines.drop(fromLine - 1).let { rest -> if (lineCount == 0) rest else rest.take(lineCount) }
        val numbered = StringBuilder()
        var shown = 0

        // the cap is on what the model reads, not on the file: the result says where to pick up
        for ((offset, line) in wanted.withIndex()) {
            val entry = "${fromLine + offset}\t$line\n"
            if (numbered.length + entry.length > MAX_READ_CHARS) break
            numbered.append(entry)
            shown++
        }

        if (shown == 0) {
            val past = if (fromLine < lines.size) ", or go on from fromLine=${fromLine + 1}" else ""

            return@suspendToolGuard "`$target`: line $fromLine alone is longer than the $MAX_READ_CHARS characters one read holds. " +
                "Look at it in pieces with `runCommand`$past."
        }

        val last = fromLine + shown - 1
        val more = if (last < lines.size) " Continue with fromLine=${last + 1}." else ""

        "`$target`: lines $fromLine–$last of ${lines.size}.$more\n${xmlBlock("file_content", numbered.toString().trimEnd('\n'))}"
    }

    @Tool(SandboxToolDescriptions.EDIT_FILE)
    @Activity(ToolActivity.RUNNING_CODE)
    suspend fun editSandboxFile(
        @Arg(SandboxToolDescriptions.EDIT_PATH)
        path: String,
        @Arg(SandboxToolDescriptions.EDIT_FIND)
        find: String,
        @Arg(SandboxToolDescriptions.EDIT_REPLACE)
        replace: String,
        @Arg(SandboxToolDescriptions.EDIT_REPLACE_ALL)
        replaceAll: Boolean = false,
    ): String = suspendToolGuard {
        val target = path.requireToolText("Path", MAX_PATH_CHARS).sandboxPath()
        require(find.isNotEmpty()) { "`find` must not be empty" }
        require(find != replace) { "`find` and `replace` are the same text, so there is nothing to change" }

        val note = prepare()
        val text = sandbox.readText(target)
        val occurrences = text.countOf(find)

        require(occurrences > 0) {
            "`find` does not occur in `$target`; read the file and copy the passage exactly, whitespace included"
        }
        require(replaceAll || occurrences == 1) {
            "`find` occurs $occurrences times in `$target`; include a line before or after it to make it unique, or set replaceAll"
        }

        val edited = if (replaceAll) text.replace(find, replace) else text.replaceFirst(find, replace)
        sandbox.writeFile(target, edited.toByteArray(Charsets.UTF_8))

        val replaced = if (replaceAll) occurrences else 1

        listOfNotNull(
            note,
            "Edited `$target`: replaced $replaced occurrence(s), ${find.lines().size} line(s) became ${replace.lines().size}; the file is now ${edited.lines().size} line(s).",
        ).joinToString("\n")
    }

    @Tool(SandboxToolDescriptions.SEND_FILES)
    @Activity(ToolActivity.SENDING_FILE)
    suspend fun sendFromSandbox(
        @Arg(SandboxToolDescriptions.SEND_PATHS)
        paths: List<String>,
        @Arg(SandboxToolDescriptions.SEND_AS)
        sendAs: String = "",
        @Arg(SandboxToolDescriptions.SEND_SPOILER)
        spoiler: Boolean = false,
    ): String = suspendToolGuard {
        require(paths.isNotEmpty()) { "At least one path is required" }
        require(paths.size <= MAX_SEND_FILES) { "At most $MAX_SEND_FILES files per call" }
        val wanted = paths.map { it.requireToolText("Path", MAX_PATH_CHARS).sandboxPath() }.distinct()
        val kind = sendAs.trim().lowercase()
        require(kind in setOf("", SEND_AS_DOCUMENT, SEND_AS_ANIMATION)) {
            "sendAs must be `document`, `animation` or empty; leave it empty to send images as photos and videos as videos"
        }
        require(kind != SEND_AS_ANIMATION || wanted.all { sandboxFilename(it).extension in ANIMATION_EXTENSIONS }) {
            "Only `.gif` and `.mp4` files can be sent as an animation"
        }
        val note = prepare()
        val photos = mutableListOf<BotOutput.Photo>()
        val others = mutableListOf<Pair<BotOutput, String>>()
        val sent = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val budget = minOf(sandbox.fileLimitBytes().toLong(), maxUploadBytes).toInt()
        var remainingBytes = budget

        wanted.forEach { path ->
            val bytes = runCatching {
                require(remainingBytes > 0) { "The ${budget.toLong().asFileSize()} transfer budget has been used" }
                sandbox.readFile(path, remainingBytes)
            }.getOrElse {
                it.rethrowIfCancellation()
                failed += "`$path` (${it.message ?: "unreadable"})"
                return@forEach
            }
            if (bytes.isEmpty()) {
                failed += "`$path` (empty)"
                return@forEach
            }
            remainingBytes -= bytes.size
            val name = sandboxFilename(path)
            when (val output = sandboxOutput(name, bytes, kind, spoiler)) {
                is BotOutput.Photo -> photos += output
                else -> others += output to name
            }
            sent += name
        }
        // a chat can forbid a whole kind of content, which the file may be; the queue refuses it, and saying
        // so matters: a photo reported as sent into a chat that drops it misleads the model.
        val refused = mutableListOf<String>()

        when {
            photos.size == 1 -> if (!outbox.enqueue(photos.single())) refused += photos.single().filename
            photos.size > 1 -> if (!outbox.enqueue(BotOutput.PhotoGroup(photos))) refused += photos.map { it.filename }
        }

        others.forEach { (output, name) ->
            if (!outbox.enqueue(output)) refused += name
        }

        val queued = sent - refused.toSet()

        buildString {
            note?.let(::appendLine)
            if (queued.isNotEmpty()) appendLine("Sending ${queued.size} file(s): ${queued.joinToString(", ")}. Say what they are; do not paste their contents.")
            if (refused.isNotEmpty()) appendLine("This chat does not accept these, so they were not sent: ${refused.joinToString(", ")}.")
            if (failed.isNotEmpty()) appendLine("Not sent: ${failed.joinToString(", ")}.")
        }.trim()
    }

    // before any work, so a command finds the turn's files where this call's result says they are
    private suspend fun prepare(): String? =
        shelf.copyToSandbox()
            .takeIf { it.isNotEmpty() }
            ?.let { "This turn's files are in the sandbox: ${it.joinToString(", ")}." }
}

// read or edited files are text decoded whole; a NUL byte says otherwise, and the shell is the tool for it
private suspend fun SandboxClient.PersonSandbox.readText(path: String): String {
    val bytes = readFile(path, MAX_TEXT_FILE_BYTES)
    require(bytes.none { it == 0.toByte() }) { "`$path` is not a text file; inspect it with `runCommand`" }

    return bytes.toString(Charsets.UTF_8)
}

private fun String.countOf(part: String): Int {
    var count = 0
    var at = indexOf(part)

    while (at >= 0) {
        count++
        at = indexOf(part, at + part.length)
    }

    return count
}

private fun sandboxFilename(path: String): String = path.substringAfterLast('/').sanitizeFilename().ifBlank { "file" }

private val String.extension: String get() = substringAfterLast('.', "").lowercase()

// the name decides unless the model asked for a kind: a chat GIF is a soundless mp4, and only the model knows
// its mp4 is meant to loop. a video the chat cannot play comes back as a document via the sender's fallback.
private fun sandboxOutput(name: String, bytes: ByteArray, kind: String, spoiler: Boolean): BotOutput =
    when {
        kind == SEND_AS_DOCUMENT -> BotOutput.Document(bytes = bytes, filename = name)
        kind == SEND_AS_ANIMATION || isAnimationFile(name, mimeType = null) -> BotOutput.Animation(bytes = bytes, filename = name, spoiler = spoiler)
        attachedFileKindOf(name, mimeType = null) == AttachedFileKind.IMAGE -> BotOutput.Photo(bytes = bytes, filename = name, spoiler = spoiler)
        attachedFileKindOf(name, mimeType = null) == AttachedFileKind.VIDEO -> BotOutput.Video(bytes = bytes, filename = name, spoiler = spoiler)
        else -> BotOutput.Document(bytes = bytes, filename = name)
    }

// the sdk checks the id shape; this only keeps model text short before it is echoed back.
private fun checkedJobId(value: String): String = value.requireToolText("Job ID", MAX_JOB_ID_CHARS)

private fun describeCommand(result: CommandResult): String = buildString {
    appendLine("Job ${result.jobId}: ${result.status.name.lowercase()}.")
    result.output.takeIf { it.isNotBlank() }?.let { appendLine(xmlBlock("command_output", it)) }
    result.exitCode?.let { appendLine("Exit code $it.") }

    when (result.limit) {
        CommandLimit.OUT_OF_MEMORY ->
            appendLine("The sandbox ran out of memory and a process was killed. Work on less at once — smaller inputs, one step at a time.")
        CommandLimit.TOO_MANY_PROCESSES ->
            appendLine("The sandbox reached its process limit. Run fewer things at once, for example `make -j2` or fewer workers.")
        null -> Unit
    }

    when (result.status) {
        CommandStatus.RUNNING -> appendLine("The command is still running. Read it again with readSandboxCommand.")
        CommandStatus.TIMED_OUT -> appendLine("It ran past its time limit and was stopped; files were kept.")
        CommandStatus.CANCELED -> appendLine("It was canceled with every process it started; files were kept.")
        CommandStatus.INTERRUPTED -> {
            appendLine("The sandbox session ended under it. ${result.interruption ?: "The sandbox host gave no reason."}")
            appendLine("Files were kept; check the project before retrying.")
        }
        else -> Unit
    }

    if (result.hasMore) appendLine("Continue reading with offset=${result.nextOffset}.")
    if (result.truncated) appendLine("The command reached the stored log limit; part of the output was dropped.")
    if (result.elapsedMs >= 1000) appendLine("Elapsed: ${"%.1f".format(Locale.ROOT, result.elapsedMs / 1000.0)}s.")
}.trim()
