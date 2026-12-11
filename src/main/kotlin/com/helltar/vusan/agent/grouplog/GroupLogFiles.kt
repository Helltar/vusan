package com.helltar.vusan.agent.grouplog

import com.helltar.vusan.request.AttachedFile
import com.helltar.vusan.request.ChatRef

/**
 * Turns what `telegram/` wrote down about a logged message's file back into a file a tool can load. The log
 * keeps the reference as text it never reads, and only `telegram/` knows how to fetch the file with it.
 */
fun interface LoggedFiles {

    /** The file [media] names, captioned [caption], with [keepReading] attached; `null` when it cannot be read back. */
    fun fileOf(media: String, caption: String?, keepReading: suspend (String) -> Unit): AttachedFile?
}

/**
 * Opens the file a message of the group log carried, named as `message:<number>` wherever a tool takes a file,
 * and keeps what a tool read out of it — a transcript, a description — beside the message.
 *
 * Nothing is fetched until a tool loads the file, and nothing is read out of one unless a turn asked: a voice
 * message or a video goes to a model only when someone in the chat wanted it to. The one exception is the
 * initiative's look, which is shown the newest photos of the lines it reads and keeps nothing of them.
 */
class GroupLogFiles(
    private val repository: GroupLogRepository,
    private val files: LoggedFiles,
) {

    suspend fun file(chat: ChatRef, messageId: Int): AttachedFile {
        val entry = requireNotNull(repository.findMessage(chat, messageId)) { "message $messageId is not in this group's log" }

        val media =
            requireNotNull(entry.media) {
                if (entry.descriptor == null && entry.kind in TEXT_KINDS) {
                    "message $messageId carries no file"
                } else {
                    "the file of message $messageId was not kept: the log keeps files only of messages sent since it began to"
                }
            }

        return requireNotNull(files.fileOf(media, entry.text) { repository.keepReading(chat, messageId, it) }) {
            "the file of message $messageId cannot be read back"
        }
    }

    private companion object {
        val TEXT_KINDS = setOf("text", "rich message")
    }
}
