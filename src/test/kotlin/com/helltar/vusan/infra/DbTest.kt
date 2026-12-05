package com.helltar.vusan.infra

import com.helltar.vusan.agent.grouplog.GroupLogEntry
import com.helltar.vusan.agent.grouplog.GroupLogRepository
import com.helltar.vusan.agent.grouplog.LogFilter
import com.helltar.vusan.config.testConfig
import com.helltar.vusan.request.testChat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DbTest {

    private lateinit var tempDir: Path

    private val chat = testChat(-100)
    private val now: Instant = Instant.parse("2026-08-04T12:00:00Z")
    private val everything = LogFilter(chat, now.minusSeconds(86_400), now.plusSeconds(86_400))

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("vusan-db-test")
        runBlocking { Db.connect(testConfig(tempDir.resolve("vusan.db").toString())) }
    }

    @AfterTest
    fun tearDown() {
        runBlocking { Db.disconnect() }
        tempDir.toFile().deleteRecursively()
    }

    // what a messenger hands over after an outage: every held message at once, each one a write.
    @Test
    fun `a burst of writers all land`() = runBlocking {
        val repository = GroupLogRepository()

        coroutineScope {
            (1..BURST).map { n ->
                async(Dispatchers.IO) { repository.record(entry(messageId = "$n", text = "message $n")) }
            }.awaitAll()
        }

        assertEquals(BURST.toLong(), repository.count(everything))
    }

    @Test
    fun `a read does not wait for a write in progress`() = runBlocking {
        val repository = GroupLogRepository()
        repository.record(entry(messageId = "1", text = "before"))

        val writing = CountDownLatch(1)
        val readDone = CountDownLatch(1)

        val write =
            launch(Dispatchers.IO) {
                Db.dbTransaction {
                    exec("UPDATE group_log SET text = 'during' WHERE message_id = '1'")
                    writing.countDown()
                    check(readDone.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "the read never finished" }
                }
            }

        assertTrue(writing.await(WAIT_SECONDS, TimeUnit.SECONDS))
        val seen = repository.page(everything, 10).map { it.text }
        readDone.countDown()
        write.join()

        assertEquals(listOf("before"), seen)
        assertEquals(listOf("during"), repository.page(everything, 10).map { it.text })
    }

    @Test
    fun `a write sent as a read fails`() = runBlocking {
        val repository = GroupLogRepository()
        repository.record(entry(messageId = "1", text = "kept"))

        assertFailsWith<ExposedSQLException> { Db.dbRead { exec("DELETE FROM group_log") } }

        assertEquals(1L, repository.count(everything))
    }

    @Test
    fun `connections open with the pragmas the file relies on`() = runBlocking {
        val written = Db.dbTransaction { pragmas() }
        val read = Db.dbRead { pragmas() }

        val shared =
            mapOf(
                "journal_mode" to "wal",
                "synchronous" to "1",
                "secure_delete" to "1",
                "busy_timeout" to "5000",
            )

        assertEquals(shared + ("query_only" to "0"), written)
        assertEquals(shared + ("query_only" to "1"), read)
    }

    private fun JdbcTransaction.pragmas(): Map<String, String> =
        listOf("journal_mode", "synchronous", "secure_delete", "busy_timeout", "query_only").associateWith { name ->
            checkNotNull(exec("PRAGMA $name") { rows -> rows.takeIf { it.next() }?.getString(1) })
        }

    private fun entry(messageId: String, text: String) =
        GroupLogEntry(
            chat = chat,
            messageId = messageId,
            kind = "text",
            sentAt = now,
            senderId = "7",
            senderName = "Alice",
            text = text,
        )

    private companion object {
        const val BURST = 300
        const val WAIT_SECONDS = 10L
    }
}
