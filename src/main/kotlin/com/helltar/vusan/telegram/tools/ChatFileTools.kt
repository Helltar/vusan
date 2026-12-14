package com.helltar.vusan.telegram.tools

import com.helltar.vusan.tools.Activity
import com.helltar.vusan.tools.ToolActivity
import com.helltar.vusan.request.TelegramLimits
import com.helltar.vusan.tools.Arg
import com.helltar.vusan.tools.Tool
import com.helltar.vusan.tools.ToolSet
import com.helltar.vusan.common.rethrowIfCancellation
import com.helltar.vusan.common.sanitizeFilename
import com.helltar.vusan.outbox.BotOutbox
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.telegram.delivery.isFileTooBig
import com.helltar.vusan.telegram.delivery.isWrongFileIdentifier
import com.helltar.vusan.telegram.downloadFileById
import com.helltar.vusan.tools.files.FileTools
import com.helltar.vusan.common.asFileSize
import com.helltar.vusan.tools.files.hasFileExtension
import com.helltar.vusan.tools.keepOnShelf
import com.helltar.vusan.tools.keptNotSent
import com.helltar.vusan.tools.refusedByChat
import com.helltar.vusan.tools.requireToolText
import com.helltar.vusan.tools.suspendToolGuard
import org.telegram.telegrambots.meta.generics.TelegramClient

private const val MAX_FILE_ID_CHARS = 200
private const val DEFAULT_CHAT_FILE_NAME = "file"

/**
 * Resends a file telegram already holds, by its id. A `file_id` names a file within one bot's view of one chat
 * and is sent through the Bot API client, so this is apart from [FileTools], which needs neither.
 */
class ChatFileTools(
    private val telegram: TelegramClient,
    private val outbox: BotOutbox,
    // telegram serves bots stored files only up to its download limit, whatever the chat could upload
    private val limits: TelegramLimits = TelegramLimits.TELEGRAM,
) : ToolSet {

    @Tool(ChatFileToolDescriptions.SEND_CHAT_FILE)
    @Activity(ToolActivity.SENDING_FILE)
    suspend fun sendChatFile(
        @Arg(ChatFileToolDescriptions.CHAT_FILE_ID)
        fileId: String,
        @Arg(ChatFileToolDescriptions.CHAT_FILENAME)
        filename: String = "",
        @Arg(ChatFileToolDescriptions.CHAT_SEND)
        send: Boolean = true,
    ): String = suspendToolGuard {
        val id = fileId.requireToolText("File id", MAX_FILE_ID_CHARS)

        if (send && !outbox.capabilities.documents)
            return@suspendToolGuard refusedByChat("documents")

        val file =
            runCatching { telegram.downloadFileById(id) }
                .getOrElse { error ->
                    error.rethrowIfCancellation()

                    return@suspendToolGuard when {
                        error.isFileTooBig() ->
                            "Telegram serves bots files of at most ${limits.downloadMb} MB and this one is larger, " +
                                    "so it cannot be fetched at all. Tell the user that."

                        error.isWrongFileIdentifier() ->
                            "Telegram does not know file_id=[$id]. Pass a `file_id` exactly as it appears in the " +
                                    "metadata of the message holding the file, never a `file_unique_id` or a guess."

                        else -> throw error
                    }
                }

        val name = chatFilename(filename, file.path)
        val label = keepOnShelf(name, file.bytes)

        if (!send) return@suspendToolGuard keptNotSent("\"$name\" (${file.bytes.size.toLong().asFileSize()})", label)

        outbox.enqueue(BotOutput.Document(bytes = file.bytes, filename = name))

        """Downloaded "$name" (${file.bytes.size.toLong().asFileSize()}) from Telegram and it will be sent."""
    }
}

// the model rarely has a name (stickers and photos carry none), so telegram's path (`stickers/file_15.webp`)
// names the file, or at least lends its extension.
private fun chatFilename(requested: String, telegramPath: String?): String {
    val served = telegramPath?.substringAfterLast('/').orEmpty().sanitizeFilename()
    val name = requested.sanitizeFilename().ifBlank { served }.ifBlank { DEFAULT_CHAT_FILE_NAME }

    if (name.hasFileExtension) return name

    val extension = served.substringAfterLast('.', "")

    return if (extension.isEmpty()) name else "$name.$extension"
}
