package com.helltar.vusan.request

/**
 * What kind of chat a turn happens in, as the model reads it ([label]) and as tools are offered by it. The bot
 * api spreads this over flags on the chat and the message; `telegram/` folds them into one of these.
 */
enum class ChatKind(val label: String) {
    PRIVATE("private"),
    PRIVATE_FORUM("private_forum"),
    BUSINESS("business"),
    GROUP("group"),
    SUPERGROUP("supergroup"),
    SUPERGROUP_FORUM("supergroup_forum"),
    CHANNEL("channel"),
    CHANNEL_DIRECT_MESSAGES("channel_direct_messages"),
    UNKNOWN("unknown"),
    ;

    /** Telegram links to a message only inside a supergroup. */
    val linksMessages: Boolean
        get() = this == SUPERGROUP || this == SUPERGROUP_FORUM

    companion object {
        /** What a chat is taken for when nothing better is known, e.g. a lookup that failed. */
        fun assumed(isPrivate: Boolean): ChatKind = if (isPrivate) PRIVATE else GROUP
    }
}
