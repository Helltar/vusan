package com.helltar.vusan.outbox

/**
 * Whether anything is waiting to be sent. An announcement does not count: a turn that made one and queued
 * nothing else still owes everything it promised.
 */
internal val BotOutbox.hasQueuedOutput: Boolean
    get() = pending.any { !it.delivered && !it.announcement }
