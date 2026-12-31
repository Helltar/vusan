package com.helltar.vusan.conversation

import com.helltar.vusan.infra.Db
import com.helltar.vusan.request.testScope
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class ConversationRepositoryTest {

    private lateinit var tempDir: Path

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("vusan-chat-history-test")
        runBlocking { Db.connect(tempDir.resolve("vusan.db").toString()) }
    }

    @AfterTest
    fun tearDown() {
        runBlocking { Db.disconnect() }
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `an appended interaction is the newest one loaded, under the id the append returned`() = runBlocking {
        val history = ConversationRepository()
        history.appendInteraction(DM, exchange("first", "one"))
        val stored = history.appendInteraction(DM, exchange("second", "two"))

        assertEquals(stored, history.load(DM).interactions.last().id)
        assertNull(history.appendInteraction(DM, emptyList()))
    }

    @Test
    fun `append and load preserve whole interactions`() = runBlocking {
        val history = ConversationRepository()
        history.appendInteraction(DM, exchange("first", "one"))
        history.appendInteraction(DM, exchange("second", "two"))

        val snapshot = history.load(DM)

        assertEquals(2, snapshot.interactions.size)
        assertEquals(listOf("first", "one"), snapshot.interactions[0].turns.map { it.content })
        assertEquals(listOf("second", "two"), snapshot.interactions[1].turns.map { it.content })
        assertEquals(2, snapshot.stats.storedInteractions)
        assertEquals(4, snapshot.stats.storedMessages)
    }

    @Test
    fun `the same user keeps one history per chat`() = runBlocking {
        val history = ConversationRepository()
        history.appendInteraction(DM, exchange("something private", "kept between us"))
        history.appendInteraction(GROUP, exchange("hi everyone", "hello"))

        val inGroup = history.load(GROUP)

        assertEquals(1, inGroup.interactions.size)
        assertEquals(listOf("hi everyone", "hello"), inGroup.interactions.single().turns.map { it.content })
        assertFalse(
            inGroup.interactions.any { interaction -> interaction.turns.any { "private" in it.content } },
            "a private exchange must never be replayable as this user's own words in a group",
        )
        assertEquals(1, history.load(DM).stats.storedInteractions)
    }

    @Test
    fun `a recap checkpoint cannot point at a message from another chat`() = runBlocking {
        val history = ConversationRepository()
        history.appendInteraction(DM, exchange("first", "one"))
        val inDm = history.load(DM).interactions.single()

        assertFalse(
            history.storeSummary(
                scope = GROUP,
                expectedThroughMessageId = 0L,
                throughMessageId = inDm.lastMessageId,
                content = "a recap of messages this chat never had",
            ),
        )

        assertEquals(null, history.load(GROUP).summary)
    }

    @Test
    fun `summary checkpoint hides compacted interactions without deleting their raw rows`() = runBlocking {
        val history = ConversationRepository()
        history.appendInteraction(DM, exchange("first", "one"))
        history.appendInteraction(DM, exchange("second", "two"))

        val before = history.load(DM)
        val first = before.interactions.first()

        assertTrue(
            history.storeSummary(
                scope = DM,
                expectedThroughMessageId = 0L,
                throughMessageId = first.lastMessageId,
                content = "The user said first; the assistant replied one.",
            ),
        )

        val after = history.load(DM)

        assertEquals("The user said first; the assistant replied one.", after.summary)
        assertEquals(listOf("second", "two"), after.interactions.single().turns.map { it.content })
        assertEquals(2, after.stats.storedInteractions)
        assertEquals(1, after.stats.unsummarizedInteractions)
    }

    @Test
    fun `raw retention removes only complete interactions covered by the summary`() = runBlocking {
        val history = ConversationRepository()
        history.appendInteraction(DM, exchange("first", "one"))
        history.appendInteraction(DM, exchange("second", "two"))

        val before = history.load(DM)
        val first = before.interactions.first()
        history.storeSummary(DM, 0L, first.lastMessageId, "first exchange recap")

        val pruned =
            history.pruneCompacted(
                scope = DM,
                maxStoredInteractions = 1,
                rawRetentionCutoff = Instant.EPOCH,
            )

        val after = history.load(DM)
        assertEquals(1, pruned)
        assertEquals(1, after.stats.storedInteractions)
        assertEquals(listOf("second", "two"), after.interactions.single().turns.map { it.content })
    }

    @Test
    fun `retention prunes one conversation without touching the same user elsewhere`() = runBlocking {
        val history = ConversationRepository()
        history.appendInteraction(DM, exchange("first", "one"))
        history.appendInteraction(DM, exchange("second", "two"))
        history.appendInteraction(GROUP, exchange("in the group", "answered"))

        val first = history.load(DM).interactions.first()
        history.storeSummary(DM, 0L, first.lastMessageId, "first exchange recap")

        history.pruneCompacted(DM, maxStoredInteractions = 1, rawRetentionCutoff = Instant.EPOCH)

        assertEquals(1, history.load(GROUP).stats.storedInteractions)
    }

    @Test
    fun `a checkpoint moves past messages even while there is no recap`() = runBlocking {
        val history = ConversationRepository()
        history.appendInteraction(DM, exchange("first", "one"))
        history.appendInteraction(DM, exchange("second", "two"))
        val first = history.load(DM).interactions.first()

        assertTrue(history.storeSummary(DM, 0L, first.lastMessageId, content = null))

        val after = history.load(DM)
        assertNull(after.summary)
        assertEquals("second", after.interactions.single().turns.first().content)
    }

    // a turn prunes its own conversation, so what is left is the person who stopped writing.
    @Test
    fun `the retention pass reaches conversations nobody came back to`() = runBlocking {
        val history = ConversationRepository()
        history.appendInteraction(DM, exchange("first", "one"))
        history.appendInteraction(DM, exchange("second", "two"))
        history.appendInteraction(GROUP, exchange("in the group", "answered"))

        val first = history.load(DM).interactions.first()
        history.storeSummary(DM, 0L, first.lastMessageId, "first exchange recap")

        val pruned =
            history.pruneExpired(
                maxStoredInteractions = 1,
                // a row written in this same millisecond is not older than now, so the cutoff is a moment ahead
                rawRetentionCutoff = Instant.now().plusSeconds(1),
                maxConversations = 10,
            )

        assertEquals(1, pruned)
        // only what the recap covers goes; the group conversation has no recap and keeps everything
        assertEquals(listOf("second", "two"), history.load(DM).interactions.single().turns.map { it.content })
        assertEquals(1, history.load(GROUP).stats.storedInteractions)
    }

    // an expired conversation with no recap keeps its rows, so it comes up again on every pass
    @Test
    fun `the retention pass is not used up by conversations it cannot prune`() = runBlocking {
        val history = ConversationRepository()

        repeat(3) { history.appendInteraction(testScope(userId = it + 1L, chatId = it + 1L), exchange("kept", "whole")) }
        history.appendInteraction(DM, exchange("first", "one"))
        history.storeSummary(DM, 0L, history.load(DM).interactions.single().lastMessageId, "recap")

        val pruned =
            history.pruneExpired(
                maxStoredInteractions = 100,
                rawRetentionCutoff = Instant.now().plusSeconds(1),
                maxConversations = 2,
            )

        assertEquals(1, pruned)
        assertEquals(0, history.load(DM).stats.storedInteractions)
    }

    @Test
    fun `the retention pass leaves conversations inside their retention alone`() = runBlocking {
        val history = ConversationRepository()
        history.appendInteraction(DM, exchange("first", "one"))
        val first = history.load(DM).interactions.single()
        history.storeSummary(DM, 0L, first.lastMessageId, "recap")

        val pruned =
            history.pruneExpired(
                maxStoredInteractions = 100,
                rawRetentionCutoff = Instant.EPOCH,
                maxConversations = 10,
            )

        assertEquals(0, pruned)
        assertEquals(1, history.load(DM).stats.storedInteractions)
    }

    @Test
    fun `clear advances the revision of one conversation and leaves the others alone`() = runBlocking {
        val history = ConversationRepository()
        history.appendInteraction(DM, exchange("first", "one"))
        history.appendInteraction(GROUP, exchange("in the group", "answered"))
        history.appendInteraction(OTHER_USER_IN_GROUP, exchange("other", "answer"))
        val first = history.load(DM).interactions.single()
        history.storeSummary(DM, 0L, first.lastMessageId, "recap")

        assertEquals(0L, history.revision(DM))

        history.clear(DM)

        val cleared = history.load(DM)
        assertEquals(1L, history.revision(DM))
        assertTrue(cleared.interactions.isEmpty())
        assertEquals(null, cleared.summary)

        // the same person in another chat and another person in this chat stay untouched.
        assertEquals(
            listOf("in the group", "answered"),
            history.load(GROUP).interactions.single().turns.map { it.content },
        )
        assertEquals(0L, history.revision(GROUP))
        assertEquals(
            listOf("other", "answer"),
            history.load(OTHER_USER_IN_GROUP).interactions.single().turns.map { it.content },
        )

        history.clear(DM)

        assertEquals(2L, history.revision(DM))
    }

    @Test
    fun `a turn that read the history before a clear does not write it back`() = runBlocking {
        val history = ConversationRepository()
        history.appendInteraction(DM, exchange("first", "one"))
        val readAt = history.revision(DM)

        history.clear(DM)

        assertNull(history.appendInteraction(DM, exchange("second", "two"), readAtRevision = readAt))
        assertTrue(history.load(DM).interactions.isEmpty())
        assertNotNull(history.appendInteraction(DM, exchange("third", "three"), readAtRevision = history.revision(DM)))
    }

    // a first turn finds no row, and a wipe of the whole chat counts only on rows
    @Test
    fun `a turn's revision is counted by a wipe of its chat even in a conversation that never had a row`() = runBlocking {
        val history = ConversationRepository()
        val readAt = history.revisionForTurn(GROUP)

        history.clearChat(GROUP.chat)

        assertEquals(readAt + 1, history.revision(GROUP))
        assertNull(history.appendInteraction(GROUP, exchange("late", "reply"), readAtRevision = readAt))
        assertEquals(0L, history.revision(DM))
    }

    // the recap and the wipe count share a row, so storing one must not disturb the other.
    @Test
    fun `a recap stored after a clear keeps the revision`() = runBlocking {
        val history = ConversationRepository()
        history.appendInteraction(DM, exchange("first", "one"))
        history.clear(DM)
        history.appendInteraction(DM, exchange("second", "two"))
        val interaction = history.load(DM).interactions.single()

        assertTrue(history.storeSummary(DM, 0L, interaction.lastMessageId, "recap"))

        assertEquals(1L, history.revision(DM))
        assertEquals("recap", history.load(DM).summary)
    }

    @Test
    fun `the last exchange is the one in this chat, not the users latest anywhere`() = runBlocking {
        val history = ConversationRepository()
        history.appendInteraction(GROUP, exchange("in the group", "answered"))
        val groupExchangeAt = history.lastInteractionAt(GROUP)

        history.appendInteraction(DM, exchange("later, in private", "sure"))

        assertNotNull(groupExchangeAt)
        assertEquals(groupExchangeAt, history.lastInteractionAt(GROUP))
        assertEquals(null, history.lastInteractionAt(OTHER_USER_IN_GROUP))
    }

    private fun exchange(user: String, assistant: String): List<ChatTurn> =
        listOf(
            ChatTurn(ChatRole.USER, user),
            ChatTurn(ChatRole.ASSISTANT, assistant),
        )

    private companion object {
        val OTHER_USER_IN_GROUP = testScope(userId = 99, chatId = -100)

        // a telegram private chat carries the user's id, so the DM is (42, 42).
        val DM = testScope(userId = 42, chatId = 42)
        val GROUP = testScope(userId = 42, chatId = -100)
    }
}
