package com.helltar.vusan.request

/**
 * Whether a person is still in a group. What runs there on their behalf without a message of theirs asks
 * first, since nobody else would notice that they are gone.
 */
fun interface ChatMembership {

    /** `true` only when Telegram says [user] is no longer in [chat]; an unanswered question is not a leave. */
    suspend fun hasLeft(chat: ChatRef, user: UserRef): Boolean
}
