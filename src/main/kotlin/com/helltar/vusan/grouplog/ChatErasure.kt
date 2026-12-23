package com.helltar.vusan.grouplog

import com.helltar.vusan.conversation.ConversationRepository
import com.helltar.vusan.memory.MemoryRepository
import com.helltar.vusan.memory.memoryOwner
import com.helltar.vusan.infra.Db
import com.helltar.vusan.request.ChatRef

/**
 * Forgets a group for the bot's owner: its log and diary, or with [Scope.EVERYTHING] also what the bot keeps
 * about the group and every person's conversation with it there. A conversation that stays loses what its turns
 * had read out of the log, though a recap already written from it keeps its own words. Scheduled tasks stay,
 * being somebody's reminders rather than a record.
 *
 * The rows go with their pages zeroed (`secure_delete`), the search index is merged, and the write-ahead log is
 * emptied, so nothing is left in the database file; copies of it elsewhere are out of reach.
 */
class ChatErasure(
    private val groupLog: GroupLogRepository,
    private val memory: MemoryRepository,
    private val conversation: ConversationRepository,
    // the tools whose results quote the log, which history keeps as it keeps any tool's
    private val logTools: Set<String>,
    // drops what the chat's polls asked, whose answers the log records
    private val forgetPolls: suspend (ChatRef) -> Unit,
    // drops the requests kept in memory for the chat's conversations, which carry what the log said
    private val forgetSentRequests: (ChatRef) -> Unit,
) {

    enum class Scope { LOG_AND_DIARY, EVERYTHING }

    /** What [erase] removed, for the owner's report. */
    data class Erased(
        val messages: Int,
        val diaryEntries: Int,
        val memories: Int = 0,
        val conversationMessages: Int = 0,
        val people: Long = 0,
    )

    /**
     * Every group there is something to forget about. One whose log and diary are gone still may have a memory and
     * conversations, and must not drop out of reach with them.
     */
    suspend fun recordedChats(): List<RecordedChat> {
        val logged = groupLog.recordedChats()
        val others = (memory.groups() + conversation.groups()).toSet() - logged.mapTo(mutableSetOf()) { it.chat }

        return logged + others.map { RecordedChat(it, messages = 0L, firstAt = null, lastAt = null, diaryDays = 0L) }
    }

    suspend fun erase(chat: ChatRef, scope: Scope): Erased {
        val log = groupLog.clear(chat)

        val erased =
            when (scope) {
                Scope.LOG_AND_DIARY -> {
                    conversation.dropToolResults(chat, logTools)

                    Erased(log.messages, log.diaryEntries)
                }

                Scope.EVERYTHING -> {
                    val memories = memory.clearScope(chat.memoryOwner)
                    val conversations = conversation.clearChat(chat)

                    Erased(log.messages, log.diaryEntries, memories, conversations.messages, conversations.people)
                }
            }

        forgetPolls(chat)
        forgetSentRequests(chat)
        Db.checkpoint()

        return erased
    }
}
