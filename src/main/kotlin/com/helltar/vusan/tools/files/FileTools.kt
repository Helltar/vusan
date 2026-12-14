package com.helltar.vusan.tools.files

import com.helltar.vusan.tools.Activity
import com.helltar.vusan.tools.ToolActivity
import com.helltar.vusan.common.asFileSize
import com.helltar.vusan.tools.Arg
import com.helltar.vusan.tools.Tool
import com.helltar.vusan.tools.ToolSet
import com.helltar.vusan.common.sanitizeFilename
import com.helltar.vusan.outbox.BotOutbox
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.tools.requireToolText
import com.helltar.vusan.tools.keepOnShelf
import com.helltar.vusan.tools.keptNotSent
import com.helltar.vusan.tools.refusedByChat
import com.helltar.vusan.tools.suspendToolGuard

private const val MAX_URL_CHARS = 2_000

class FileTools(
    private val downloads: FileDownloadClient,
    private val outbox: BotOutbox,
) : ToolSet {

    @Tool(FileToolDescriptions.SEND_FILE)
    @Activity(ToolActivity.SENDING_FILE)
    suspend fun sendFile(
        @Arg(FileToolDescriptions.CONTENT, takesReference = true)
        content: String,
        @Arg(FileToolDescriptions.FILENAME)
        filename: String,
    ): String = suspendToolGuard {
        require(content.isNotEmpty()) { "File content must not be empty" }

        val safeName = filename.sanitizeFilename().ifBlank { "file.txt" }
        val bytes = content.toByteArray(Charsets.UTF_8)

        val label = keepOnShelf(safeName, bytes)

        if (!outbox.enqueue(BotOutput.Document(bytes = bytes, filename = safeName)))
            return@suspendToolGuard "This chat does not accept documents, so it was not sent. " + keptNotSent("""File "$safeName"""", label)

        """File "$safeName" ready (${content.length} chars) and will be sent."""
    }

    @Tool(FileToolDescriptions.DOWNLOAD_FILE)
    @Activity(ToolActivity.SENDING_FILE)
    suspend fun downloadFile(
        @Arg(FileToolDescriptions.DOWNLOAD_URL)
        url: String,
        @Arg(FileToolDescriptions.DOWNLOAD_FILENAME)
        filename: String = "",
        @Arg(FileToolDescriptions.DOWNLOAD_SEND)
        send: Boolean = true,
    ): String = suspendToolGuard {
        val target = url.requireToolText("Download URL", MAX_URL_CHARS)

        if (send && !outbox.capabilities.documents)
            return@suspendToolGuard refusedByChat("documents")

        when (val result = downloads.download(target, filename)) {
            is FileDownloadResult.Success -> {
                val label = keepOnShelf(result.filename, result.bytes)

                if (!send) return@suspendToolGuard keptNotSent("\"${result.filename}\" (${result.bytes.size.toLong().asFileSize()})", label)

                outbox.enqueue(BotOutput.Document(bytes = result.bytes, filename = result.filename))

                """Downloaded "${result.filename}" (${result.bytes.size.toLong().asFileSize()}) and it will be sent."""
            }

            is FileDownloadResult.TooLarge -> {
                val limit = downloads.maxBytes.asFileSize()
                val size = result.sizeBytes?.let { "is ${it.asFileSize()}" } ?: "is larger than $limit"

                "The file at $target $size, above the chat's $limit upload limit for bots. " +
                        "Tell the user it is too large to send and give them the direct link instead."
            }
        }
    }
}
