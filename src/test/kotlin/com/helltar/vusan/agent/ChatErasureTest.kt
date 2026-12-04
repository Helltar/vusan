package com.helltar.vusan.agent

import com.helltar.vusan.agent.conversation.ChatRole
import com.helltar.vusan.agent.conversation.ChatTurn
import com.helltar.vusan.agent.conversation.ConversationRepository
import com.helltar.vusan.agent.grouplog.GroupLogEntry
import com.helltar.vusan.agent.grouplog.GroupLogRepository
import com.helltar.vusan.agent.grouplog.LogFilter
import com.helltar.vusan.agent.grouplog.fullTextQuery
import com.helltar.vusan.agent.memory.MemoryRepository
import com.helltar.vusan.agent.memory.memoryOwner
import com.helltar.vusan.agent.presence.DiaryEntry
import com.helltar.vusan.agent.presence.DiaryRepository
import com.helltar.vusan.config.testConfig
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
    private val erasure = ChatErasure(groupLog, memory, conversation) { forgotten += it }

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("vusan-chat-erasure-test")
        runBlocking { Db.connect(testConfig(tempDir.resolve("vusan.db").toString())) }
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

    private suspend fun fill(chat: ChatRef) {
        listOf("1" to "the ferry leaves at seven", "2" to "see you there").forEach { (id, text) ->
            groupLog.record(GroupLogEntry(chat, id, "text", AT, senderId = "1", senderUsername = "olena", text = text))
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
