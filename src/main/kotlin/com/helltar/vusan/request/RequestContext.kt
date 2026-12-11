package com.helltar.vusan.request

import com.helltar.vusan.i18n.Language
import java.time.Instant

/**
 * The conversation a turn happens in: its identity, kind, and what it lets the bot post. [type] is never
 * matched on, only shown to the model.
 */
data class ChatContext(
    val id: Long,
    val isPrivate: Boolean,
    /** Telegram's name for this kind of chat, e.g. `supergroup_forum`. */
    val type: String = if (isPrivate) "private" else "group",
    /** The forum topic of this turn; `null` is the chat itself. */
    val threadId: Int? = null,
    val title: String? = null,
    val username: String? = null,
    val description: String? = null,
    val capabilities: ChatCapabilities = ChatCapabilities.UNRESTRICTED,
)

/**
 * Who sent the message being answered.
 *
 * [isPerson] is `false` for the accounts telegram uses to stand in for many senders (an anonymous admin, a
 * channel). Anything that follows somebody across conversations, such as memory and sandbox files, is keyed
 * only on a sender that passes it. Chat-scoped state is safe either way.
 */
data class SenderContext(
    val id: Long,
    val displayName: String? = null,
    val username: String? = null,
    /** What the sender's client reports; see `Language.fromCode`. */
    val languageCode: String? = null,
    val isPerson: Boolean = true,
    /**
     * The bot itself, on a turn nobody asked for. It is in every chat, so nothing of its own may follow it from
     * one to the next: no personal memory, and a home that belongs to the chat it is acting in.
     */
    val isSelf: Boolean = false,
) {

    init {
        require(!isSelf || !isPerson) { "the bot acting on its own is not a person" }
    }
}

/**
 * Everything a turn knows about where it came from, built once at ingress and read unchanged by the runner
 * and every tool, so facts such as the sub-conversation or whether the sender is one person are decided in
 * the only layer that can decide them.
 */
data class RequestContext(
    val chat: ChatContext,
    val sender: SenderContext,
    /** The message being answered; `null` when nothing sent one, as for a scheduled task. */
    val messageId: Int? = null,
    val replyToMessageId: Int? = null,
    val attachedFiles: List<AttachedFile> = emptyList(),
    /**
     * The language of canned replies, read from the message with the client's report as fallback; see
     * `Language.ofText`.
     */
    val language: Language = Language.DEFAULT,
    /**
     * Nothing called the bot outright and a classifier judged the message meant for it. That can be wrong, so
     * the turn may end in silence, and is turned away without a word when the conversation has no room for
     * it.
     */
    val ambient: Boolean = false,
    /**
     * When the answered message was written (its last edit), or `null` without one. The turn may start much
     * later, behind the person's previous turn.
     */
    val writtenAt: Instant? = null,
) {

    /**
     * The attachment for tools that take only one: an album's first item. The sandbox and image editing take
     * all of [attachedFiles]; vision looks at this one, and the album block tells the model so.
     */
    val attachedFile: AttachedFile?
        get() = attachedFiles.firstOrNull()

    /** Who this turn is for: the key for everything that follows them across chats. */
    val user: UserRef
        get() = UserRef(sender.id)

    /** Where this turn is: the key for everything belonging to the conversation. */
    val chatRef: ChatRef
        get() = ChatRef(chat.id)

    /** Both together: the key for history, the turn lock and `/stop`. */
    val scope: ConversationScope
        get() = ConversationScope(user, chatRef)
}

/**
 * The key for a person's own things on the sandbox server: their home and their published site. The server
 * files sandboxes under it as an alias and builds nothing public from it, so it stays exactly what it was
 * when the first home was made there: changing it would leave every person's files and site behind.
 */
val UserRef.personKey: String
    get() = "telegram:$id"

/**
 * [personKey] for the sender of this turn. A sender without a personal identity gets none, or every anonymous
 * admin and linked channel would share one home and site. The bot on a turn of its own gets the chat's.
 */
val RequestContext.personKeyOrNull: String?
    get() =
        when {
            // one home per chat, never one across them: what it took from this chat is not beside it in the next
            sender.isSelf -> "telegram:self:${chat.id}"
            sender.isPerson -> user.personKey
            else -> null
        }
