package com.helltar.vusan.presence

import com.helltar.vusan.grouplog.GroupLogRepository
import com.helltar.vusan.grouplog.LoggedFiles
import com.helltar.vusan.config.InitiativeConfig
import com.helltar.vusan.config.QuietHours
import com.helltar.vusan.delivery.ChatPosting
import com.helltar.vusan.delivery.DeliveryOutcome
import com.helltar.vusan.delivery.Destination
import com.helltar.vusan.delivery.OutputDelivery
import com.helltar.vusan.delivery.TurnDelivery
import com.helltar.vusan.infra.Db
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.request.AttachedFile
import com.helltar.vusan.request.AttachedFileKind
import com.helltar.vusan.request.ChatCapabilities
import com.helltar.vusan.request.ChatProfile
import com.helltar.vusan.request.ChatProfileLookup
import com.helltar.vusan.request.ChatRef
import com.helltar.vusan.request.UserRef
import com.helltar.vusan.request.testUser
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class InitiativeTest {

    private lateinit var tempDir: Path
    private lateinit var groupLog: GroupLogRepository

    // midday, far from the default quiet hours
    private var now: Instant = Instant.parse("2026-10-04T12:00:00Z")
    private var nextMessageId = 1

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("vusan-initiative-test")
        runBlocking { Db.connect(tempDir.resolve("vusan.db").toString()) }
        groupLog = GroupLogRepository(ZoneOffset.UTC)
    }

    @AfterTest
    fun tearDown() {
        runBlocking { Db.disconnect() }
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `a chat seen for the first time is not looked at before a pause has passed`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Say("the ferry is the better plan"))
        val initiative = initiative(mind)

        chatter()
        initiative.tick()

        assertTrue(mind.inputs.isEmpty())
    }

    @Test
    fun `a line of its own is sent once the chat has been looked at`() = runBlocking {
        val delivery = FakeDelivery()
        val mind = FakeMind(InitiativeDecision.Say("the ferry is the better plan"))

        lookWith(initiative(mind, delivery))

        assertEquals(1, mind.inputs.size)
        assertEquals(listOf(Sent(CHAT, BotOutput.Text("the ferry is the better plan"), anchor = null)), delivery.sent)
    }

    @Test
    fun `initiative skips a removed chat and tries again when posting rights return`() = runBlocking {
        val posting = ChatPosting()
        val delivery = FakeDelivery(DeliveryOutcome.Unreachable())
        val mind = FakeMind(InitiativeDecision.React(target = 3, emoji = "❤"))
        val initiative = initiative(mind, delivery, chatPosting = posting)

        lookWith(initiative)
        lookAgain(initiative)
        assertEquals(1, mind.inputs.size)

        posting.update(CHAT, canPost = false)
        lookAgain(initiative)
        assertEquals(1, mind.inputs.size)

        posting.update(CHAT, canPost = true)
        lookAgain(initiative)
        assertEquals(2, mind.inputs.size)
        assertEquals(2, delivery.sent.size)
    }

    @Test
    fun `an unreachable send started before a rejoin does not suspend initiative again`() = runBlocking {
        val posting = ChatPosting()
        val delivery = FakeDelivery(DeliveryOutcome.Unreachable()) {
            posting.update(CHAT, canPost = false)
            posting.update(CHAT, canPost = true)
        }
        val mind = FakeMind(InitiativeDecision.React(target = 3, emoji = "❤"))
        val initiative = initiative(mind, delivery, chatPosting = posting)

        lookWith(initiative)
        lookAgain(initiative)

        assertEquals(2, delivery.sent.size)
    }

    @Test
    fun `text is escaped for the markup delivery reads it as`() = runBlocking {
        val delivery = FakeDelivery()

        lookWith(initiative(FakeMind(InitiativeDecision.Say("ferry > bridge & always was")), delivery))

        assertEquals(BotOutput.Text("ferry &gt; bridge &amp; always was"), delivery.sent.single().output)
    }

    @Test
    fun `a reply hangs under the message its number stood for`() = runBlocking {
        val delivery = FakeDelivery()
        val mind = FakeMind(InitiativeDecision.Say("bring the tent then", replyTo = 2))

        val ids = lookWith(initiative(mind, delivery))

        assertEquals(ids[1], delivery.sent.single().anchor)
    }

    @Test
    fun `a reply to a number the look never showed is sent on its own`() = runBlocking {
        val delivery = FakeDelivery()

        lookWith(initiative(FakeMind(InitiativeDecision.Say("bring the tent then", replyTo = 40)), delivery))

        assertNull(delivery.sent.single().anchor)
    }

    @Test
    fun `a reaction lands on the pointed message in telegram's own spelling`() = runBlocking {
        val delivery = FakeDelivery()

        // the heart arrives with a variation selector, which telegram's reaction set lacks
        val ids = lookWith(initiative(FakeMind(InitiativeDecision.React(target = 3, emoji = "❤️")), delivery))

        assertEquals(listOf(Sent(CHAT, BotOutput.Reaction(ids[2], "❤"), anchor = null)), delivery.sent)
    }

    @Test
    fun `a look is told the chat's title, description and group memory`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Silent())
        val profile = ChatProfile(title = "Harbor club", description = "boats and bridges")

        lookWith(
            initiative(
                mind,
                chatProfile = { chat -> if (chat == CHAT) profile else ChatProfile.NONE },
                groupMemory = { chat -> if (chat == CHAT) listOf("bob keeps a sailboat") else emptyList() },
            ),
        )

        val input = mind.inputs.single()
        assertEquals("Harbor club", input.chatTitle)
        assertEquals("boats and bridges", input.chatDescription)
        assertEquals(listOf("bob keeps a sailboat"), input.groupMemory)
    }

    @Test
    fun `a group that forbids reactions gets none, and none is spent`() = runBlocking {
        val delivery = FakeDelivery()
        val noReactions = ChatProfile(capabilities = ChatCapabilities(reactions = false))

        lookWith(initiative(FakeMind(InitiativeDecision.React(target = 3, emoji = "❤")), delivery, chatProfile = { noReactions }))

        assertTrue(delivery.sent.isEmpty())
    }

    // without the topic telegram puts it in General, where nobody was talking
    @Test
    fun `in a forum a line goes to the topic it is about`() = runBlocking {
        val delivery = FakeDelivery()
        val topics = listOf(11, 22, 22)

        suspend fun talkInTopics() =
            topics.forEachIndexed { index, topic -> groupLog.record(person(nextMessageId++, "plan $index", now).copy(threadId = topic)) }

        lookWith(initiative(FakeMind(InitiativeDecision.Say("the ferry is the better plan")), delivery), messages = 0, before = ::talkInTopics)
        lookWith(initiative(FakeMind(InitiativeDecision.Say("agreed", replyTo = 1)), delivery), messages = 0, before = ::talkInTopics)

        assertEquals(listOf<Int?>(22, 11), delivery.threads)
    }

    // somebody called the bot while the look was being thought over
    @Test
    fun `a look is dropped when an answer started meanwhile`() = runBlocking {
        val delivery = FakeDelivery()
        val mind = FakeMind(InitiativeDecision.Say("the ferry is the better plan"))

        lookWith(initiative(mind, delivery, isAnswering = { mind.inputs.isNotEmpty() }))

        assertEquals(1, mind.inputs.size)
        assertTrue(delivery.sent.isEmpty())
    }

    @Test
    fun `an emoji outside telegram's reaction set is not sent`() = runBlocking {
        val delivery = FakeDelivery()

        lookWith(initiative(FakeMind(InitiativeDecision.React(target = 1, emoji = "🧀")), delivery))

        assertTrue(delivery.sent.isEmpty())
    }

    @Test
    fun `a sticker from the catalog the look was shown goes out by its id, with no search`() = runBlocking {
        val delivery = FakeDelivery()
        val mind = FakeMind(InitiativeDecision.Sticker(id = 4, replyTo = 2))
        val shortlist = FakeShortlist(mapOf(3L to "file-3", 4L to "file-4"))

        val ids = lookWith(initiative(mind, delivery, stickers = shortlist))

        assertEquals(listOf(Sent(CHAT, BotOutput.Sticker("file-4", catalogId = 4), anchor = ids[1])), delivery.sent)
        assertTrue("#4" in mind.inputs.single().stickerCatalog.orEmpty())
        assertTrue(shortlist.wants.isEmpty())
        assertTrue(mind.picks.isEmpty())
    }

    @Test
    fun `an id the chat's collection does not have is not sent`() = runBlocking {
        val delivery = FakeDelivery()

        lookWith(initiative(FakeMind(InitiativeDecision.Sticker(id = 9)), delivery, stickers = FakeShortlist(mapOf(3L to "file-3"))))

        assertTrue(delivery.sent.isEmpty())
    }

    @Test
    fun `a sticker is searched for by what the look wants and goes out under the message it answers`() = runBlocking {
        val delivery = FakeDelivery()
        val mind = FakeMind(InitiativeDecision.Sticker(want = "slow clap", replyTo = 2), pick = 3)
        val shortlist = FakeShortlist(mapOf(3L to "file-3", 4L to "file-4"))

        val ids = lookWith(initiative(mind, delivery, stickers = shortlist))

        assertEquals(listOf(Sent(CHAT, BotOutput.Sticker("file-3", catalogId = 3), anchor = ids[1])), delivery.sent)
        assertEquals(listOf("slow clap"), shortlist.wants)

        val pick = mind.picks.single()
        assertEquals("slow clap", pick.want)
        assertEquals(listOf(3L, 4L), pick.candidates.map { it.id })
        assertTrue(pick.answering.orEmpty().endsWith("plan m${ids[1]}"), pick.answering)
    }

    @Test
    fun `nothing fit, or an id the pick was not offered, sends nothing and spends nothing`() = runBlocking {
        val shortlist = FakeShortlist(mapOf(3L to "file-3"))

        listOf<Long?>(null, 9).forEach { picked ->
            val delivery = FakeDelivery()
            val mind = FakeMind(InitiativeDecision.Sticker(want = "slow clap"), pick = picked)
            val initiative = initiative(mind, delivery, stickers = shortlist)

            lookWith(initiative)
            lookAgain(initiative)

            assertTrue(delivery.sent.isEmpty())
            // a sticker that never went out leaves the allowance and its gap untouched
            assertEquals(listOf(true, true), mind.inputs.map { it.maySticker })
        }
    }

    @Test
    fun `a chat without stickers has the sticker closed and sends none`() = runBlocking {
        val delivery = FakeDelivery()
        val mind = FakeMind(InitiativeDecision.Sticker(want = "slow clap"), pick = 3)

        lookWith(initiative(mind, delivery, stickers = FakeShortlist(emptyMap())))

        assertFalse(mind.inputs.single().maySticker)
        assertNull(mind.inputs.single().stickerCatalog)
        assertTrue(mind.picks.isEmpty())
        assertTrue(delivery.sent.isEmpty())
    }

    // a sticker answers a moment the way a reaction does, so a day with no lines left still has its stickers
    @Test
    fun `a sticker spends none of the day's lines`() = runBlocking {
        val delivery = FakeDelivery()
        val mind = FakeMind(InitiativeDecision.Sticker(want = "slow clap"), pick = 3)
        val initiative = initiative(mind, delivery, maxMessagesPerDay = 0, stickers = FakeShortlist(mapOf(3L to "file-3")))

        lookWith(initiative)

        assertEquals(listOf(false), mind.inputs.map { it.maySpeak })
        assertEquals(listOf(Sent(CHAT, BotOutput.Sticker("file-3", catalogId = 3), anchor = null)), delivery.sent)
    }

    @Test
    fun `stickers keep a count and a gap of their own`() = runBlocking {
        val delivery = FakeDelivery()
        val mind = FakeMind(InitiativeDecision.Sticker(want = "slow clap"), pick = 3)
        val initiative = initiative(mind, delivery, stickers = FakeShortlist(mapOf(3L to "file-3")))

        lookWith(initiative)
        lookAgain(initiative)

        repeat(3) {
            now = now.plusSeconds(45 * 60)
            lookAgain(initiative)
        }

        assertEquals(listOf(true, false, true, true, false), mind.inputs.map { it.maySticker })
        assertEquals(3, delivery.sent.size)
        assertEquals(listOf(0, 0, 0, 0, 0), mind.inputs.map { it.saidToday })
    }

    @Test
    fun `only lines people wrote since the last look carry a number`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Silent())

        lookWith(initiative(mind))

        val lines = mind.inputs.single().lines

        assertEquals(listOf(null, null, null, 1, 2, 3), lines.map { it.number })
        assertEquals(listOf(false, false, false, true, true, true), lines.map { it.fresh })
    }

    @Test
    fun `a photo without a caption is a line of its own, with a number`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Silent())

        lookWith(initiative(mind), messages = 2) { groupLog.record(photo(nextMessageId++, "media-1", now.minusSeconds(30))) }

        val fresh = mind.inputs.last().lines.filter { it.fresh }

        assertEquals(listOf("[photo]", "plan m5", "plan m6"), fresh.map { it.content })
        assertEquals(listOf(1, 2, 3), fresh.map { it.number })
    }

    @Test
    fun `the newest photos among the new lines are shown under their numbers`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Silent())

        lookWith(initiative(mind, files = FakeFiles()), messages = 0) {
            (1..4).forEach { groupLog.record(photo(nextMessageId++, "media-$it", now.minusSeconds(10L - it))) }
        }

        val photos = mind.inputs.last().photos

        assertEquals(listOf(2, 3, 4), photos.map { it.line })
        assertEquals(listOf("media-2", "media-3", "media-4"), photos.map { it.bytes.decodeToString() })
    }

    @Test
    fun `a photo that stood above the last look is not shown again`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Silent())
        val initiative = initiative(mind, files = FakeFiles())

        lookWith(initiative, messages = 2) { groupLog.record(photo(nextMessageId++, "media-1", now.minusSeconds(30))) }
        lookAgain(initiative)

        assertEquals(listOf(1, 0), mind.inputs.takeLast(2).map { it.photos.size })
    }

    @Test
    fun `a model that reads no pictures is shown none`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Silent())

        lookWith(initiative(mind, files = FakeFiles(), seesPhotos = { false }), messages = 2) {
            groupLog.record(photo(nextMessageId++, "media-1", now.minusSeconds(30)))
        }

        assertTrue(mind.inputs.last().photos.isEmpty())
    }

    @Test
    fun `a photo that cannot be fetched leaves the look to go on without it`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Silent())

        lookWith(initiative(mind, files = FakeFiles(failing = setOf("media-1"))), messages = 1) {
            groupLog.record(photo(nextMessageId++, "media-1", now.minusSeconds(30)))
            groupLog.record(photo(nextMessageId++, "media-2", now.minusSeconds(20)))
        }

        assertEquals(listOf(2), mind.inputs.last().photos.map { it.line })
    }

    @Test
    fun `what stood above its own last line is read, not new`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Silent())
        val initiative = initiative(mind)

        chatter()
        initiative.tick()
        now = now.plusSeconds(LONGEST_PAUSE_SECONDS)

        // an ordinary answer, old enough no longer to hold the look back
        groupLog.record(person(900, "the pier is closed today", now.minusSeconds(900)))
        groupLog.record(bot("the ferry still runs", now.minusSeconds(600)))
        chatter()
        initiative.tick()

        val lines = mind.inputs.single().lines

        assertEquals(listOf(null, null, null, null, null, 1, 2, 3), lines.map { it.number })
        assertEquals(listOf("the pier is closed today", "the ferry still runs"), lines.slice(3..4).map { it.content })
    }

    @Test
    fun `nothing is looked at during the quiet hours`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Silent())

        lookWith(initiative(mind, quietHours = QuietHours(from = 11, until = 14)))

        assertTrue(mind.inputs.isEmpty())
    }

    @Test
    fun `a couple of new messages are not worth a look`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Silent())

        lookWith(initiative(mind), messages = 2)

        assertTrue(mind.inputs.isEmpty())
    }

    @Test
    fun `its own recent line keeps it from talking over itself`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Silent())

        lookWith(initiative(mind)) { groupLog.record(bot("the ferry leaves at nine", now.minusSeconds(120))) }

        assertTrue(mind.inputs.isEmpty())
    }

    @Test
    fun `a turn under way in the chat keeps it from answering beside the answer`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Say("the ferry leaves at nine"))
        val delivery = FakeDelivery()

        lookWith(initiative(mind, delivery, isAnswering = { true }))

        assertTrue(mind.inputs.isEmpty())
        assertTrue(delivery.sent.isEmpty())
    }

    @Test
    fun `a spent day leaves only reactions open and drops a line anyway written`() = runBlocking {
        val delivery = FakeDelivery()
        val mind = FakeMind(InitiativeDecision.Say("the ferry is the better plan"))
        val initiative = initiative(mind, delivery, maxMessagesPerDay = 1)

        lookWith(initiative)
        lookAgain(initiative)

        assertEquals(listOf(true, false), mind.inputs.map { it.maySpeak })
        assertEquals(listOf(0, 1), mind.inputs.map { it.saidToday })
        assertEquals(1, delivery.sent.size)
    }

    @Test
    fun `a second line has to wait out the gap, while a reaction does not`() = runBlocking {
        val delivery = FakeDelivery()
        val mind = FakeMind(InitiativeDecision.Say("the ferry is the better plan"))
        val initiative = initiative(mind, delivery)

        lookWith(initiative)
        lookAgain(initiative)
        now = now.plusSeconds(90 * 60)
        lookAgain(initiative)

        assertEquals(listOf(true, false, true), mind.inputs.map { it.maySpeak })
        assertEquals(2, delivery.sent.size)
    }

    @Test
    fun `a skipped look comes back sooner than a whole pause`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Silent())
        val initiative = initiative(mind)

        lookWith(initiative, messages = 2)
        now = now.plusSeconds(RETRY_SECONDS)
        chatter(messages = 1)
        initiative.tick()

        assertEquals(1, mind.inputs.size)
    }

    @Test
    fun `a chat the allowlist does not name is never looked at`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Silent())

        lookWith(initiative(mind, isAllowed = { false }))

        assertTrue(mind.inputs.isEmpty())
    }

    @Test
    fun `a chat that turned the bot away is left alone afterward`() = runBlocking {
        val delivery = FakeDelivery(outcome = DeliveryOutcome.Unreachable())
        val mind = FakeMind(InitiativeDecision.Say("the ferry is the better plan"))
        val initiative = initiative(mind, delivery)

        lookWith(initiative)
        lookAgain(initiative)

        assertEquals(1, mind.inputs.size)
    }

    @Test
    fun `a decision that fails ends the look in silence`() = runBlocking {
        val delivery = FakeDelivery()

        lookWith(initiative(FakeMind(failure = IllegalStateException("provider is down")), delivery))

        assertTrue(delivery.sent.isEmpty())
    }

    @Test
    fun `a look is told what it wrote unasked over the last days and no longer sees`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Silent())

        groupLog.record(bot("the harbor is closed", now.minusSeconds(4 * DAY_SECONDS), unprompted = true))
        groupLog.record(bot("how is the knee, bob?", now.minusSeconds(DAY_SECONDS), unprompted = true))
        groupLog.record(bot("the ferry leaves at nine", now.minusSeconds(DAY_SECONDS)))
        groupLog.record(bot("still on the ferry?", now.minusSeconds(3600), unprompted = true))
        lookWith(initiative(mind))

        val input = mind.inputs.single()

        assertEquals(listOf("2026-10-03 12:00: how is the knee, bob?"), input.ownLines)
        assertTrue(input.lines.any { it.content == "still on the ferry?" }, input.lines.toString())
    }

    @Test
    fun `a look that may not write is not shown its older lines`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Silent())

        groupLog.record(bot("how is the knee, bob?", now.minusSeconds(DAY_SECONDS), unprompted = true))
        lookWith(initiative(mind, maxMessagesPerDay = 0))

        assertEquals(emptyList(), mind.inputs.single().ownLines)
    }

    @Test
    fun `someone who used to write here and stopped is named`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Silent())
        val fiveDaysAgo = now.minusSeconds(5 * 24 * 3600)

        repeat(20) { groupLog.record(person(5000 + it, "note $it", fiveDaysAgo.plusSeconds(it.toLong()), "Carol", 9)) }
        lookWith(initiative(mind))

        val quiet = mind.inputs.single().quietLately

        assertEquals(1, quiet.size)
        assertTrue(quiet.single().startsWith("Carol"), quiet.single())
        assertFalse(quiet.any { it.startsWith("Alice") })
    }

    @Test
    fun `a person who asked to be left alone gets no number, and the look is told`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Silent())
        val leaveAlone = LeaveAloneRepository().also { it.store(CHAT, testUser(9), now.plusSeconds(10 * 3600)) }

        lookWith(initiative(mind, leaveAlone = leaveAlone)) {
            groupLog.record(person(5001, "and the tent", now.minusSeconds(5), "Carol", 9))
        }

        val input = mind.inputs.single()
        val carol = input.lines.single { it.author == "Carol" }

        assertNull(carol.number)
        assertTrue(carol.fresh)
        assertEquals(listOf(1, 2, 3), input.lines.filter { it.author == "Alice" && it.fresh }.map { it.number })
        assertEquals(1, input.leftAlone.size)
        assertTrue(input.leftAlone.single().startsWith("Carol — asked you not to write to them"), input.leftAlone.single())
    }

    // lines from someone who asked to be left alone are no reason to look
    @Test
    fun `a chat where only a person who asked to be left alone writes is not looked at`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Silent())
        val leaveAlone = LeaveAloneRepository().also { it.store(CHAT, testUser(9), now.plusSeconds(10 * 3600)) }
        val initiative = initiative(mind, leaveAlone = leaveAlone)

        chatter()
        initiative.tick()
        now = now.plusSeconds(LONGEST_PAUSE_SECONDS)
        repeat(3) { groupLog.record(person(5000 + it, "tent $it", now.minusSeconds(3L - it), "Carol", 9)) }
        initiative.tick()

        assertTrue(mind.inputs.isEmpty())
    }

    @Test
    fun `someone who asked to be left alone is not missed out loud`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Silent())
        val leaveAlone = LeaveAloneRepository().also { it.store(CHAT, testUser(9), now.plusSeconds(10 * 3600)) }
        val fiveDaysAgo = now.minusSeconds(5 * 24 * 3600)

        repeat(20) { groupLog.record(person(5000 + it, "note $it", fiveDaysAgo.plusSeconds(it.toLong()), "Carol", 9)) }
        lookWith(initiative(mind, leaveAlone = leaveAlone))

        val input = mind.inputs.single()

        assertTrue(input.quietLately.isEmpty(), input.quietLately.toString())
        assertTrue(input.leftAlone.isEmpty(), input.leftAlone.toString())
    }

    // the first pass only notes the chat and draws its pause; the look comes the pass after
    private suspend fun lookWith(
        initiative: Initiative,
        messages: Int = 3,
        before: suspend () -> Unit = {},
    ): List<Int> {
        chatter()
        initiative.tick()

        return lookAgain(initiative, messages, before)
    }

    private suspend fun lookAgain(
        initiative: Initiative,
        messages: Int = 3,
        before: suspend () -> Unit = {},
    ): List<Int> {
        now = now.plusSeconds(LONGEST_PAUSE_SECONDS)

        before()
        val ids = chatter(messages)
        initiative.tick()

        return ids
    }

    private suspend fun chatter(messages: Int = 3): List<Int> =
        (1..messages).map { index ->
            val id = nextMessageId++

            groupLog.record(person(id, "plan m$id", now.minusSeconds((messages - index).toLong())))
            id
        }

    private fun initiative(
        mind: InitiativeMind,
        delivery: OutputDelivery = FakeDelivery(),
        maxMessagesPerDay: Int = 4,
        quietHours: QuietHours = QuietHours(from = 0, until = 0),
        isAllowed: (ChatRef) -> Boolean = { true },
        isAnswering: (ChatRef) -> Boolean = { false },
        stickers: StickerShortlist? = null,
        leaveAlone: LeaveAloneRepository? = null,
        chatPosting: ChatPosting = ChatPosting(),
        files: LoggedFiles? = null,
        seesPhotos: () -> Boolean = { true },
        chatProfile: ChatProfileLookup? = null,
        groupMemory: (suspend (ChatRef) -> List<String>)? = null,
    ) =
        Initiative(
            mind = mind,
            groupLog = groupLog,
            delivery = delivery,
            config = InitiativeConfig(INTERVAL_MINUTES, maxMessagesPerDay, quietHours),
            isAllowed = isAllowed,
            isAnswering = isAnswering,
            stickers = stickers,
            leaveAlone = leaveAlone,
            files = files,
            seesPhotos = seesPhotos,
            chatProfile = chatProfile,
            groupMemory = groupMemory,
            clock = { now },
            random = Random(1),
            chatPosting = chatPosting,
        )

    private data class Sent(val chat: ChatRef, val output: BotOutput, val anchor: Int?)

    private class FakeDelivery(
        private val outcome: DeliveryOutcome = DeliveryOutcome.Handled,
        private val onSend: () -> Unit = {},
    ) : OutputDelivery {

        val sent = mutableListOf<Sent>()
        val threads = mutableListOf<Int?>()

        override suspend fun deliver(delivery: TurnDelivery): DeliveryOutcome = error("not an unprompted send")

        override suspend fun notify(destination: Destination, text: String): DeliveryOutcome =
            error("not an unprompted send")

        override suspend fun notifyPrivately(person: UserRef, text: String): DeliveryOutcome =
            error("not an unprompted send")

        override suspend fun deliverUnprompted(
            destination: Destination,
            outputs: List<BotOutput>,
            anchorMessageId: Int?,
        ): DeliveryOutcome {
            sent += Sent(destination.chat, outputs.single(), anchorMessageId)
            threads += destination.threadId
            onSend()

            return outcome
        }
    }

    // a logged photo whose bytes are its own reference, so a test reads which one the look was shown
    private class FakeFiles(private val failing: Set<String> = emptySet()) : LoggedFiles {

        override fun fileOf(media: String, caption: String?, keepReading: suspend (String) -> Unit): AttachedFile =
            AttachedFile(
                name = "$media.jpg",
                fileSizeBytes = media.length.toLong(),
                mimeType = "image/jpeg",
                kind = AttachedFileKind.IMAGE,
                loadBytes = { check(media !in failing) { "the file is gone" }; media.encodeToByteArray() },
            )
    }

    private class FakeShortlist(private val stickers: Map<Long, String>) : StickerShortlist {

        val wants = mutableListOf<String>()

        override suspend fun hasStickers(chat: ChatRef): Boolean = stickers.isNotEmpty()

        override suspend fun indexBlockFor(chat: ChatRef): String? =
            stickers.keys.takeIf { it.isNotEmpty() }
                ?.joinToString("\n", "<sticker_catalog>\n", "\n</sticker_catalog>") { "#$it penguin waving" }

        override suspend fun candidatesFor(chat: ChatRef, want: String, limit: Int): List<StickerCandidate> {
            wants += want

            return stickers.keys.map { StickerCandidate(it, "#$it penguin clapping slowly") }
        }

        override suspend fun fileIdFor(chat: ChatRef, id: Long): String? = stickers[id]
    }

    private class FakeMind(
        private val decision: InitiativeDecision? = null,
        private val failure: Throwable? = null,
        private val pick: Long? = null,
    ) : InitiativeMind {

        val inputs = mutableListOf<InitiativeInput>()
        val picks = mutableListOf<StickerPick>()

        override suspend fun decide(input: InitiativeInput): InitiativeDecision? {
            inputs += input
            failure?.let { throw it }

            return decision
        }

        override suspend fun pickSticker(pick: StickerPick): Long? {
            picks += pick

            return this.pick
        }
    }

    private companion object {
        const val INTERVAL_MINUTES = 10

        // a pause is at most one and a half intervals
        const val LONGEST_PAUSE_SECONDS = INTERVAL_MINUTES * 90L + 1
        const val DAY_SECONDS = 24 * 3600L

        // a skipped look retries within ten minutes
        const val RETRY_SECONDS = 10 * 60L + 1
    }
}
