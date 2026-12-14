package com.helltar.vusan.infra.tables

import org.jetbrains.exposed.v1.core.dao.id.LongIdTable

// one row per known sticker, shared by every chat. `file_unique_id` is stable across bots and time, so it is
// the identity; `file_id` is a per-bot handle refreshed with the set.
object TelegramStickersTable : LongIdTable("telegram_stickers") {

    val fileUniqueId = varchar("file_unique_id", 128).uniqueIndex()
    val fileId = text("file_id")
    val setName = varchar("set_name", 64).index()
    val emoji = varchar("emoji", 32).nullable()

    // animated and video stickers cannot go to vision directly, so the still thumbnail is described, or the
    // sticker file when there is none.
    val thumbnailFileId = text("thumbnail_file_id").nullable()

    // null until vision described the sticker; undescribed stickers never enter the index.
    val description = text("description").nullable()

    // vision refuses explicit stickers and downloads or calls fail; without this counter those rows would sit
    // at the head of the queue and starve the rest. a refusal sets it past the failures' ceiling for good, while
    // failures that reached the ceiling get one more attempt at each re-read of the set.
    val describeAttempts = integer("describe_attempts").default(0)

    // the wording the description was written under (`STICKER_DESCRIPTION_VERSION`); older ones are rewritten in
    // the background, the most used sets first
    val descriptionVersion = integer("description_version").default(0)
}
