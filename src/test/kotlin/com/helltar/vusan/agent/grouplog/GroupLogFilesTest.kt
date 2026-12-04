package com.helltar.vusan.agent.grouplog

import com.helltar.vusan.config.testConfig
import com.helltar.vusan.infra.Db
import com.helltar.vusan.request.AttachedFile
import com.helltar.vusan.request.AttachedFileKind
import com.helltar.vusan.request.testChat
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking

class GroupLogFilesTest {

    private lateinit var tempDir: Path
    private val repository = GroupLogRepository()

    // a file by the name its record holds, so a test can tell which record was read back
    private val files =
        LoggedFiles { media, caption, keepReading ->
            AttachedFile(
                name = media,
                fileSizeBytes = 1,
                mimeType = "audio/ogg",
                kind = AttachedFileKind.OTHER,
                caption = caption,
                keepReading = keepReading,
                loadBytes = { byteArrayOf(1) },
            )
        }

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("vusan-group-log-files-test")
        runBlocking { Db.connect(testConfig(tempDir.resolve("vusan.db").toString())) }
    }

    @AfterTest
    fun tearDown() {
        runBlocking { Db.disconnect() }
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `a logged file opens with its caption, and what is read from it lands on its message`() = runBlocking {
        record("7", kind = "voice", media = "voice-7.ogg", text = "listen to this")

        val file = GroupLogFiles(repository, files).file(CHAT, "7")
        file.keepReading!!("the ferry leaves at seven")

        assertEquals("voice-7.ogg", file.name)
        assertEquals("listen to this", file.caption)
        assertEquals("the ferry leaves at seven", repository.findMessage(CHAT, "7")?.mediaReading)
    }

    @Test
    fun `a message the log does not have, one without a file, and one whose file was not kept are told apart`() = runBlocking {
        record("1", kind = "text", media = null, text = "just words")
        record("2", kind = "photo", media = null, text = null)

        val opener = GroupLogFiles(repository, files)

        assertContains(assertFailsWith<IllegalArgumentException> { opener.file(CHAT, "404") }.message.orEmpty(), "not in this group's log")
        assertContains(assertFailsWith<IllegalArgumentException> { opener.file(CHAT, "1") }.message.orEmpty(), "carries no file")
        assertContains(assertFailsWith<IllegalArgumentException> { opener.file(CHAT, "2") }.message.orEmpty(), "was not kept")
    }

    @Test
    fun `another chat's message is not opened`() = runBlocking {
        record("7", kind = "voice", media = "voice-7.ogg", text = null)

        assertFailsWith<IllegalArgumentException> { GroupLogFiles(repository, files).file(testChat(-300), "7") }
        Unit
    }

    private suspend fun record(messageId: String, kind: String, media: String?, text: String?) {
        repository.record(
            GroupLogEntry(
                chat = CHAT,
                messageId = messageId,
                kind = kind,
                sentAt = Instant.parse("2026-08-04T12:00:00Z"),
                senderId = "1",
                senderUsername = "olena",
                text = text,
                media = media,
            ),
        )
    }

    private companion object {
        val CHAT = testChat(-100)
    }
}
