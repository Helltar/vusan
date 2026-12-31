package com.helltar.vusan.conversation

import com.helltar.vusan.infra.Db.dbRead
import com.helltar.vusan.infra.Db.dbTransaction
import com.helltar.vusan.infra.tables.ConversationMessagesTable
import com.helltar.vusan.infra.tables.ConversationsTable
import com.helltar.vusan.request.ChatRef
import com.helltar.vusan.request.ConversationScope
import com.helltar.vusan.request.UserRef
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert
import java.time.Instant
import java.util.UUID

data class ConversationInteraction(
    val id: String,
    val lastMessageId: Long,
    val createdAt: Instant,
    val turns: List<ChatTurn>,
) {

    init {
        require(id.isNotBlank()) { "Chat interaction id must not be blank" }
        require(lastMessageId > 0L) { "Chat interaction last message id must be positive" }
        require(turns.firstOrNull()?.role == ChatRole.USER) { "Chat interaction must start with a USER turn" }
    }
}

data class ConversationSnapshot(
    val summary: String?,
    val summarizedThroughMessageId: Long,
    val interactions: List<ConversationInteraction>,
    val stats: ConversationStats,
)

data class ConversationStats(
    val storedInteractions: Int,
    val storedMessages: Int,
    val storedChars: Long,
    val unsummarizedInteractions: Int,
    val unsummarizedMessages: Int,
)

/**
 * The stored conversation between one person and the bot **in one chat**. Every method takes a whole
 * [ConversationScope]: history replays as that user's own `user`/`assistant` turns, so one thread per user
 * would let a private exchange resurface in a group. What travels between chats is durable memory ([com.helltar.vusan.memory]), not raw
 * turns.
 */
class ConversationRepository {

    suspend fun load(scope: ConversationScope): ConversationSnapshot = dbRead {
        val summary = loadSummary(scope)
        val rows = loadRows(scope)
        val allInteractions = rows.toInteractions()
        val unsummarized =
            allInteractions.filter { interaction ->
                interaction.lastMessageId > summary.throughMessageId
            }

        ConversationSnapshot(
            summary = summary.content,
            summarizedThroughMessageId = summary.throughMessageId,
            interactions = unsummarized,
            stats =
                ConversationStats(
                    storedInteractions = allInteractions.size,
                    storedMessages = rows.size,
                    storedChars = rows.sumOf { it.turn.content.length.toLong() },
                    unsummarizedInteractions = unsummarized.size,
                    unsummarizedMessages = unsummarized.sumOf { it.turns.size },
                ),
        )
    }

    /**
     * Stores [turns] as one interaction and returns its id, or `null` when there was nothing to store or the
     * conversation was cleared since [readAtRevision]: a turn that read the history before a `/clear` or a
     * `/forget` would otherwise write what it was built from back.
     */
    suspend fun appendInteraction(scope: ConversationScope, turns: List<ChatTurn>, readAtRevision: Long? = null): String? = dbTransaction {
        if (turns.isEmpty()) return@dbTransaction null
        if (readAtRevision != null && revisionOf(scope) != readAtRevision) return@dbTransaction null

        require(turns.first().role == ChatRole.USER) { "Chat interaction must start with a USER turn" }

        val interactionId = UUID.randomUUID().toString()

        ConversationMessagesTable.batchInsert(turns) { turn ->
            this[ConversationMessagesTable.userId] = scope.user.id
            this[ConversationMessagesTable.chatId] = scope.chat.id
            this[ConversationMessagesTable.interactionId] = interactionId
            this[ConversationMessagesTable.role] = turn.role.name
            this[ConversationMessagesTable.content] = turn.content
            this[ConversationMessagesTable.toolCallId] = turn.toolCallId
            this[ConversationMessagesTable.toolName] = turn.toolName
            this[ConversationMessagesTable.toolIsError] = turn.toolIsError
        }

        interactionId
    }

    suspend fun storeSummary(
        scope: ConversationScope,
        expectedThroughMessageId: Long,
        throughMessageId: Long,
        content: String?,
    ): Boolean = dbTransaction {
        require(throughMessageId > expectedThroughMessageId) { "Summary checkpoint must advance" }
        require(content == null || content.isNotBlank()) { "Conversation summary must not be blank" }

        val current = loadSummary(scope)
        if (current.throughMessageId != expectedThroughMessageId) return@dbTransaction false

        val checkpointExists =
            ConversationMessagesTable
                .select(ConversationMessagesTable.id)
                .where { conversationIs(scope) and (ConversationMessagesTable.id eq throughMessageId) }
                .limit(1)
                .any()

        if (!checkpointExists) return@dbTransaction false

        // the row may not exist yet: a never-cleared conversation has nothing to say until its first recap,
        // and its starting revision is what a clear counts up from.
        ConversationsTable.upsert(
            onUpdate = {
                it[ConversationsTable.summary] = content
                it[ConversationsTable.summarizedThroughMessageId] = throughMessageId
            },
        ) {
            it[ConversationsTable.userId] = scope.user.id
            it[ConversationsTable.chatId] = scope.chat.id
            it[ConversationsTable.revision] = 0L
            it[ConversationsTable.summary] = content
            it[ConversationsTable.summarizedThroughMessageId] = throughMessageId
        }

        true
    }

    suspend fun pruneCompacted(
        scope: ConversationScope,
        maxStoredInteractions: Int,
        rawRetentionCutoff: Instant,
    ): Int = dbTransaction {
        require(maxStoredInteractions > 0) { "maxStoredInteractions must be positive" }

        val summaryThrough = loadSummary(scope).throughMessageId
        if (summaryThrough == 0L) return@dbTransaction 0

        // ids and dates only: the texts of a long conversation are megabytes, and this holds the write lock
        val interactions = storedInteractions(scope)
        val overflow = (interactions.size - maxStoredInteractions).coerceAtLeast(0)
        val overflowIds = interactions.take(overflow).mapTo(mutableSetOf()) { it.id }
        val expiredIds =
            interactions
                .asSequence()
                .filter { it.createdAt.isBefore(rawRetentionCutoff) }
                .mapTo(mutableSetOf()) { it.id }

        val removableIds =
            interactions
                .filter { it.lastMessageId <= summaryThrough && (it.id in overflowIds || it.id in expiredIds) }
                .mapTo(mutableSetOf()) { it.id }

        if (removableIds.isEmpty()) return@dbTransaction 0

        ConversationMessagesTable.deleteWhere {
            conversationIs(scope) and (ConversationMessagesTable.interactionId inList removableIds)
        }

        removableIds.size
    }

    /**
     * [pruneCompacted]'s retention for conversations nobody returned to. A turn prunes its own conversation
     * on the way out, so this covers people who stopped writing, whose rows would otherwise outlive
     * retention. At most [maxConversations] per pass; the next pass takes the rest, so only conversations
     * with expired rows under their recap count: one with nothing to prune would hold its slot forever.
     */
    suspend fun pruneExpired(
        maxStoredInteractions: Int,
        rawRetentionCutoff: Instant,
        maxConversations: Int,
    ): Int {
        val expired =
            dbRead {
                ConversationMessagesTable
                    .join(ConversationsTable, JoinType.INNER) {
                        (ConversationsTable.userId eq ConversationMessagesTable.userId) and
                                (ConversationsTable.chatId eq ConversationMessagesTable.chatId)
                    }
                    .select(
                        ConversationMessagesTable.userId,
                        ConversationMessagesTable.chatId,
                    )
                    .where {
                        (ConversationMessagesTable.createdAt less rawRetentionCutoff) and
                                (ConversationMessagesTable.id lessEq ConversationsTable.summarizedThroughMessageId)
                    }
                    .withDistinct()
                    .limit(maxConversations)
                    .map {
                        ConversationScope(
                            user = UserRef(it[ConversationMessagesTable.userId]),
                            chat = ChatRef(it[ConversationMessagesTable.chatId]),
                        )
                    }
            }

        return expired.sumOf { pruneCompacted(it, maxStoredInteractions, rawRetentionCutoff) }
    }

    // the last exchange with this user in this chat. rows are inserted in order, so the newest id has the
    // newest time. the current turn is stored after the run, so during a turn this is the previous exchange.
    suspend fun lastInteractionAt(scope: ConversationScope): Instant? = dbRead {
        ConversationMessagesTable
            .select(ConversationMessagesTable.createdAt)
            .where { conversationIs(scope) }
            .orderBy(ConversationMessagesTable.id to SortOrder.DESC)
            .limit(1)
            .firstOrNull()
            ?.get(ConversationMessagesTable.createdAt)
    }

    suspend fun revision(scope: ConversationScope): Long = dbRead { revisionOf(scope) }

    /**
     * The revision a turn starts from, its row made first where the conversation has none yet: a wipe counts
     * only on a row, and a turn whose wipe went uncounted would store its exchange after it.
     */
    suspend fun revisionForTurn(scope: ConversationScope): Long {
        if (hasRow(scope)) return revision(scope)

        return dbTransaction {
            ConversationsTable.insertIgnore {
                it[ConversationsTable.userId] = scope.user.id
                it[ConversationsTable.chatId] = scope.chat.id
                it[ConversationsTable.revision] = 0L
            }

            revisionOf(scope)
        }
    }

    suspend fun clear(scope: ConversationScope) {
        dbTransaction {
            ConversationMessagesTable.deleteWhere { conversationIs(scope) }

            // the recap goes with the turns it covered and the revision counts the wipe, in one write, so
            // nothing can return to a summary of deleted messages.
            ConversationsTable.upsert(
                onUpdate = {
                    it[ConversationsTable.revision] = ConversationsTable.revision + 1L
                    it[ConversationsTable.summary] = null
                    it[ConversationsTable.summarizedThroughMessageId] = 0L
                },
            ) {
                it[ConversationsTable.userId] = scope.user.id
                it[ConversationsTable.chatId] = scope.chat.id
                it[ConversationsTable.revision] = 1L
            }
        }
    }

    /**
     * [clear] for every person's conversation in [chat] at once: their exchanges there and their recaps go,
     * and each revision counts the wipe. Answers how many messages went, and from how many people.
     */
    suspend fun clearChat(chat: ChatRef): ClearedConversations = dbTransaction {
        val inChat = ConversationMessagesTable.chatId eq chat.id

        val people =
            ConversationMessagesTable
                .select(ConversationMessagesTable.userId)
                .where { inChat }
                .withDistinct()
                .count()

        val messages = ConversationMessagesTable.deleteWhere { inChat }

        ConversationsTable.update({ ConversationsTable.chatId eq chat.id }) {
            it[ConversationsTable.revision] = ConversationsTable.revision + 1L
            it[ConversationsTable.summary] = null
            it[ConversationsTable.summarizedThroughMessageId] = 0L
        }

        ClearedConversations(messages, people)
    }

    private suspend fun hasRow(scope: ConversationScope): Boolean = dbRead {
        ConversationsTable.select(ConversationsTable.revision).where { conversationRowIs(scope) }.any()
    }

    /** The groups somebody has a conversation in. */
    suspend fun groups(): List<ChatRef> = dbRead {
        ConversationMessagesTable
            .select(ConversationMessagesTable.chatId)
            // a private chat's id is its person's own, and only a group's is negative
            .where { ConversationMessagesTable.chatId less 0L }
            .withDistinct()
            .map { ChatRef(it[ConversationMessagesTable.chatId]) }
    }

    /**
     * Empties what [tools] returned in every conversation of [chat], leaving the calls themselves. The revision
     * counts it as a clear does, so a turn that read such a result before does not store it after.
     */
    suspend fun dropToolResults(chat: ChatRef, tools: Set<String>): Int = dbTransaction {
        ConversationsTable.update({ ConversationsTable.chatId eq chat.id }) {
            it[ConversationsTable.revision] = ConversationsTable.revision + 1L
        }

        ConversationMessagesTable.update({
            (ConversationMessagesTable.chatId eq chat.id) and
                    (ConversationMessagesTable.role eq ChatRole.TOOL_RESULT.name) and
                    (ConversationMessagesTable.toolName inList tools)
        }) {
            it[content] = ERASED_RESULT
        }
    }

    private fun revisionOf(scope: ConversationScope): Long =
        ConversationsTable
            .select(ConversationsTable.revision)
            .where { conversationRowIs(scope) }
            .singleOrNull()
            ?.get(ConversationsTable.revision)
            ?: 0L

    private class StoredInteraction(val id: String, val lastMessageId: Long, val createdAt: Instant)

    private fun storedInteractions(scope: ConversationScope): List<StoredInteraction> =
        ConversationMessagesTable
            .select(ConversationMessagesTable.id, ConversationMessagesTable.interactionId, ConversationMessagesTable.createdAt)
            .where { conversationIs(scope) }
            .groupBy { it[ConversationMessagesTable.interactionId] }
            .map { (id, rows) ->
                StoredInteraction(
                    id = id,
                    lastMessageId = rows.maxOf { it[ConversationMessagesTable.id].value },
                    createdAt = rows.minOf { it[ConversationMessagesTable.createdAt] },
                )
            }
            .sortedBy { it.lastMessageId }

    private fun loadRows(scope: ConversationScope): List<StoredRow> =
        ConversationMessagesTable
            .selectAll()
            .where { conversationIs(scope) }
            .orderBy(ConversationMessagesTable.id to SortOrder.ASC)
            .map {
                StoredRow(
                    messageId = it[ConversationMessagesTable.id].value,
                    interactionId = it[ConversationMessagesTable.interactionId],
                    createdAt = it[ConversationMessagesTable.createdAt],
                    turn =
                        ChatTurn(
                            role = ChatRole.valueOf(it[ConversationMessagesTable.role]),
                            content = it[ConversationMessagesTable.content],
                            toolCallId = it[ConversationMessagesTable.toolCallId],
                            toolName = it[ConversationMessagesTable.toolName],
                            toolIsError = it[ConversationMessagesTable.toolIsError],
                        ),
                )
            }
            .toList()

    private fun loadSummary(scope: ConversationScope): StoredSummary =
        ConversationsTable
            .select(ConversationsTable.summary, ConversationsTable.summarizedThroughMessageId)
            .where { conversationRowIs(scope) }
            .singleOrNull()
            ?.let {
                StoredSummary(
                    content = it[ConversationsTable.summary],
                    throughMessageId = it[ConversationsTable.summarizedThroughMessageId],
                )
            }
            ?: StoredSummary(content = null, throughMessageId = 0L)

    companion object {
        // raw interactions kept per conversation once recapped. the model never reads them again; they are
        // the material to rebuild a recap from, and a hundred is plenty.
        const val MAX_STORED_INTERACTIONS = 100
    }
}

private fun conversationIs(scope: ConversationScope): Op<Boolean> =
    (ConversationMessagesTable.userId eq scope.user.id) and
            (ConversationMessagesTable.chatId eq scope.chat.id)

private fun conversationRowIs(scope: ConversationScope): Op<Boolean> =
    (ConversationsTable.userId eq scope.user.id) and
            (ConversationsTable.chatId eq scope.chat.id)

private data class StoredRow(
    val messageId: Long,
    val interactionId: String,
    val createdAt: Instant,
    val turn: ChatTurn,
)

private data class StoredSummary(val content: String?, val throughMessageId: Long)

private fun List<StoredRow>.toInteractions(): List<ConversationInteraction> =
    groupBy { it.interactionId }
        .values
        .mapNotNull { rows ->
            val usableRows = rows.dropWhile { it.turn.role != ChatRole.USER }
            if (usableRows.isEmpty()) return@mapNotNull null

            ConversationInteraction(
                id = usableRows.first().interactionId,
                lastMessageId = usableRows.maxOf { it.messageId },
                createdAt = usableRows.minOf { it.createdAt },
                turns = usableRows.map { it.turn },
            )
        }
        .sortedBy { it.lastMessageId }

// what stands where a tool's result quoted a log since erased
private const val ERASED_RESULT = "(erased with the group's log)"

/** What [ConversationRepository.clearChat] removed. */
data class ClearedConversations(val messages: Int, val people: Long)
