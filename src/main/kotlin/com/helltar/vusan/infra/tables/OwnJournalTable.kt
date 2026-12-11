package com.helltar.vusan.infra.tables

import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.javatime.timestamp

// what the bot wrote down for itself after a turn of its own in a chat. one chat's entries are never shown in
// another: the bot is in every chat, and an entry may be about the people of the one it was written in.
// cleared with the chat's transcript (see GroupLogRepository).
object OwnJournalTable : LongIdTable("own_journal") {

    val chatId = long("chat_id")
    val writtenAt = timestamp("written_at")
    val content = text("content")

    init {
        index(false, chatId, writtenAt)
    }
}
