package com.helltar.vusan.request

/**
 * Who is still in a group, asked of Telegram on the spot: a person something runs there for without a message of
 * theirs, since nobody else would notice that they are gone, and the bot itself.
 */
interface ChatMembership {

    /** `true` only when Telegram says [user] is no longer in [chat]; an unanswered question is not a leave. */
    suspend fun hasLeft(chat: ChatRef, user: UserRef): Boolean

    /** `true` only when Telegram says the bot may write in the group [chat]; an unanswered question is not a yes. */
    suspend fun canPost(chat: ChatRef): Boolean
}
