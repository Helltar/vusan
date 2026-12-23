package com.helltar.vusan.telegram.tools.sticker

import com.helltar.vusan.infra.Db
import com.helltar.vusan.infra.Db.dbRead
import com.helltar.vusan.infra.tables.TelegramStickersTable
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.telegram.telegrambots.meta.api.objects.stickers.Sticker
import tools.jackson.databind.json.JsonMapper

class StickerRepositoryTest {

    private lateinit var tempDir: Path

    private val repository = StickerRepository()
    private val mapper = JsonMapper()

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("vusan-sticker-repository-test")
        runBlocking { Db.connect(tempDir.resolve("vusan.db").toString()) }
    }

    @AfterTest
    fun tearDown() {
        runBlocking { Db.disconnect() }
        tempDir.toFile().deleteRecursively()
    }

    // one file twice would break the unique key and roll the whole set back, at every sighting of it
    @Test
    fun `a set sharing a sticker with another is learned without it`() = runBlocking {
        repository.syncSet("first", listOf(sticker("a"), sticker("b")), maxStickers = 10)
        repository.syncSet("second", listOf(sticker("b"), sticker("c"), sticker("c")), maxStickers = 10)

        val held =
            dbRead {
                TelegramStickersTable.selectAll().map { it[TelegramStickersTable.fileUniqueId] to it[TelegramStickersTable.setName] }
            }

        assertEquals(setOf("a" to "first", "b" to "first", "c" to "second"), held.toSet())
    }

    private fun sticker(uniqueId: String): Sticker =
        mapper.readValue(
            """{"file_id": "file-$uniqueId", "file_unique_id": "$uniqueId", "type": "regular", "width": 512, "height": 512,
                "is_animated": false, "is_video": false}""",
            Sticker::class.java,
        )
}
