package com.helltar.vusan.telegram

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration

/**
 * The messages the bot took a turn on, so it never takes a second. Every write drops what aged out, so
 * retention also bounds the map.
 *
 * Per process on purpose: after a restart nothing is known.
 */
internal class AnsweredMessages(private val retention: Duration) {

    private val answeredAt = ConcurrentHashMap<String, Instant>()

    /**
     * Claims a message for a turn, reporting whether this is the first claim; `false` means a duplicate
     * delivery.
     */
    fun markAnswered(chatId: Long, messageId: Int, now: Instant): Boolean {
        answeredAt.values.removeIf { it.hasAgedOut(now) }

        return answeredAt.putIfAbsent(key(chatId, messageId), now) == null
    }

    /** Whether a turn has claimed this message already. */
    fun isAnswered(chatId: Long, messageId: Int, now: Instant): Boolean =
        answeredAt[key(chatId, messageId)]?.hasAgedOut(now) == false

    private fun Instant.hasAgedOut(now: Instant): Boolean =
        now.isAfter(plusMillis(retention.inWholeMilliseconds))

    private fun key(chatId: Long, messageId: Int): String = "$chatId:$messageId"
}
