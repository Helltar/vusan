package com.helltar.vusan.outbox

/**
 * What a finished turn hands to delivery: what it queued, and the closing text when it said more than its
 * outputs. [commentToPrivate] sends that text to the person's private chat.
 */
data class AgentResult(
    val outputs: List<OutboxItem>,
    val comment: String?,
    val commentToPrivate: Boolean = false,
    // the run failed without an answer: `comment` is the canned failure reply, and `outputs` may hold what
    // the turn posted before breaking, which delivery records without resending.
    val failed: Boolean = false,
    // it failed for a reason the same request would meet again: declined for its content, a dead sign-in, a spent
    // allowance.
    val failedForGood: Boolean = false,
    // of those, the model or its provider turned the request down for its content: only other words would help
    val declined: Boolean = false,
)
