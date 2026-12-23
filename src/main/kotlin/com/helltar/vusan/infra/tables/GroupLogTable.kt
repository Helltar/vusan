package com.helltar.vusan.infra.tables

import org.jetbrains.exposed.v1.core.dao.id.LongIdTable

// every message seen in a group, addressed to the bot or not: the only record of what a group talked about,
// since `conversation_messages` is keyed by user and chat and holds only the bot's turns. kept without a limit,
// and searched through `group_log_fts`, which `Schema.fullText` declares beside it.
object GroupLogTable : LongIdTable("group_log") {

    val chatId = long("chat_id")

    // null for the bot's own messages: delivery does not return the sent id.
    val messageId = integer("message_id").nullable()

    // null for anonymous admins and linked-channel posts.
    val senderId = long("sender_id").nullable()

    val senderUsername = varchar("sender_username", 64).nullable()
    val senderName = varchar("sender_name", 200).nullable()
    val kind = varchar("kind", 24)
    val text = text("text").nullable()

    // a short human label for non-text content ("😂 HotCat", "0:14", "report.pdf"), never file ids. the widths
    // mirror GroupLogEntry.MAX_DESCRIPTOR_CHARS and MAX_FORWARD_FROM_CHARS, which every writer caps to.
    val descriptor = varchar("descriptor", 200).nullable()

    val forwardFrom = varchar("forward_from", 128).nullable()
    val replyToMessageId = integer("reply_to_message_id").nullable()

    // telegram's send time, not the write time, so diary days do not drift while the bot lags behind the
    // stream.
    val sentAt = utcTimestamp("sent_at")

    // the forum topic, never a reply chain's id, which telegram sends in the same field. declared after
    // `sent_at` because a column added later sits at the end of a moved table, and a fresh one must match it.
    val threadId = integer("thread_id").nullable()

    // what the message said before its first edit, kept so a search still finds words edited away.
    val originalText = text("original_text").nullable()

    // the file the message carried, as `telegram/` wrote it down to fetch it again; opaque here.
    val media = text("media").nullable()

    // what a tool read out of that file when someone asked — a transcript, a description — kept whole.
    val mediaReading = text("media_reading").nullable()

    // a line the bot wrote with nobody asking, told apart from its answers so a later look can read back what it
    // already said. rows from before the column read false.
    val unprompted = bool("unprompted").default(false)

    init {
        index(false, chatId, sentAt)

        // which chats were written in lately is asked of the whole log every minute
        index(false, sentAt)

        // a redelivered update must not duplicate a row. SQLite treats NULLs as distinct here, so the bot's
        // own rows never collide.
        uniqueIndex(chatId, messageId)
    }
}
