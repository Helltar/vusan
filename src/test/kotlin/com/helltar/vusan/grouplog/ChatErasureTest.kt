package com.helltar.vusan.grouplog

import com.helltar.vusan.conversation.ChatRole
import com.helltar.vusan.conversation.ChatTurn
import com.helltar.vusan.conversation.ConversationRepository
import com.helltar.vusan.memory.MemoryRepository
import com.helltar.vusan.memory.memoryOwner
import com.helltar.vusan.presence.DiaryEntry
import com.helltar.vusan.presence.DiaryRepository
import com.helltar.vusan.infra.Db
import com.helltar.vusan.request.ChatRef
import com.helltar.vusan.request.testChat
import com.helltar.vusan.request.testScope
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class ChatErasureTest {

    private lateinit var tempDir: Path

    private val groupLog = GroupLogRepository()
    private val diary = DiaryRepository()
    private val memory = MemoryRepository()
    private val conversation = ConversationRepository()
    private val forgotten = mutableListOf<ChatRef>()
    private val erasure = ChatErasure(groupLog, memory, conversation, logTools = setOf("readGroupLog"), forgetPolls = {}) { forgotten += it }

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("vusan-chat-erasure-test")
        runBlocking { Db.connect(tempDir.resolve("vusan.db").toString()) }
    }

    @AfterTest
    fun tearDown() {
        runBlocking { Db.disconnect() }
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `the log and diary go, what the bot keeps about the group stays`() = runBlocking {
        fill(CHAT)

        val erased = erasure.erase(CHAT, ChatErasure.Scope.LOG_AND_DIARY)

        assertEquals(ChatErasure.Erased(messages = 2, diaryEntries = 1), erased)
        assertTrue(groupLog.page(LogFilter.wholeChat(CHAT), 10).isEmpty())
        assertTrue(groupLog.page(LogFilter.wholeChat(CHAT).copy(match = fullTextQuery("ferry")), 10).isEmpty())
        assertTrue(diary.between(CHAT, DAY, DAY).isEmpty())
        assertEquals(1, memory.load(CHAT.memoryOwner).size)
        assertEquals(1, conversation.load(testScope(userId = 1, chatId = -100)).interactions.size)
        assertEquals(listOf(CHAT), forgotten)
    }

    @Test
    fun `everything also takes the group's memory and every conversation there, and leaves other chats`() = runBlocking {
        fill(CHAT)
        fill(OTHER)

        val erased = erasure.erase(CHAT, ChatErasure.Scope.EVERYTHING)

        assertEquals(ChatErasure.Erased(messages = 2, diaryEntries = 1, memories = 1, conversationMessages = 4, people = 2), erased)
        assertTrue(memory.load(CHAT.memoryOwner).isEmpty())
        assertTrue(conversation.load(testScope(userId = 1, chatId = -100)).interactions.isEmpty())
        assertEquals(2, groupLog.page(LogFilter.wholeChat(OTHER), 10).size)
        assertEquals(1, memory.load(OTHER.memoryOwner).size)
        assertEquals(1, conversation.load(testScope(userId = 1, chatId = -300)).interactions.size)
    }

    @Test
    fun `a chat with a diary but no messages left is listed too`() = runBlocking {
        fill(CHAT)
        diary.store(OTHER, DiaryEntry(DAY, "an old day"))

        val listed = erasure.recordedChats().associateBy { it.chat }

        assertEquals(2L to 1L, listed.getValue(CHAT).messages to listed.getValue(CHAT).diaryDays)
        assertEquals(0L to 1L, listed.getValue(OTHER).messages to listed.getValue(OTHER).diaryDays)
        assertEquals(null, listed.getValue(OTHER).firstAt)
    }

    // history keeps a tool's result, and this one is the log itself
    @Test
    fun `what a conversation read out of the log goes with the log, and a turn under way stores nothing it read`() = runBlocking {
        val scope = testScope(userId = 1, chatId = -100)
        val revision = conversation.revisionForTurn(scope)

        val turns =
            listOf(
                ChatTurn(ChatRole.USER, "what did I miss"),
                ChatTurn(ChatRole.TOOL_CALL, "{}", toolCallId = "a", toolName = "readGroupLog"),
                ChatTurn(ChatRole.TOOL_RESULT, "the ferry leaves at seven", toolCallId = "a", toolName = "readGroupLog"),
                ChatTurn(ChatRole.TOOL_CALL, "{}", toolCallId = "b", toolName = "readPage"),
                ChatTurn(ChatRole.TOOL_RESULT, "a page", toolCallId = "b", toolName = "readPage"),
            )

        conversation.appendInteraction(scope, turns)
        erasure.erase(CHAT, ChatErasure.Scope.LOG_AND_DIARY)

        val kept = conversation.load(scope).interactions.single().turns.filter { it.role == ChatRole.TOOL_RESULT }.map { it.content }
        assertEquals("a page", kept.last())
        assertTrue("ferry" !in kept.first(), kept.first())
        assertEquals(null, conversation.appendInteraction(scope, turns, readAtRevision = revision))
    }

    @Test
    fun `a chat whose log is gone is listed while something else is kept about it`() = runBlocking {
        fill(CHAT)
        erasure.erase(CHAT, ChatErasure.Scope.LOG_AND_DIARY)

        assertEquals(listOf(CHAT to 0L), erasure.recordedChats().map { it.chat to it.messages })

        erasure.erase(CHAT, ChatErasure.Scope.EVERYTHING)
        assertTrue(erasure.recordedChats().isEmpty())
    }

    private suspend fun fill(chat: ChatRef) {
        listOf(1 to "the ferry leaves at seven", 2 to "see you there").forEach { (id, text) ->
            groupLog.record(GroupLogEntry(chat, id, "text", AT, senderId = 1, senderUsername = "olena", text = text))
        }

        diary.store(chat, DiaryEntry(DAY, "a day of plans"))
        memory.add(chat.memoryOwner, "plans trips together")

        listOf(1L, 2L).forEach { user ->
            conversation.appendInteraction(
                testScope(userId = user, chatId = chat.id.toLong()),
                listOf(ChatTurn(ChatRole.USER, "when is the ferry"), ChatTurn(ChatRole.ASSISTANT, "at seven")),
            )
        }
    }

    private companion object {
        val CHAT = testChat(-100)
        val OTHER = testChat(-300)
        val AT: Instant = Instant.parse("2026-08-04T12:00:00Z")
        val DAY: LocalDate = LocalDate.of(2026, 8, 4)
    }
}
