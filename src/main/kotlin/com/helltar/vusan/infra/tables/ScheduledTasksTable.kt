package com.helltar.vusan.infra.tables

import org.jetbrains.exposed.v1.core.dao.id.LongIdTable

object ScheduledTasksTable : LongIdTable("scheduled_tasks") {

    val userId = long("user_id")
    val chatId = long("chat_id")
    val title = varchar("title", 200).nullable()
    val prompt = text("prompt")
    val recurrence = varchar("recurrence", 100)
    val timezone = varchar("timezone", 64)
    val nextFireAt = utcTimestamp("next_fire_at")

    // paused by the owner, or by the bot losing the right to post where it fires. a task past its last fire
    // is deleted instead, since nothing reads it.
    val paused = bool("paused").default(false)

    val selfInitiated = bool("self_initiated").default(false)
    val chatIsPrivate = bool("chat_is_private").default(true)
    val language = varchar("language", 16).nullable()
    val creatorMessageId = integer("creator_message_id").nullable()
    val creatorThreadId = integer("creator_thread_id").nullable()
    val creatorUsername = varchar("creator_username", 64).nullable()
    val creatorDisplayName = varchar("creator_display_name", 200).nullable()

    // what a fire sends goes to the owner's private chat instead of `chat_id`, where the task still lives
    // and takes its access from. `chat_is_private` says what kind of chat that is, not where the answer goes.
    val deliverPrivately = bool("deliver_privately").default(false)

    // set beside `paused` when the bot lost the right to post in `chat_id`: only such a pause is undone when
    // that right returns. a pause by the owner clears it.
    val pausedForChatAccess = bool("paused_for_chat_access").default(false)

    // whether a fire in a group notifies the owner; see `ScheduledTask.pingOwner`.
    val pingOwner = bool("ping_owner").default(true)

    // the command that decides whether a slot becomes a turn; see `ScheduledTask.check`.
    val checkCommand = text("check_command").nullable()

    init {
        index(false, userId)
        index(false, paused, nextFireAt)
    }
}
