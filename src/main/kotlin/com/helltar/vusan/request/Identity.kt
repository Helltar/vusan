package com.helltar.vusan.request

/** A Telegram user. Their private chat with the bot has the same id. */
@JvmInline
value class UserRef(val id: Long) {

    override fun toString(): String = id.toString()
}

// GroupAnonymousBot (anonymous admins) and Channel_Bot (linked-channel posts): one id for many senders
private val SHARED_SENDER_IDS = setOf(1_087_968_824L, 136_817_688L)

/** Whether this is one human, not the account anonymous admins or channels post under. */
val UserRef.isPerson: Boolean
    get() = id !in SHARED_SENDER_IDS

/** A Telegram chat: a private one, a group or a supergroup. */
@JvmInline
value class ChatRef(val id: Long) {

    override fun toString(): String = id.toString()
}

/**
 * What history, the turn lock and a turn's cancellation belong to: one person in one conversation. The same
 * person in two chats is two scopes and is served in both; two people in one chat never read each other's
 * history.
 */
data class ConversationScope(val user: UserRef, val chat: ChatRef) {

    override fun toString(): String = "$user@$chat"
}
