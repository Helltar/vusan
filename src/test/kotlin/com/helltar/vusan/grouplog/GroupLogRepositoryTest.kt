package com.helltar.vusan.grouplog

import com.helltar.vusan.presence.DiaryEntry
import com.helltar.vusan.presence.DiaryRepository
import com.helltar.vusan.infra.Db
import com.helltar.vusan.request.testChat
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class GroupLogRepositoryTest {

    private lateinit var tempDir: Path

    private val now: Instant = Instant.parse("2026-08-04T12:00:00Z")

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("vusan-chat-log-test")
        runBlocking { Db.connect(tempDir.resolve("vusan.db").toString()) }
    }

    @AfterTest
    fun tearDown() {
        runBlocking { Db.disconnect() }
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `window read returns entries oldest first`() = runBlocking {
        val repository = GroupLogRepository()

        repository.record(entry(messageId = 1, text = "first", at = now.minusSeconds(300)))
        repository.record(entry(messageId = 2, text = "second", at = now.minusSeconds(200)))
        repository.record(entry(messageId = 3, text = "third", at = now.minusSeconds(100)))

        val entries = repository.page(LogFilter(CHAT, now.minusSeconds(600), now), 10)

        assertEquals(listOf("first", "second", "third"), entries.map { it.text })
    }

    @Test
    fun `window read keeps the newest entries when the limit bites`() = runBlocking {
        val repository = GroupLogRepository()

        repeat(5) { repository.record(entry(messageId = it + 1, text = "m$it", at = now.minusSeconds(500L - it * 10))) }

        val entries = repository.page(LogFilter(CHAT, now.minusSeconds(600), now), 2)

        assertEquals(listOf("m3", "m4"), entries.map { it.text })
        assertEquals(5L, repository.count(LogFilter(CHAT, now.minusSeconds(600), now)))
    }

    @Test
    fun `a redelivered update does not duplicate its row`() = runBlocking {
        val repository = GroupLogRepository()

        repository.record(entry(messageId = 7, text = "once", at = now))
        repository.record(entry(messageId = 7, text = "once", at = now))

        assertEquals(1L, repository.count(LogFilter(CHAT, now.minusSeconds(60), now)))
    }

    @Test
    fun `a chat only the bot has written in is not an active one`() = runBlocking {
        val repository = GroupLogRepository()
        val other = testChat(-200)

        repository.record(entry(messageId = 1, text = "anyone around", at = now.minusSeconds(60)))
        repository.record(
            GroupLogEntry(chat = other, messageId = null, kind = GroupLogEntry.BOT_KIND, sentAt = now, text = "hello"),
        )

        assertEquals(listOf(CHAT), repository.activeChats(now.minusSeconds(600), now))
        assertTrue(repository.activeChats(now.minusSeconds(30), now).isEmpty())
    }

    // cyrillic letters in no language: sqlite's own `lower` and `like` fold ASCII alone
    @Test
    fun `author filter folds the case of a cyrillic display name`() = runBlocking {
        val repository = GroupLogRepository()

        repository.record(entry(1, "hers", now, username = null, name = "Жбира Фыц"))
        repository.record(entry(2, "his", now, username = null, name = "Щода"))

        val from = now.minusSeconds(60)

        assertEquals(listOf("hers"), repository.page(LogFilter(CHAT, from, now, author = "Жбира"), 10).map { it.text })
        assertEquals(listOf("hers"), repository.page(LogFilter(CHAT, from, now, author = "фыц"), 10).map { it.text })
        assertEquals(1L, repository.count(LogFilter(CHAT, from, now, author = "ЩОДА")))
    }

    @Test
    fun `author activity counts each person's messages and keeps their latest`() = runBlocking {
        val repository = GroupLogRepository()

        repository.record(entry(messageId = 1, text = "first", at = now.minusSeconds(300)))
        repository.record(entry(messageId = 2, text = "second", at = now.minusSeconds(100)))
        repository.record(
            GroupLogEntry(chat = CHAT, messageId = null, kind = GroupLogEntry.BOT_KIND, sentAt = now, text = "noted"),
        )

        val activity = repository.authorActivity(CHAT, since = now.minusSeconds(600)).single()

        assertEquals(2L, activity.messages)
        assertEquals(now.minusSeconds(100), activity.lastSeenAt)
    }

    @Test
    fun `bot rows carry no message id and never collide`() = runBlocking {
        val repository = GroupLogRepository()

        repeat(3) {
            repository.record(
                GroupLogEntry(
                    chat = CHAT,
                    messageId = null,
                    kind = GroupLogEntry.BOT_KIND,
                    sentAt = now,
                    text = "reply $it",
                ),
            )
        }

        assertEquals(3L, repository.count(LogFilter(CHAT, now.minusSeconds(60), now)))
    }

    @Test
    fun `author filter matches a username exactly and a display name by substring`() = runBlocking {
        val repository = GroupLogRepository()

        repository.record(entry(1, "hers", now, username = "Olena", name = "Olena Petrenko"))
        repository.record(entry(2, "his", now, username = "serhii", name = "Serhii Koval"))

        val from = now.minusSeconds(60)

        assertEquals(listOf("hers"), repository.page(LogFilter(CHAT, from, now, author = "@olena"), 10).map { it.text })
        assertEquals(listOf("hers"), repository.page(LogFilter(CHAT, from, now, author = "petrenko"), 10).map { it.text })
        assertEquals(listOf("his"), repository.page(LogFilter(CHAT, from, now, author = "serhii"), 10).map { it.text })
        assertTrue(repository.page(LogFilter(CHAT, from, now, author = "nobody"), 10).isEmpty())
    }

    @Test
    fun `a search matches text, media labels and forward sources whatever their case`() = runBlocking {
        val repository = GroupLogRepository()

        repository.record(entry(1, "lunch with ÉLODIE tomorrow", now.minusSeconds(40)))
        repository.record(entry(2, "nothing to see here", now.minusSeconds(30)))
        repository.record(entry(3, "see the file", now.minusSeconds(20)).copy(kind = "document", descriptor = "elodie-notes.pdf"))
        repository.record(entry(4, "a repost", now.minusSeconds(10)).copy(forwardFrom = "Élodie Daily"))

        val found = repository.page(LogFilter(CHAT, now.minusSeconds(60), now, match = fullTextQuery("élodie")), 100).map { it.messageId }

        // the accented capital is folded too, which sqlite's LIKE would not do, and so is the accent itself:
        // the file name's "elodie" is found
        assertEquals(listOf(1, 3, 4), found)
        assertEquals(listOf(3), repository.page(LogFilter(CHAT, now.minusSeconds(60), now, match = fullTextQuery("NOTES.pdf")), 100).map { it.messageId })
    }

    // cyrillic letters on purpose, in no language: the case folding under test is the script's, which sqlite's
    // LIKE leaves alone
    @Test
    fun `a search folds cyrillic case, takes a stem, and needs every word`() = runBlocking {
        val repository = GroupLogRepository()

        repository.record(entry(1, "Абвгд жзик", now.minusSeconds(40)))
        repository.record(entry(2, "абвге", now.minusSeconds(30)))
        repository.record(entry(3, "жзик", now.minusSeconds(20)))

        fun found(query: String) =
            runBlocking { repository.page(LogFilter(CHAT, now.minusSeconds(60), now, match = fullTextQuery(query)), 100).map { it.messageId } }

        assertEquals(listOf(1), found("абвгд"))
        assertEquals(listOf(1, 2), found("АБВ*"))
        assertEquals(listOf(1), found("абв* жзик"))
        assertEquals(listOf(1, 2, 3), found("абв* OR жзик"))
        assertEquals(listOf(1), found("\"абвгд жзик\""))
    }

    @Test
    fun `a search finds the words of a link and of an edit that removed them`() = runBlocking {
        val repository = GroupLogRepository()

        repository.record(entry(1, "the hotel: https://example.com/rooms?id=42", now.minusSeconds(40)))
        repository.record(entry(2, "meet at noon", now.minusSeconds(30)))
        repository.recordEdit(entry(2, "meet at one", now.minusSeconds(30)))

        fun found(query: String) =
            runBlocking { repository.page(LogFilter(CHAT, now.minusSeconds(60), now, match = fullTextQuery(query)), 100).map { it.messageId } }

        assertEquals(listOf(1), found("example.com/rooms"))
        assertEquals(listOf(2), found("noon"))
        assertEquals(listOf(2), found("one"))
    }

    @Test
    fun `a search keeps to the window and the author`() = runBlocking {
        val repository = GroupLogRepository()

        repository.record(entry(1, "old budget talk", now.minusSeconds(600)))
        repository.record(entry(2, "her budget", now.minusSeconds(30)))
        repository.record(entry(3, "his budget", now.minusSeconds(20), username = "serhii", name = "Serhii Koval"))

        val from = now.minusSeconds(60)

        assertEquals(listOf(2, 3), repository.page(LogFilter(CHAT, from, now, match = fullTextQuery("budget")), 100).map { it.messageId })
        assertEquals(listOf(3), repository.page(LogFilter(CHAT, from, now, author = "serhii", match = fullTextQuery("budget")), 100).map { it.messageId })
    }

    @Test
    fun `a value longer than its column is truncated instead of rejected`() = runBlocking {
        val repository = GroupLogRepository()

        repository.record(entry(1, "hi", now, username = "u".repeat(200), name = "n".repeat(500)))

        val stored = repository.page(LogFilter(CHAT, now.minusSeconds(60), now), 10).single()

        assertTrue(stored.senderUsername!!.length <= 64)
        assertTrue(stored.senderName!!.length <= 200)
    }

    @Test
    fun `recent drops the message that triggered the turn`() = runBlocking {
        val repository = GroupLogRepository()

        repository.record(entry(1, "earlier", now.minusSeconds(120)))
        repository.record(entry(2, "the question", now))

        val entries = repository.recent(CHAT, limit = 10, since = now.minusSeconds(600), excludeMessageId = 2)

        assertEquals(listOf("earlier"), entries.map { it.text })
    }

    // the bot's rows have no message id, and `!=` against null is null in SQL: without the null arm,
    // excluding the triggering message would drop every bot reply.
    @Test
    fun `recent keeps the bot's own messages while dropping the triggering one`() = runBlocking {
        val repository = GroupLogRepository()

        repository.record(entry(1, "earlier", now.minusSeconds(120)))
        repository.record(botEntry("that one is a keeper", now.minusSeconds(60), answering = 1))
        repository.record(entry(2, "the question", now))

        val entries = repository.recent(CHAT, limit = 10, since = now.minusSeconds(600), excludeMessageId = 2)

        assertEquals(listOf("earlier", "that one is a keeper"), entries.map { it.text })
        // the anchor tells the renderer this exchange is already in that user's history
        assertEquals(listOf(null, 1), entries.map { it.replyToMessageId })
    }

    @Test
    fun `clear removes the transcript and the diary written from it`() = runBlocking {
        val repository = GroupLogRepository()
        val diary = DiaryRepository()
        val day = LocalDate.of(2026, 8, 3)

        repository.record(entry(1, "gone", now))
        diary.store(CHAT, DiaryEntry(day, "a day worth remembering"))

        repository.clear(CHAT)

        assertEquals(0L, repository.count(LogFilter(CHAT, now.minusSeconds(600), now)))
        assertTrue(diary.between(CHAT, day, day).isEmpty())
    }

    @Test
    fun `an edit rewrites what the transcript quotes`() = runBlocking {
        val repository = GroupLogRepository()

        repository.record(entry(messageId = 1, text = "wehter in kyiv", at = now.minusSeconds(100)))

        assertTrue(repository.recordEdit(entry(messageId = 1, text = "weather in kyiv", at = now.minusSeconds(100))))

        val entries = repository.page(LogFilter(CHAT, now.minusSeconds(600), now), 10)

        assertEquals(listOf("weather in kyiv"), entries.map { it.text })
    }

    @Test
    fun `an edit keeps the text from before the first edit`() = runBlocking {
        val repository = GroupLogRepository()

        repository.record(entry(messageId = 1, text = "first take", at = now.minusSeconds(100)))
        repository.recordEdit(entry(messageId = 1, text = "second take", at = now.minusSeconds(100)))
        repository.recordEdit(entry(messageId = 1, text = "third take", at = now.minusSeconds(100)))

        val stored = repository.page(LogFilter(CHAT, now.minusSeconds(600), now), 10).single()

        assertEquals("third take", stored.text)
        assertEquals("first take", stored.originalText)
    }

    @Test
    fun `an edit that changes nothing in the text keeps no original`() = runBlocking {
        val repository = GroupLogRepository()

        repository.record(entry(messageId = 1, text = "same words", at = now.minusSeconds(100)))
        repository.recordEdit(entry(messageId = 1, text = "same words", at = now.minusSeconds(100)))

        assertEquals(null, repository.page(LogFilter(CHAT, now.minusSeconds(600), now), 10).single().originalText)
    }

    @Test
    fun `pages walk the log both ways from a cursor and the counts beyond it are exact`() = runBlocking {
        val repository = GroupLogRepository()
        val filter = LogFilter(CHAT, now.minusSeconds(600), now)

        repeat(7) { repository.record(entry(messageId = it + 1, text = "m$it", at = now.minusSeconds(500L - it * 10))) }

        val newest = repository.page(filter, 3)
        val oldest = repository.page(filter, 3, fromOldest = true)

        assertEquals(listOf("m4", "m5", "m6"), newest.map { it.text })
        assertEquals(listOf("m0", "m1", "m2"), oldest.map { it.text })

        val back = LogCursor(newest.first().logId!!, newer = false)
        val forward = LogCursor(oldest.last().logId!!, newer = true)

        assertEquals(listOf("m2", "m3"), repository.page(filter, 2, back).map { it.text })
        assertEquals(listOf("m3", "m4"), repository.page(filter, 2, forward).map { it.text })
        assertEquals(4L, repository.count(filter, back))
        assertEquals(4L, repository.count(filter, forward))
    }

    // telegram stamps whole seconds, so a burst shares one; the row number orders it.
    @Test
    fun `a cursor among messages sent in the same second neither repeats nor skips`() = runBlocking {
        val repository = GroupLogRepository()
        val filter = LogFilter(CHAT, now.minusSeconds(600), now)

        repeat(5) { repository.record(entry(messageId = it + 1, text = "m$it", at = now.minusSeconds(100))) }

        val first = repository.page(filter, 2, fromOldest = true)
        val second = repository.page(filter, 2, LogCursor(first.last().logId!!, newer = true))
        val third = repository.page(filter, 2, LogCursor(second.last().logId!!, newer = true))

        assertEquals(listOf("m0", "m1", "m2", "m3", "m4"), (first + second + third).map { it.text })
    }

    @Test
    fun `a cursor naming another chat's row reads and counts nothing`() = runBlocking {
        val repository = GroupLogRepository()
        val other = testChat(-300)

        repository.record(entry(messageId = 1, text = "ours", at = now.minusSeconds(100)))
        repository.record(entry(messageId = 1, text = "theirs", at = now.minusSeconds(50)).copy(chat = other))

        val foreign = LogCursor(repository.findMessage(other, 1)!!.logId!!, newer = false)
        val filter = LogFilter(CHAT, now.minusSeconds(600), now)

        assertTrue(repository.page(filter, 10, foreign).isEmpty())
        assertEquals(0L, repository.count(filter, foreign))
    }

    @Test
    fun `around reads a message with its neighbors whoever wrote them`() = runBlocking {
        val repository = GroupLogRepository()

        repeat(5) { repository.record(entry(messageId = it + 1, text = "m$it", at = now.minusSeconds(500L - it * 10))) }
        repository.record(entry(messageId = 9, text = "elsewhere", at = now).copy(chat = testChat(-300)))

        val anchor = repository.findMessage(CHAT, 3)!!

        assertEquals(listOf("m1", "m2", "m3"), repository.around(anchor, before = 1, after = 1).map { it.text })
        assertEquals(listOf("m0", "m1", "m2", "m3", "m4"), repository.around(anchor, before = 5, after = 5).map { it.text })
        assertEquals(null, repository.findMessage(CHAT, 9))
    }

    @Test
    fun `a topic is named by its latest opening or renaming`() = runBlocking {
        val repository = GroupLogRepository()

        repository.record(entry(10, "Trips", now.minusSeconds(300)).copy(kind = GroupLogEntry.TOPIC_CREATED_KIND, threadId = 10))
        repository.record(entry(11, "hello", now.minusSeconds(200)).copy(threadId = 10))
        repository.record(entry(12, "Summer trips", now.minusSeconds(100)).copy(kind = GroupLogEntry.TOPIC_RENAMED_KIND, threadId = 10))

        assertEquals(mapOf(10 to "Summer trips"), repository.topicNames(CHAT, setOf(10, 99)))
        assertEquals(10, repository.findMessage(CHAT, 11)?.threadId)
    }

    @Test
    fun `a file's reading is kept beside its message and found by a search`() = runBlocking {
        val repository = GroupLogRepository()

        repository.record(entry(1, "", now.minusSeconds(60)).copy(kind = "voice", text = null, descriptor = "0:14", media = """{"f":"abc"}"""))
        repository.keepReading(CHAT, 1, "the ferry leaves at seven")

        val stored = repository.findMessage(CHAT, 1)!!
        val found = repository.page(LogFilter(CHAT, now.minusSeconds(600), now, match = fullTextQuery("ferry")), 10)

        assertEquals("""{"f":"abc"}""", stored.media)
        assertEquals("the ferry leaves at seven", stored.mediaReading)
        assertEquals(listOf(1), found.map { it.messageId })
    }

    @Test
    fun `an edit that swaps the file drops what was read from the old one, and one that keeps it does not`() = runBlocking {
        val repository = GroupLogRepository()

        repository.record(entry(1, "caption", now.minusSeconds(60)).copy(kind = "photo", media = "old"))
        repository.keepReading(CHAT, 1, "a red boat")
        repository.recordEdit(entry(1, "new caption", now.minusSeconds(60)).copy(kind = "photo"))

        assertEquals("a red boat", repository.findMessage(CHAT, 1)!!.mediaReading)

        // telegram sends the file along with an edit of its caption
        repository.recordEdit(entry(1, "newer caption", now.minusSeconds(60)).copy(kind = "photo", media = "old"))
        assertEquals("a red boat", repository.findMessage(CHAT, 1)!!.mediaReading)

        repository.recordEdit(entry(1, "new caption", now.minusSeconds(60)).copy(kind = "photo", media = "new"))
        val swapped = repository.findMessage(CHAT, 1)!!

        assertEquals("new", swapped.media)
        assertEquals(null, swapped.mediaReading)
    }

    @Test
    fun `an edit of a message the log never saw is not backfilled`() = runBlocking {
        val repository = GroupLogRepository()

        assertFalse(repository.recordEdit(entry(messageId = 7, text = "never recorded", at = now)))
        assertEquals(0L, repository.count(LogFilter(CHAT, now.minusSeconds(600), now)))
    }

    @Test
    fun `an edit leaves the original send time alone`() = runBlocking {
        // sent_at decides the day; an edit must not move a message to the edit's day
        val repository = GroupLogRepository()
        val sentAt = now.minusSeconds(500)

        repository.record(entry(messageId = 1, text = "before", at = sentAt))
        repository.recordEdit(entry(messageId = 1, text = "after", at = now))

        assertEquals(1L, repository.count(LogFilter(CHAT, sentAt.minusSeconds(1), sentAt.plusSeconds(1))))
    }

    private fun entry(
        messageId: Int,
        text: String,
        at: Instant,
        username: String? = "olena",
        name: String? = "Olena Petrenko",
    ) =
        GroupLogEntry(
            chat = CHAT,
            messageId = messageId,
            kind = "text",
            sentAt = at,
            senderId = 1,
            senderUsername = username,
            senderName = name,
            text = text,
        )

    private fun botEntry(text: String, at: Instant, answering: Int? = null) =
        GroupLogEntry(
            chat = CHAT,
            // delivery does not return the sent id, so the bot's rows have none
            messageId = null,
            kind = GroupLogEntry.BOT_KIND,
            sentAt = at,
            text = text,
            replyToMessageId = answering,
        )

    private companion object {
        val CHAT = testChat(-100)
    }
}
