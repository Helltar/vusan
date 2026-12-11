package com.helltar.vusan.tools.journal

import com.helltar.vusan.agent.presence.OwnJournal
import com.helltar.vusan.config.testConfig
import com.helltar.vusan.infra.Db
import com.helltar.vusan.request.requestContext
import com.helltar.vusan.request.testChat
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class JournalReadToolsTest {

    private lateinit var tempDir: Path

    private var now: Instant = Instant.parse("2026-03-02T10:00:00Z")
    private val journal = OwnJournal(ZoneOffset.UTC) { now }

    private fun tools(budgetChars: Int = 4_000, private: Boolean = false) =
        JournalReadTools(journal, requestContext(chatId = -100, isPrivate = private), budgetChars, ZoneOffset.UTC) { now }

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("vusan-journal-read-test")
        runBlocking { Db.connect(testConfig(tempDir.resolve("vusan.db").toString())) }
    }

    @AfterTest
    fun tearDown() {
        runBlocking { Db.disconnect() }
        tempDir.toFile().deleteRecursively()
    }

    private suspend fun write(day: String, content: String) {
        now = Instant.parse("${day}T12:00:00Z")
        journal.write(testChat(-100), content)
    }

    // the block a turn carries stops at a week, so this is the only way back to anything older
    @Test
    fun `an entry long past the block is still read`() = runBlocking {
        write("2026-01-05", "started on the tide tables")
        now = Instant.parse("2026-03-02T10:00:00Z")

        val read = tools().readJournal()

        assertContains(read, "from 2026-01-05 to 2026-03-02: 1 entries")
        assertContains(read, "<journal>\n2026-01-05 12:00: started on the tide tables\n</journal>")
    }

    @Test
    fun `a month or a day names what to read, and a word narrows it`() = runBlocking {
        write("2026-01-05", "started on the tide tables")
        write("2026-02-10", "redrew the ferry photo as a postcard")
        write("2026-02-11", "the tide tables again, the spring ones")

        val february = tools().readJournal(from = "2026-02")
        assertFalse("started on" in february)
        assertContains(february, "2 entries")

        val oneDay = tools().readJournal(from = "2026-02-10")
        assertContains(oneDay, "1 entries")
        assertContains(oneDay, "postcard")

        val tides = tools().readJournal(contains = "TIDE")
        assertContains(tides, "2 entries")
        assertFalse("postcard" in tides)
    }

    @Test
    fun `a read too wide keeps the newest entries and says so`() = runBlocking {
        write("2026-02-10", "a".repeat(300))
        write("2026-02-11", "b".repeat(300))
        write("2026-02-12", "c".repeat(300))

        val read = tools(budgetChars = 700).readJournal()

        assertContains(read, "shown are the newest 2")
        assertFalse("aaa" in read)
        assertTrue(read.indexOf("bbb") < read.indexOf("ccc"))
    }

    @Test
    fun `nothing written, another chat's journal and a private chat all read as nothing`() = runBlocking {
        assertContains(tools().readJournal(), "empty")

        now = Instant.parse("2026-02-10T12:00:00Z")
        journal.write(testChat(-200), "another chat's thread")

        assertContains(tools().readJournal(), "empty")
        assertContains(tools(private = true).readJournal(), "No journal in a private chat")
    }
}
