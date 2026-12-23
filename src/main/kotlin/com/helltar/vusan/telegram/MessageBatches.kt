package com.helltar.vusan.telegram

import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import org.telegram.telegrambots.meta.api.objects.message.Message

/**
 * Messages that belong together and arrive one by one: the parts of an album, and a person's lines sent in a
 * row. Neither says which part is the last, so a batch is whole once nothing joined it for its kind's quiet
 * period, each waiting on its own: with a few busy chats the stream as a whole never goes quiet.
 *
 * A batch remembers the updates it came from, which stay owed until its turn starts.
 */
internal class MessageBatches(private val time: TimeSource.WithComparableMarks = TimeSource.Monotonic) {

    enum class Kind(val quietPeriod: Duration, val maxParts: Int) {
        // telegram caps an album at ten items, and its parts share a `media_group_id` but have no terminator
        ALBUM(quietPeriod = 1.seconds, maxParts = 10),

        // every text reply waits this much, so it is no longer than split parts need
        LINES(quietPeriod = 1.seconds, maxParts = 10),
    }

    class Batch(val kind: Kind, val parts: List<Message>, val updateIds: List<Int>)

    private class Pending(val kind: Kind) {
        val parts = mutableListOf<Message>()
        val updateIds = mutableListOf<Int>()
        lateinit var dueAt: ComparableTimeMark

        fun whole() = Batch(kind, parts, updateIds)
    }

    private val pending = linkedMapOf<String, Pending>()

    val isEmpty: Boolean
        get() = pending.isEmpty()

    /** How long until the next batch is whole; nothing to wait for when one already is. */
    val nextDueIn: Duration
        get() = (-pending.values.minOf { it.dueAt }.elapsedNow()).coerceAtLeast(Duration.ZERO)

    /** Adds [message] to the batch under [key], and returns the batch when that made it full. */
    fun add(kind: Kind, key: String, message: Message, updateId: Int): Batch? {
        val batch = pending.getOrPut(key) { Pending(kind) }
        batch.parts += message
        batch.updateIds += updateId
        batch.dueAt = time.markNow() + kind.quietPeriod

        return if (batch.parts.size >= kind.maxParts) take(key) else null
    }

    /** The batch under [key] as it stands, no longer waiting. */
    fun take(key: String): Batch? = pending.remove(key)?.whole()

    /** Every batch whose quiet period has passed. */
    fun takeDue(): List<Batch> =
        pending.filterValues { it.dueAt.hasPassedNow() }.keys.mapNotNull(::take)

    fun takeAll(): List<Batch> = pending.keys.toList().mapNotNull(::take)
}
