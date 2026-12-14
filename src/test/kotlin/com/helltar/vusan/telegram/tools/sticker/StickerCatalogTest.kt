package com.helltar.vusan.telegram.tools.sticker

import com.helltar.vusan.config.testConfig
import com.helltar.vusan.infra.Db
import com.helltar.vusan.infra.tables.TelegramChatStickerSetsTable
import com.helltar.vusan.infra.tables.TelegramStickerSetsTable
import com.helltar.vusan.infra.tables.TelegramStickersTable
import com.helltar.vusan.llm.FakeLlmClient
import com.helltar.vusan.llm.RequestOptions
import com.helltar.vusan.llm.TEST_MODEL
import com.helltar.vusan.outbox.BotOutbox
import com.helltar.vusan.request.AccessPolicy
import com.helltar.vusan.request.requestContext
import com.helltar.vusan.request.testChat
import com.helltar.vusan.tools.toolFailure
import com.helltar.vusan.tools.vision.ImageVisionClient
import java.io.ByteArrayInputStream
import java.io.Serializable
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.CompletableFuture
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.telegram.telegrambots.meta.api.methods.GetFile
import org.telegram.telegrambots.meta.api.methods.stickers.GetStickerSet
import org.telegram.telegrambots.meta.api.objects.ApiResponse
import org.telegram.telegrambots.meta.api.objects.File
import org.telegram.telegrambots.meta.api.objects.photo.PhotoSize
import org.telegram.telegrambots.meta.api.objects.stickers.Sticker
import org.telegram.telegrambots.meta.api.objects.stickers.StickerSet
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException
import org.telegram.telegrambots.meta.generics.TelegramClient

private const val CHAT = -100L
private const val OTHER_CHAT = -200L
private const val THIRD_CHAT = -300L
private const val SET_NAME = "vusan_test_set"

// mirrors MIN_USES_BEFORE_LEARNING in the catalog
private const val MIN_USES_IN_TEST = 2

class StickerCatalogTest {

    private lateinit var tempDir: Path

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("vusan-sticker-catalog-test")
        runBlocking { Db.connect(testConfig(tempDir.resolve("vusan.db").toString(), AccessPolicy(allowed = setOf(1L)))) }
    }

    @AfterTest
    fun tearDown() {
        runBlocking { Db.disconnect() }
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `a set the chat comes back to is pulled in whole and its stickers reach the index`() = runBlocking {
        val client = FakeStickerClient(setOf = listOf(sticker("a"), sticker("b")))
        val catalog = catalog(client, visionAnswer = "cat shrugging, unbothered")

        catalog.learn(sticker("a"))
        awaitDescriptionPass(catalog)

        val index = assertNotNull(catalog.indexBlockFor(testChat(CHAT)))
        assertTrue(index.startsWith("<sticker_catalog>"), index)
        assertContains(index, "cat shrugging, unbothered")
        assertContains(index, "😂")
        assertEquals(2, index.lines().count { it.startsWith("#") })
    }

    @Test
    fun `a sticker vision refuses stays out of the index and out of the retry queue`() = runBlocking {
        val client = FakeStickerClient(setOf = listOf(sticker("a")))
        val catalog = catalog(client, visionAnswer = "I'm sorry, I can't help with that.")

        catalog.learn(sticker("a"))
        awaitDescriptionPass(catalog)

        assertNull(catalog.indexBlockFor(testChat(CHAT)))

        val row = assertNotNull(storedStickers().singleOrNull())
        assertNull(row.description)

        // a refusal is final: the row leaves the queue instead of being asked about forever
        assertTrue(row.describeAttempts > 0, "refused sticker was left pending")
    }

    @Test
    fun `the index shows a chat only the sets its own people use`() = runBlocking {
        val client = FakeStickerClient(setOf = listOf(sticker("a")))
        val catalog = catalog(client, visionAnswer = "dog wagging tail")

        catalog.learn(sticker("a"))
        awaitDescriptionPass(catalog)

        assertNotNull(catalog.indexBlockFor(testChat(CHAT)))
        assertNull(catalog.indexBlockFor(testChat(OTHER_CHAT)))
    }

    @Test
    fun `custom emoji stickers are never learned`() = runBlocking {
        val client = FakeStickerClient(setOf = listOf(sticker("a")))
        val catalog = catalog(client, visionAnswer = "irrelevant")

        catalog.observe(CHAT, sticker("a", type = "custom_emoji"))

        assertTrue(storedStickers().isEmpty())
        assertNull(catalog.indexBlockFor(testChat(CHAT)))
    }

    @Test
    fun `a deleted sticker set is dropped from the catalog`() = runBlocking {
        val client = FakeStickerClient(setOf = listOf(sticker("a"), sticker("b")))
        val catalog = catalog(client, visionAnswer = "penguin waving")

        catalog.learn(sticker("a"))
        awaitDescriptionPass(catalog)
        assertNotNull(catalog.indexBlockFor(testChat(CHAT)))

        client.setGone = true
        backdateSetRefresh()
        awaitWorker(catalog) { storedStickers().isEmpty() }

        assertNull(catalog.indexBlockFor(testChat(CHAT)))
    }

    @Test
    fun `a sticker removed from its set stops being offered`() = runBlocking {
        val client = FakeStickerClient(setOf = listOf(sticker("a"), sticker("b")))
        val catalog = catalog(client, visionAnswer = "penguin waving")

        catalog.learn(sticker("a"))
        awaitDescriptionPass(catalog)
        assertEquals(2, storedStickers().size)

        client.setOf = listOf(sticker("a"))
        backdateSetRefresh()
        awaitWorker(catalog) { storedStickers().size == 1 }

        // the survivor keeps the description already paid for
        val index = assertNotNull(catalog.indexBlockFor(testChat(CHAT)))
        assertEquals(1, index.lines().count { it.startsWith("#") })
        assertContains(index, "penguin waving")
    }

    @Test
    fun `a set that cannot be reached right now is left alone`() = runBlocking {
        val client = FakeStickerClient(setOf = listOf(sticker("a")))
        val catalog = catalog(client, visionAnswer = "penguin waving")

        catalog.learn(sticker("a"))
        awaitDescriptionPass(catalog)

        client.failSet = true
        backdateSetRefresh()
        awaitWorker(catalog) { setRefreshedAt().isAfter(Instant.now().minusSeconds(3_600)) }

        assertEquals(1, storedStickers().size)
        assertContains(assertNotNull(catalog.indexBlockFor(testChat(CHAT))), "penguin waving")
    }

    @Test
    fun `the index draws from every set the chat uses, not only the front of the list`() = runBlocking {
        val packs = listOf("pack_one", "pack_two", "pack_three")
        val client = FakeStickerClient(setOf = emptyList())
        val catalog = catalog(client, visionAnswer = "unused")

        packs.forEach { pack ->
            client.setOf = (1..20).map { sticker("$pack-$it", set = pack) }
            catalog.learn(sticker("$pack-1", set = pack))
        }

        describeStored { "penguin waving" }

        val shown = shownIds(assertNotNull(catalog.indexBlockFor(testChat(CHAT))))

        assertEquals(24, shown.size)
        assertEquals(packs.toSet(), shown.map { setNameOf(it) }.toSet())
    }

    // the block rides in the user turn, outside the cached prefix, so a fresh draw per turn is free
    @Test
    fun `the index is drawn afresh, so two turns see different stickers`() = runBlocking {
        val stickers = (1..60).map { sticker("a$it") }
        val client = FakeStickerClient(setOf = stickers)
        val catalog = catalog(client, visionAnswer = "unused")

        catalog.learn(stickers.first())
        describeStored { "penguin waving" }

        val first = shownIds(assertNotNull(catalog.indexBlockFor(testChat(CHAT))))
        val second = shownIds(assertNotNull(catalog.indexBlockFor(testChat(CHAT))))

        assertEquals(24, first.size)
        assertTrue(first.toSet() != second.toSet(), "two draws: $first / $second")
    }

    @Test
    fun `what the chat just used is in the index, what the bot sent lately is not`() = runBlocking {
        val stickers = (1..60).map { sticker("a$it") }
        val client = FakeStickerClient(setOf = stickers)
        val catalog = catalog(client, visionAnswer = "unused")

        catalog.learn(stickers.first())
        catalog.observe(CHAT, stickers.last())
        describeStored { "penguin waving" }

        val justUsed = stickerId(stickers.last().fileUniqueId)
        assertTrue(justUsed in shownIds(assertNotNull(catalog.indexBlockFor(testChat(CHAT)))))

        catalog.recordSent(CHAT, justUsed)
        val afterSending = shownIds(assertNotNull(catalog.indexBlockFor(testChat(CHAT))))

        assertEquals(24, afterSending.size)
        assertTrue(justUsed !in afterSending)
    }

    @Test
    fun `a set the chat reaches for often is drawn more than one it barely uses`() = runBlocking {
        val client = FakeStickerClient(setOf = emptyList())
        val catalog = catalog(client, visionAnswer = "unused")

        listOf("popular", "rare").forEach { pack ->
            client.setOf = (1..60).map { sticker("$pack-$it", set = pack) }
            catalog.learn(sticker("$pack-1", set = pack))
        }

        describeStored { "penguin waving" }
        Db.dbTransaction {
            TelegramChatStickerSetsTable.update({ TelegramChatStickerSetsTable.setName eq "popular" }) { it[seenCount] = 50 }
            TelegramChatStickerSetsTable.update({ TelegramChatStickerSetsTable.setName eq "rare" }) { it[seenCount] = 1 }
        }

        val drawn = (1..10).flatMap { shownIds(assertNotNull(catalog.indexBlockFor(testChat(CHAT)))) }.map { setNameOf(it) }

        assertTrue(drawn.count { it == "popular" } > drawn.count { it == "rare" } * 3, drawn.groupingBy { it }.eachCount().toString())
    }

    @Test
    fun `sticker search reaches past the short index and stays scoped to the chat`() = runBlocking {
        val stickers = (1..60).map { sticker("a$it") }
        val client = FakeStickerClient(setOf = stickers)
        val catalog = catalog(client, visionAnswer = "unused")

        catalog.learn(stickers.first())
        describeStored { "penguin waving" }

        // what this draw left out is what search must reach
        val shown = shownIds(assertNotNull(catalog.indexBlockFor(testChat(CHAT))))
        val hidden = stickers.first { stickerId(it.fileUniqueId) !in shown }
        val hiddenId = stickerId(hidden.fileUniqueId)
        describeStored { uniqueId -> if (uniqueId == hidden.fileUniqueId) "sleepy fox refusing to wake up" else "penguin waving" }

        val tools = StickerTools(catalog, requestContext(chatId = CHAT), BotOutbox())
        val result = tools.searchStickers("sleepy fox")

        assertContains(result, "#$hiddenId")
        assertContains(result, "sleepy fox refusing to wake up")

        val otherChatTools = StickerTools(catalog, requestContext(chatId = OTHER_CHAT), BotOutbox())
        assertContains(otherChatTools.searchStickers("sleepy fox"), "No stickers matched")
    }

    @Test
    fun `a look's candidates put what the search finds first, then fill up from the draw`() = runBlocking {
        val stickers = (1..60).map { sticker("a$it") }
        val catalog = catalog(FakeStickerClient(setOf = stickers), visionAnswer = "unused")

        catalog.learn(stickers.first())
        val fox = stickers[41].fileUniqueId
        describeStored { uniqueId -> if (uniqueId == fox) "fox yawning | for: good night" else "penguin waving" }

        val candidates = catalog.candidatesFor(testChat(CHAT), "good night", 10)

        assertEquals(stickerId(fox), candidates.first().id)
        assertContains(candidates.first().line, "fox yawning | for: good night")
        assertEquals(10, candidates.map { it.id }.distinct().size)
        assertTrue(catalog.hasStickers(testChat(CHAT)))
        assertTrue(!catalog.hasStickers(testChat(OTHER_CHAT)))
    }

    @Test
    fun `send sticker rejects an id from a different chat catalog`() = runBlocking {
        val client = FakeStickerClient(setOf = listOf(sticker("a")))
        val catalog = catalog(client, visionAnswer = "penguin waving")

        catalog.learn(sticker("a"))
        val id = storedStickerIds().single()
        val outbox = BotOutbox()
        val tools = StickerTools(catalog, requestContext(chatId = OTHER_CHAT), outbox)

        assertContains(tools.sendSticker(id), "this chat's catalog")
        assertTrue(outbox.pending.isEmpty())
    }

    @Test
    fun `a sticker waits out the gap after the bot's last one in the chat`() = runBlocking {
        var now = Instant.parse("2026-10-04T12:00:00Z")
        val catalog = catalog(FakeStickerClient(setOf = listOf(sticker("a"))), visionAnswer = "penguin waving", clock = { now })

        catalog.learn(sticker("a"))
        describeStored { "penguin waving" }
        val id = storedStickerIds().single()
        val tools = StickerTools(catalog, requestContext(chatId = CHAT), BotOutbox())

        assertContains(tools.sendSticker(id), "queued")
        assertContains(toolFailure { tools.sendSticker(id) }, "Answer in words")

        // what delivery reports once the sticker is out, so the next turn sees it
        catalog.recordSent(CHAT, id)
        now = now.plusSeconds(5 * 60)
        assertContains(toolFailure { StickerTools(catalog, requestContext(chatId = CHAT), BotOutbox()).sendSticker(id) }, "Answer in words")

        now = now.plusSeconds(10 * 60)
        assertContains(StickerTools(catalog, requestContext(chatId = CHAT), BotOutbox()).sendSticker(id), "queued")
    }

    @Test
    fun `a set used once and never again is not pulled in`() = runBlocking {
        val client = FakeStickerClient(setOf = (1..60).map { sticker("a$it") })
        val catalog = catalog(client, visionAnswer = "penguin waving")

        catalog.observe(CHAT, sticker("a1"))

        // a stray sticker from a set nobody uses again must not cost 60 vision calls
        assertTrue(storedStickers().isEmpty())
        assertNull(catalog.indexBlockFor(testChat(CHAT)))
    }

    @Test
    fun `a chat cannot pull in more new sets than its daily budget`() = runBlocking {
        val client = FakeStickerClient(setOf = emptyList())
        val catalog = catalog(client, visionAnswer = "penguin waving")

        val withinBudget = listOf("pack_one", "pack_two", "pack_three")

        withinBudget.forEach { pack ->
            client.setOf = listOf(sticker("$pack-1", set = pack))
            catalog.learn(sticker("$pack-1", set = pack))
        }

        assertEquals(withinBudget.size, storedStickers().size)

        client.setOf = listOf(sticker("pack_four-1", set = "pack_four"))
        catalog.learn(sticker("pack_four-1", set = "pack_four"))

        assertEquals(withinBudget.size, storedStickers().size, "the budget did not stop a fourth set")
    }

    @Test
    fun `the bot as a whole cannot pull in more new sets a day than its own budget`() = runBlocking {
        val client = FakeStickerClient(setOf = emptyList())
        val catalog = catalog(client, visionAnswer = "penguin waving")

        // three chats, two new sets each: within every chat's budget, six in total
        val chats = listOf(CHAT, OTHER_CHAT, THIRD_CHAT)

        chats.forEachIndexed { chatIndex, chat ->
            repeat(2) { setIndex ->
                val pack = "pack_${chatIndex}_$setIndex"
                client.setOf = listOf(sticker("$pack-1", set = pack))
                catalog.learn(sticker("$pack-1", set = pack), chatId = chat)
            }
        }

        assertEquals(6, storedStickers().size)

        client.setOf = listOf(sticker("pack_extra-1", set = "pack_extra"))
        catalog.learn(sticker("pack_extra-1", set = "pack_extra"), chatId = THIRD_CHAT)

        assertEquals(6, storedStickers().size, "the bot-wide budget did not stop a seventh set")
    }

    @Test
    fun `a set already known elsewhere costs a new chat nothing and needs no second use`() = runBlocking {
        val client = FakeStickerClient(setOf = listOf(sticker("a")))
        val catalog = catalog(client, visionAnswer = "penguin waving")

        catalog.learn(sticker("a"))
        awaitDescriptionPass(catalog)

        client.setGone = true
        catalog.observe(OTHER_CHAT, sticker("a"))

        // no fetch happens, so the set being unreachable now cannot matter
        assertContains(assertNotNull(catalog.indexBlockFor(testChat(OTHER_CHAT))), "penguin waving")
    }

    private fun shownIds(index: String): List<Long> =
        index.lines()
            .filter { it.startsWith("#") }
            .map { it.removePrefix("#").substringBefore(' ').toLong() }

    @Test
    fun `a rejected sticker gets its set re-read without waiting for the daily check`() = runBlocking {
        val client = FakeStickerClient(setOf = listOf(sticker("a")))
        val catalog = catalog(client, visionAnswer = "penguin waving")

        catalog.learn(sticker("a"))
        awaitDescriptionPass(catalog)

        val id = storedStickerIds().single()
        client.setGone = true

        // no backdating: the rejection alone must make the set due
        catalog.recheckSetOf(id)
        awaitWorker(catalog) { storedStickers().isEmpty() }

        assertNull(catalog.indexBlockFor(testChat(CHAT)))
    }

    @Test
    fun `a sticker whose attempts ran out is queued again at the set's daily check, a refused one is not`() = runBlocking {
        val client = FakeStickerClient(setOf = listOf(sticker("a"), sticker("b")))
        val catalog = catalog(client, visionAnswer = "penguin waving")

        catalog.learn(sticker("a"))
        awaitDescriptionPass(catalog)

        // "a" as a vision outage leaves it, "b" as a refusal does
        setDescribeAttempts("unique-a", StickerRepository.MAX_DESCRIBE_ATTEMPTS)
        setDescribeAttempts("unique-b", StickerRepository.MAX_DESCRIBE_ATTEMPTS + 1)
        backdateSetRefresh()

        // the re-read puts "a" back in the queue for one attempt; the pass that describes it comes a poll later
        awaitWorker(catalog) { storedStickers().first().describeAttempts < StickerRepository.MAX_DESCRIBE_ATTEMPTS }

        assertEquals(
            listOf(StickerRepository.MAX_DESCRIBE_ATTEMPTS - 1, StickerRepository.MAX_DESCRIBE_ATTEMPTS + 1),
            storedStickers().map { it.describeAttempts },
        )
    }

    @Test
    fun `a description in an older wording is rewritten, and kept where vision now refuses`() = runBlocking {
        val client = FakeStickerClient(setOf = listOf(sticker("a")))

        catalog(client, visionAnswer = "penguin waving | for: saying hello").learn(sticker("a"))
        setDescription("unique-a", "penguin", version = 0)
        awaitWorker(catalog(client, visionAnswer = "penguin waving | for: saying hello")) { descriptionVersions() == listOf(1) }

        assertEquals(listOf("penguin waving | for: saying hello"), storedStickers().map { it.description })

        setDescription("unique-a", "penguin", version = 0)
        awaitWorker(catalog(client, visionAnswer = "I'm sorry, I can't help with that.")) { descriptionVersions() == listOf(1) }

        assertEquals(listOf("penguin"), storedStickers().map { it.description })
    }

    private suspend fun setDescription(uniqueId: String, text: String, version: Int) = Db.dbTransaction {
        TelegramStickersTable.update({ TelegramStickersTable.fileUniqueId eq uniqueId }) {
            it[description] = text
            it[descriptionVersion] = version
        }
        Unit
    }

    private suspend fun descriptionVersions(): List<Int> =
        Db.dbTransaction { TelegramStickersTable.selectAll().map { it[TelegramStickersTable.descriptionVersion] } }

    private suspend fun setDescribeAttempts(uniqueId: String, attempts: Int) = Db.dbTransaction {
        TelegramStickersTable.update({ TelegramStickersTable.fileUniqueId eq uniqueId }) {
            it[description] = null
            it[describeAttempts] = attempts
        }
        Unit
    }

    // a set is learned only once the chat used it more than once
    private suspend fun StickerCatalog.learn(sticker: Sticker, chatId: Long = CHAT) {
        repeat(MIN_USES_IN_TEST) { observe(chatId, sticker) }
    }

    private fun catalog(client: FakeStickerClient, visionAnswer: String, clock: () -> Instant = Instant::now) =
        StickerCatalog(client.proxy, ImageVisionClient(FakeLlmClient(visionAnswer), TEST_MODEL, RequestOptions()), Random(1), clock)

    // the worker is the production entry point; a pass is done once no sticker waits on vision.
    private suspend fun awaitDescriptionPass(catalog: StickerCatalog) =
        awaitWorker(catalog) { storedStickers().none { it.description == null && it.describeAttempts == 0 } }

    private suspend fun awaitWorker(catalog: StickerCatalog, until: suspend () -> Boolean) = coroutineScope {
        val job = catalog.launchDescriptionWorker(this)

        try {
            withTimeout(10.seconds) {
                while (!until()) delay(20)
            }
        } finally {
            job.cancelAndJoin()
        }
    }

    private suspend fun backdateSetRefresh() = Db.dbTransaction {
        TelegramStickerSetsTable.update({ TelegramStickerSetsTable.name eq SET_NAME }) {
            it[refreshedAt] = Instant.now().minus(2, ChronoUnit.DAYS)
        }
        Unit
    }

    private suspend fun setRefreshedAt(): Instant = Db.dbTransaction {
        TelegramStickerSetsTable
            .select(TelegramStickerSetsTable.refreshedAt)
            .where { TelegramStickerSetsTable.name eq SET_NAME }
            .single()[TelegramStickerSetsTable.refreshedAt]
    }

    private data class StoredSticker(val description: String?, val describeAttempts: Int)

    private suspend fun storedStickerIds(): List<Long> =
        Db.dbTransaction { TelegramStickersTable.selectAll().map { it[TelegramStickersTable.id].value } }

    private suspend fun storedStickers(): List<StoredSticker> =
        Db.dbTransaction {
            TelegramStickersTable.selectAll().map {
                StoredSticker(it[TelegramStickersTable.description], it[TelegramStickersTable.describeAttempts])
            }
        }

    private suspend fun describeStored(description: (String) -> String) = Db.dbTransaction {
        TelegramStickersTable.selectAll().forEach { row ->
            TelegramStickersTable.update({ TelegramStickersTable.id eq row[TelegramStickersTable.id] }) {
                it[TelegramStickersTable.description] = description(row[TelegramStickersTable.fileUniqueId])
            }
        }
    }

    private suspend fun stickerId(fileUniqueId: String): Long =
        Db.dbTransaction {
            TelegramStickersTable
                .select(TelegramStickersTable.id)
                .where { TelegramStickersTable.fileUniqueId eq fileUniqueId }
                .single()[TelegramStickersTable.id]
                .value
        }

    private suspend fun setNameOf(stickerId: Long): String =
        Db.dbTransaction {
            TelegramStickersTable
                .select(TelegramStickersTable.setName)
                .where { TelegramStickersTable.id eq stickerId }
                .single()[TelegramStickersTable.setName]
        }

    private fun sticker(id: String, type: String = "regular", set: String = SET_NAME): Sticker =
        Sticker.builder()
            .fileId("file-$id")
            .fileUniqueId("unique-$id")
            .type(type)
            .width(512)
            .height(512)
            .isAnimated(false)
            .isVideo(false)
            .emoji("😂")
            .setName(set)
            .thumbnail(PhotoSize.builder().fileId("thumb-$id").fileUniqueId("thumb-unique-$id").width(1).height(1).build())
            .build()

    private class FakeStickerClient(
        var setOf: List<Sticker>,
        var setGone: Boolean = false,
        var failSet: Boolean = false,
    ) {

        val proxy: TelegramClient =
            Proxy.newProxyInstance(
                TelegramClient::class.java.classLoader,
                arrayOf(TelegramClient::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "executeAsync" -> respond(args.single())
                    "downloadFileAsStream" -> ByteArrayInputStream(byteArrayOf(1, 2, 3))
                    else -> error("unexpected client call: ${method.name}")
                }
            } as TelegramClient

        private fun respond(request: Any): CompletableFuture<Any> =
            when (request) {
                is GetStickerSet ->
                    when {
                        setGone -> CompletableFuture.failedFuture(telegramError("Bad Request: STICKERSET_INVALID"))
                        failSet -> CompletableFuture.failedFuture(telegramError("Bad Gateway: upstream"))

                        else ->
                            CompletableFuture.completedFuture(
                                StickerSet().apply {
                                    name = request.name
                                    title = "Vusan test set"
                                    stickerType = "regular"
                                    stickers = setOf
                                },
                            )
                    }

                is GetFile ->
                    CompletableFuture.completedFuture(
                        File().apply {
                            fileId = request.fileId
                            fileUniqueId = "u"
                            filePath = "path"
                        },
                    )

                else -> error("unexpected request: ${request.javaClass.simpleName}")
            }

        private fun telegramError(description: String): TelegramApiRequestException =
            TelegramApiRequestException(
                "Error executing request",
                ApiResponse.builder<Serializable>()
                    .ok(false)
                    .errorCode(400)
                    .errorDescription(description)
                    .build(),
            )
    }
}
