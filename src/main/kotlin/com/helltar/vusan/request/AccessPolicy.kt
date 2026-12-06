package com.helltar.vusan.request

/**
 * Who may use this deployment. Both lists hold telegram ids of people and chats, which never collide: a
 * group's id is negative, and a private chat's is its person's own.
 *
 * An allowlisted chat admits every message in it, including ones without a personal sender (an anonymous
 * admin, a linked-channel forward), so the chat check never needs a user. The ban list wins over the
 * allowlist, the only way to shut one person out without closing the chat.
 *
 * The [owner] is the person the deployment belongs to: allowed everywhere unlisted and exempt from group
 * limits. Every deployment names one (`OWNER_ID`); the type allows none so a test can build a policy without
 * a person.
 */
data class AccessPolicy(
    val allowed: Set<Long> = emptySet(),
    val banned: Set<Long> = emptySet(),
    val owner: UserRef? = null,
) {

    /**
     * Ids both allowed and banned, the owner included: a config mistake worth naming, since the ban wins
     * silently.
     */
    val contradictory: Set<Long>
        get() = (allowed + listOfNotNull(owner?.id)) intersect banned

    fun allows(chat: ChatRef, user: UserRef?): Boolean =
        !bans(chat, user) && (chat.id in allowed || (user != null && (user.id in allowed || isOwner(user))))

    fun isOwner(user: UserRef): Boolean =
        user == owner

    fun bans(chat: ChatRef, user: UserRef?): Boolean =
        chat.id in banned || (user != null && user.id in banned)

    fun denialReason(chat: ChatRef, user: UserRef?): String =
        if (bans(chat, user)) "banned" else "not in allowlist"
}
