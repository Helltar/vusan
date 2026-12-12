package com.helltar.vusan.agent.presence

import com.helltar.vusan.agent.AgentResult
import com.helltar.vusan.agent.grouplog.GroupLogRepository
import com.helltar.vusan.agent.grouplog.LoggedFiles
import com.helltar.vusan.config.InitiativeConfig
import com.helltar.vusan.config.QuietHours
import com.helltar.vusan.config.testConfig
import com.helltar.vusan.delivery.ChatPosting
import com.helltar.vusan.delivery.DeliveryOutcome
import com.helltar.vusan.delivery.Destination
import com.helltar.vusan.delivery.OutputDelivery
import com.helltar.vusan.delivery.TurnDelivery
import com.helltar.vusan.infra.Db
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.request.AttachedFile
import com.helltar.vusan.request.AttachedFileKind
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
        runBlocking { Db.connect(testConfig(tempDir.resolve("vusan.db").toString())) }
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
        val delivery = FakeDelivery(DeliveryOutcome.Unreachable)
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
        val delivery = FakeDelivery(DeliveryOutcome.Unreachable) {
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
    fun `an emoji outside telegram's reaction set is not sent`() = runBlocking {
        val delivery = FakeDelivery()

        lookWith(initiative(FakeMind(InitiativeDecision.React(target = 1, emoji = "🧀")), delivery))

        assertTrue(delivery.sent.isEmpty())
    }

    @Test
    fun `a sticker from the shortlist goes out under the message it answers`() = runBlocking {
        val delivery = FakeDelivery()
        val mind = FakeMind(InitiativeDecision.Sticker(id = 3, replyTo = 2))

        val ids = lookWith(initiative(mind, delivery, stickers = FakeShortlist(mapOf(3L to "file-3"))))

        assertEquals(listOf(Sent(CHAT, BotOutput.Sticker("file-3", catalogId = 3), anchor = ids[1])), delivery.sent)
        assertTrue("#3" in mind.inputs.single().stickerCatalog.orEmpty())
    }

    @Test
    fun `a sticker the shortlist does not list is not sent`() = runBlocking {
        val delivery = FakeDelivery()
        val shortlist = FakeShortlist(mapOf(3L to "file-3"))

        lookWith(initiative(FakeMind(InitiativeDecision.Sticker(id = 9)), delivery, stickers = shortlist))

        assertTrue(delivery.sent.isEmpty())
    }

    @Test
    fun `a chat without a shortlist is shown none and sends none`() = runBlocking {
        val delivery = FakeDelivery()
        val mind = FakeMind(InitiativeDecision.Sticker(id = 3))

        lookWith(initiative(mind, delivery))

        assertNull(mind.inputs.single().stickerCatalog)
        assertTrue(delivery.sent.isEmpty())
    }

    // a sticker spends the day's lines, and a spent day is not even shown the catalog
    @Test
    fun `a sticker is a line of the day, and a spent day is shown no shortlist`() = runBlocking {
        val delivery = FakeDelivery()
        val mind = FakeMind(InitiativeDecision.Sticker(id = 3))
        val initiative = initiative(mind, delivery, maxMessagesPerDay = 1, stickers = FakeShortlist(mapOf(3L to "file-3")))

        lookWith(initiative)
        lookAgain(initiative)

        assertEquals(listOf(true, false), mind.inputs.map { it.maySpeak })
        assertEquals(listOf(false, true), mind.inputs.map { it.stickerCatalog == null })
        assertEquals(1, delivery.sent.size)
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
    fun `an act is a turn of its own with the photo of its line, and a line of the day`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Act(brief = "redraw it as a postcard", target = 1))
        val acts = mutableListOf<Triple<ChatRef, OwnAct, List<String>>>()
        val initiative = initiative(mind, files = FakeFiles(), ownTurn = { chat, act -> acts += Triple(chat, act, act.files.map { it.name }); true })

        val ids = lookWith(initiative, messages = 2) { groupLog.record(photo(nextMessageId++, "media-1", now.minusSeconds(30))) }
        lookAgain(initiative)

        val (chat, act, files) = acts.single()

        assertEquals(CHAT, chat)
        assertEquals("redraw it as a postcard", act.brief)
        assertEquals(ids.first() - 1, act.anchorMessageId)
        assertEquals(listOf("media-1.jpg"), files)
        // what it made is a line of the day, so the gap between two lines holds for the next act as well
        assertEquals(listOf(true, false), mind.inputs.takeLast(2).map { it.mayAct })
        assertEquals(1, mind.inputs.last().saidToday)
    }

    @Test
    fun `an act is not open where no turn of its own can run, and one anyway decided is dropped`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Act(brief = "look it up"))
        val delivery = FakeDelivery()

        lookWith(initiative(mind, delivery))

        assertFalse(mind.inputs.last().mayAct)
        assertTrue(delivery.sent.isEmpty())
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
        val delivery = FakeDelivery(outcome = DeliveryOutcome.Unreachable)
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

    @Test
    fun `a chat gone quiet today gets a look with only an act open, and the act runs`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Act(brief = "draw the harbor at night"))
        val acts = mutableListOf<OwnAct>()
        val initiative = initiative(mind, ownTurn = { _, act -> acts += act; false })

        quietLook(initiative) { groupLog.record(person(nextMessageId++, "see you tomorrow", now.minusSeconds(3 * HOUR))) }

        val input = mind.inputs.single()

        assertEquals(9, input.quietSince?.hour)
        assertFalse(input.maySpeak)
        assertTrue(input.mayAct)
        assertEquals(0, input.ownTurnsToday)
        assertEquals("draw the harbor at night", acts.single().brief)
    }

    @Test
    fun `a quiet chat gets one turn of its own a day, while a silent quiet look comes back hours later`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Silent())
        val acting = FakeMind(InitiativeDecision.Act(brief = "read about lighthouses"))
        val silent = initiative(mind, ownTurn = { _, _ -> false })
        val busy = initiative(acting, ownTurn = { _, _ -> false })

        quietLook(silent) { groupLog.record(person(nextMessageId++, "see you tomorrow", now.minusSeconds(3 * HOUR))) }
        busy.tick()
        repeat(3) {
            now = now.plusSeconds(HOUR)
            silent.tick()
            busy.tick()
        }

        assertEquals(2, mind.inputs.size)
        assertEquals(1, acting.inputs.size)
    }

    @Test
    fun `its own line standing last keeps a quiet chat from another look until someone writes`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Act(brief = "draw the harbor at night"))
        val initiative = initiative(mind, ownTurn = { _, _ -> true })

        quietLook(initiative) {
            groupLog.record(person(nextMessageId++, "see you tomorrow", now.minusSeconds(4 * HOUR)))
            groupLog.record(bot("drew the harbor at night", now.minusSeconds(3 * HOUR)))
        }

        assertTrue(mind.inputs.isEmpty())
    }

    @Test
    fun `a line, a reaction or a sticker decided at a quiet look is not sent`() = runBlocking {
        val delivery = FakeDelivery()
        val mind = FakeMind(InitiativeDecision.Say("anyone up?"))

        quietLook(initiative(mind, delivery, ownTurn = { _, _ -> false })) {
            groupLog.record(person(nextMessageId++, "see you tomorrow", now.minusSeconds(3 * HOUR)))
        }

        assertEquals(1, mind.inputs.size)
        assertTrue(delivery.sent.isEmpty())
    }

    @Test
    fun `a chat quiet for a day, quiet only lately or without turns of its own gets no quiet look`() = runBlocking {
        val mind = FakeMind(InitiativeDecision.Silent())

        quietLook(initiative(mind, ownTurn = { _, _ -> false })) {
            groupLog.record(person(nextMessageId++, "see you tomorrow", now.minusSeconds(25 * HOUR)))
        }
        quietLook(initiative(mind)) { groupLog.record(person(nextMessageId++, "see you tomorrow", now.minusSeconds(3 * HOUR))) }
        quietLook(initiative(mind, ownTurn = { _, _ -> false })) {
            groupLog.record(person(nextMessageId++, "back in an hour", now.minusSeconds(HOUR)))
        }

        assertTrue(mind.inputs.isEmpty())
    }

    // a quiet chat is noted on the first pass like any other, and looked at once its pause has passed
    private suspend fun quietLook(initiative: Initiative, before: suspend () -> Unit) {
        before()
        initiative.tick()
        now = now.plusSeconds(LONGEST_PAUSE_SECONDS)
        initiative.tick()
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
        ownTurn: (suspend (ChatRef, OwnAct) -> Boolean)? = null,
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
            ownTurn = ownTurn,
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

        override suspend fun deliver(delivery: TurnDelivery): DeliveryOutcome = error("not an unprompted send")

        override suspend fun notify(destination: Destination, text: String): DeliveryOutcome =
            error("not an unprompted send")

        override suspend fun notifyPrivately(person: UserRef, text: String): DeliveryOutcome =
            error("not an unprompted send")

        override suspend fun deliverOwnTurn(
            destination: Destination,
            result: AgentResult,
            anchorMessageId: Int?,
        ): DeliveryOutcome = error("not a look's send")

        override suspend fun deliverUnprompted(
            destination: Destination,
            outputs: List<BotOutput>,
            anchorMessageId: Int?,
        ): DeliveryOutcome {
            sent += Sent(destination.chat, outputs.single(), anchorMessageId)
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

        override suspend fun indexBlockFor(chat: ChatRef): String? =
            stickers.keys.takeIf { it.isNotEmpty() }
                ?.joinToString("\n", "<sticker_catalog>\n", "\n</sticker_catalog>") { "#$it penguin waving" }

        override suspend fun fileIdFor(chat: ChatRef, id: Long): String? = stickers[id]
    }

    private class FakeMind(
        private val decision: InitiativeDecision? = null,
        private val failure: Throwable? = null,
    ) : InitiativeMind {

        val inputs = mutableListOf<InitiativeInput>()

        override suspend fun decide(input: InitiativeInput): InitiativeDecision? {
            inputs += input
            failure?.let { throw it }

            return decision
        }
    }

    private companion object {
        const val INTERVAL_MINUTES = 10

        // a pause is at most one and a half intervals
        const val LONGEST_PAUSE_SECONDS = INTERVAL_MINUTES * 90L + 1

        // a skipped look retries within ten minutes
        const val RETRY_SECONDS = 10 * 60L + 1

        const val HOUR = 3600L
    }
}
