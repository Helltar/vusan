package com.helltar.vusan.infra

import com.helltar.vusan.conversation.ChatRole
import com.helltar.vusan.conversation.ChatTurn
import com.helltar.vusan.conversation.ConversationRepository
import com.helltar.vusan.grouplog.GroupLogEntry
import com.helltar.vusan.infra.tables.ChatDiaryTable
import com.helltar.vusan.infra.tables.GroupLogTable
import com.helltar.vusan.memory.MemoryRepository
import com.helltar.vusan.memory.memoryOwner
import com.helltar.vusan.request.ChatRef
import com.helltar.vusan.request.Language
import com.helltar.vusan.request.testScope
import com.helltar.vusan.request.testUser
import com.helltar.vusan.tasks.NewScheduledTask
import com.helltar.vusan.tasks.Recurrence
import com.helltar.vusan.tasks.TasksRepository
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll

class GroupUpgradeTest {

    private val old = ChatRef(-500)
    private val new = ChatRef(-1_000_000_000_500)

    private lateinit var tempDir: Path

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("vusan-group-upgrade-test")
        runBlocking { Db.connect(tempDir.resolve("vusan.db").toString()) }
    }

    @AfterTest
    fun tearDown() {
        runBlocking { Db.disconnect() }
        tempDir.toFile().deleteRecursively()
    }

    // the supergroup counts its messages from one, so an answer to the old id would land under a stranger's words
    @Test
    fun `tasks go on under the new id without the message they came from`() = runBlocking {
        val tasks = TasksRepository()
        val id = tasks.create(task(old))
        val elsewhere = tasks.create(task(ChatRef(-600)))

        assertEquals(1, GroupUpgrade.move(old.id, new.id).tasks)

        val moved = assertNotNull(tasks.findForUser(testUser(100), id, new))
        assertNull(moved.creatorMessageId)
        assertEquals(7, tasks.findForUser(testUser(100), elsewhere, ChatRef(-600))?.creatorMessageId)
    }

    @Test
    fun `conversations and memory follow, and one begun under the new id stands`() = runBlocking {
        val conversation = ConversationRepository()
        val memory = MemoryRepository()
        suspend fun says(userId: Long, chat: ChatRef, text: String) {
            val scope = testScope(userId, chat.id)
            conversation.revisionForTurn(scope)
            conversation.appendInteraction(scope, listOf(ChatTurn(ChatRole.USER, text)))
        }
        suspend fun heard(userId: Long, chat: ChatRef) =
            conversation.load(testScope(userId, chat.id)).interactions.flatMap { it.turns }.map { it.content }

        says(100, old, "before")
        says(101, old, "before")
        says(101, new, "after")
        memory.add(old.memoryOwner, "the club meets on Fridays")
        memory.add(testUser(100).memoryOwner, "likes tea")

        GroupUpgrade.move(old.id, new.id)

        assertEquals(listOf("before"), heard(100, new))
        assertEquals(listOf("after"), heard(101, new))
        assertEquals(listOf("before"), heard(101, old))
        assertEquals(listOf("the club meets on Fridays"), memory.load(new.memoryOwner).map { it.content })
        assertEquals(1, memory.load(testUser(100).memoryOwner).size)
    }

    @Test
    fun `the whole log moves, its message ids left behind, and the search still finds it`() = runBlocking {
        Db.dbTransaction {
            repeat(1_100) { n -> line(old, n + 1, "line $n") }
            line(new, 1, "first under the new id")
        }

        assertEquals(1_100, GroupUpgrade.move(old.id, new.id).logLines)
        assertEquals(0, GroupUpgrade.move(old.id, new.id).logLines, "a second notice of the same change finds nothing left")

        val rows = Db.dbRead { GroupLogTable.selectAll().where { GroupLogTable.chatId eq new.id }.toList() }
        assertEquals(1_101, rows.size)
        assertEquals(listOf(1), rows.mapNotNull { it[GroupLogTable.messageId] })
        assertTrue(rows.all { it[GroupLogTable.replyToMessageId] == null })

        val found = Db.dbRead { exec("SELECT count(*) FROM group_log_fts WHERE group_log_fts MATCH '1099'") { it.next(); it.getInt(1) } }
        assertEquals(1, found)
    }

    @Test
    fun `a day both ids have an entry for keeps the new one`() = runBlocking {
        fun entry(chat: ChatRef, day: String, content: String) =
            ChatDiaryTable.insert {
                it[chatId] = chat.id
                it[ChatDiaryTable.day] = day
                it[ChatDiaryTable.content] = content
            }

        Db.dbTransaction {
            entry(old, "2026-12-30", "quiet")
            entry(old, "2026-12-31", "old half")
            entry(new, "2026-12-31", "new half")
        }

        GroupUpgrade.move(old.id, new.id)

        val days = Db.dbRead {
            ChatDiaryTable.selectAll().where { ChatDiaryTable.chatId eq new.id }.associate { it[ChatDiaryTable.day] to it[ChatDiaryTable.content] }
        }
        assertEquals(mapOf("2026-12-30" to "quiet", "2026-12-31" to "new half"), days)
    }

    private fun line(chat: ChatRef, id: Int, text: String) {
        GroupLogTable.insert {
            it[chatId] = chat.id
            it[messageId] = id
            it[kind] = GroupLogEntry.BOT_KIND
            it[GroupLogTable.text] = text
            it[replyToMessageId] = (id - 1).takeIf { previous -> previous > 0 }
            it[sentAt] = Instant.parse("2026-12-30T10:00:00Z")
        }
    }

    private fun task(chat: ChatRef) =
        NewScheduledTask(
            scope = testScope(userId = 100, chatId = chat.id),
            prompt = "post the digest",
            title = "digest",
            recurrence = Recurrence.Once,
            timezone = ZoneId.of("UTC"),
            nextFireAt = Instant.parse("2027-01-02T08:00:00Z"),
            creatorMessageId = 7,
            creatorThreadId = null,
            creatorUsername = null,
            creatorDisplayName = null,
            chatIsPrivate = false,
            language = Language.ENGLISH,
        )
}
