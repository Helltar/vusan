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
 * The line naming whose scheduled answer this is, and where it hangs. Why the bot writes unprompted is task
 * policy (a standing order reads differently from a follow-up), while the mention is telegram markup, so
 * delivery is told who and writes the line. Whether the anchor still exists is also delivery's to find out.
 */
data class Attribution(
    val anchorMessageId: Int?,
    val person: UserRef,
    val displayName: String? = null,
    val username: String? = null,
    val reason: AttributionReason,
)

/** Why an answer nobody just asked for is arriving. */
enum class AttributionReason {

    /** A task its owner set up fired. */
    SCHEDULED,

    /** The bot set itself a follow-up in this conversation. */
    FOLLOW_UP
}
