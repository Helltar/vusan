package com.helltar.vusan.delivery

import com.helltar.vusan.request.ChatRef
import com.helltar.vusan.request.UserRef

/**
 * Where an answer belongs: a chat and, in a forum, its topic. The message an answer hangs under is a third
 * thing, on [Attribution]: a turn nothing sent, such as a scheduled task, has a place to write but no anchor,
 * and never invents one. The topic is not the conversation; the chat is.
 *
 * Chat and topic travel together because naming only the chat lands a message in a forum's General. [threadId]
 * is a forum topic only, never the reply-thread id telegram also sets in ordinary supergroups.
 */
data class Destination(
    val chat: ChatRef,
    val threadId: Int? = null,
)

/**
 * Whose scheduled answer this is, and how the chat is shown it. While [anchorMessageId] exists the answer
 * hangs under it, which says enough; an answer that stands alone, from the start or once that message is gone,
 * names [person] the way [standalone] says. Which way is task policy, while the markup is telegram's, so
 * delivery is told who and writes it. Whether the anchor still exists is also delivery's to find out.
 */
data class Attribution(
    val person: UserRef,
    val displayName: String? = null,
    val username: String? = null,
    val anchorMessageId: Int?,
    val standalone: Standalone,
)

/** How an answer that stands alone names whose it is. */
sealed interface Standalone {

    /** A follow-up the bot set itself: the person is mentioned after it, as anyone picking up a talk would. */
    data object Mention : Standalone

    /**
     * A task its owner set up: a button under the answer names them and tells whoever presses it about task
     * [taskId], and with [ping] the owner is mentioned where nobody sees it, so that they are notified. [title]
     * is what a message carrying only the button says.
     */
    data class Tag(val taskId: Long, val title: String?, val ping: Boolean) : Standalone
}
