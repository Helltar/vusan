package com.helltar.vusan.request

/** A Telegram user. Their private chat with the bot has the same id. */
@JvmInline
value class UserRef(val id: Long) {

    override fun toString(): String = id.toString()
}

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
