package com.helltar.vusan.agent

import com.helltar.vusan.agent.conversation.ConversationRepository
import com.helltar.vusan.agent.grouplog.GroupLogRepository
import com.helltar.vusan.agent.grouplog.RecordedChat
import com.helltar.vusan.agent.memory.MemoryRepository
import com.helltar.vusan.agent.memory.memoryOwner
import com.helltar.vusan.infra.Db
import com.helltar.vusan.request.ChatRef

/**
 * Forgets a group for the bot's owner: its log and diary, or with [Scope.EVERYTHING] also what the bot keeps
 * about the group and every person's conversation with it there. Scheduled tasks stay, being somebody's
 * reminders rather than a record.
 *
 * The rows go with their pages zeroed (`secure_delete`), the search index is merged, and the write-ahead log is
 * emptied, so nothing is left in the database file; copies of it elsewhere are out of reach.
 */
class ChatErasure(
    private val groupLog: GroupLogRepository,
    private val memory: MemoryRepository,
    private val conversation: ConversationRepository,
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

    suspend fun recordedChats(): List<RecordedChat> = groupLog.recordedChats()

    suspend fun erase(chat: ChatRef, scope: Scope): Erased {
        val log = groupLog.clear(chat)

        val erased =
            when (scope) {
                Scope.LOG_AND_DIARY -> Erased(log.messages, log.diaryEntries)

                Scope.EVERYTHING -> {
                    val memories = memory.clearScope(chat.memoryOwner)
                    val conversations = conversation.clearChat(chat)

                    Erased(log.messages, log.diaryEntries, memories, conversations.messages, conversations.people)
                }
            }

        forgetSentRequests(chat)
        Db.checkpoint()

        return erased
    }
}
