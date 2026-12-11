package com.helltar.vusan.tools.journal

import com.helltar.vusan.agent.presence.OwnJournal
import com.helltar.vusan.config.testConfig
import com.helltar.vusan.infra.Db
import com.helltar.vusan.request.requestContext
import com.helltar.vusan.request.testChat
import com.helltar.vusan.tools.toolFailure
import java.nio.file.Files
import java.nio.file.Path
import java.time.ZoneOffset
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class JournalToolsTest {

    private lateinit var tempDir: Path

    private val journal = OwnJournal(ZoneOffset.UTC)
    private val tools = JournalTools(journal, requestContext(chatId = -100, isPrivate = false))

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("vusan-journal-tools-test")
        runBlocking { Db.connect(testConfig(tempDir.resolve("vusan.db").toString())) }
    }

    @AfterTest
    fun tearDown() {
        runBlocking { Db.disconnect() }
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `an entry is filed under the chat the turn runs in`() = runBlocking {
        tools.writeJournal("read about tide tables, more interesting than it sounds")

        assertEquals(listOf("read about tide tables, more interesting than it sounds"), journal.recent(testChat(-100)).map { it.content })
        assertTrue(journal.recent(testChat(-200)).isEmpty())
    }

    // a cut would drop what was written last, so the model is told and writes it again
    @Test
    fun `an entry over the limit is refused, not cut`() = runBlocking {
        val refusal = toolFailure { tools.writeJournal("a".repeat(OwnJournal.MAX_ENTRY_CHARS + 1)) }

        assertContains(refusal, "${OwnJournal.MAX_ENTRY_CHARS}")
        assertTrue(journal.recent(testChat(-100)).isEmpty())
    }
}
