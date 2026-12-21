package com.helltar.vusan.common

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** There is no room for a large file; the message is for the model, which passes it on. */
class FileMemoryFull(message: String) : IllegalStateException(message)

/**
 * The heap every turn's large files share. Files are held whole, from the load to the end of the delivery, and
 * turns know nothing of each other, so without this a few long videos at once fill the heap and whichever turn
 * allocates next fails, one that touched no file included.
 *
 * A load takes its room before a byte of the file is read, waits [patience] for others to finish, and is refused
 * with [FileMemoryFull] after that. Files up to [UNCOUNTED_BYTES] are not worth the bookkeeping while loading.
 */
class FileMemory(val capacityBytes: Long = shareOfHeap(), private val patience: Duration = 1.minutes) {

    init {
        require(capacityBytes > 0) { "file memory needs some room" }
    }

    private val used = MutableStateFlow(0L)

    val usedBytes: Long
        get() = used.value

    /** Runs a whole turn, delivery included; what it still holds at the end is given back. */
    suspend fun <T> forTurn(block: suspend () -> T): T = holding(FileHold(this, outer = null), block)

    internal suspend fun take(bytes: Long, alreadyHeld: Long) {
        if (bytes > capacityBytes)
            throw FileMemoryFull("a file of ${bytes.asFileSize()} is more than can be held here at once (${capacityBytes.asFileSize()})")

        // nobody else can free what this turn holds itself
        if (bytes + alreadyHeld > capacityBytes)
            throw FileMemoryFull(
                "this turn already holds ${alreadyHeld.asFileSize()} of files, and ${bytes.asFileSize()} more does not fit: " +
                        "finish with what you have and take the rest in the next turn",
            )

        if (tryTake(bytes)) return

        log.info { "large file waits for room: bytes=[$bytes] used=[$usedBytes] capacity=[$capacityBytes]" }
        waitFor(bytes)
    }

    private suspend fun waitFor(bytes: Long) {
        var taken = false

        // the timeout can win over a room already taken, so what happened is read off the flag
        try {
            withTimeoutOrNull(patience) {
                while (!taken) {
                    used.first { it + bytes <= capacityBytes }
                    taken = tryTake(bytes)
                }
            }
        } catch (e: Throwable) {
            if (taken) adjust(-bytes)
            throw e
        }

        if (taken) return

        log.warn { "large file refused, no room came free: bytes=[$bytes] used=[$usedBytes] capacity=[$capacityBytes]" }
        throw FileMemoryFull(
            "too many large files are being handled right now, and this one (${bytes.asFileSize()}) did not fit: " +
                    "tell the user to try again in a few minutes, or use a smaller one",
        )
    }

    private fun tryTake(bytes: Long): Boolean {
        while (true) {
            val now = used.value
            if (now + bytes > capacityBytes) return false
            if (used.compareAndSet(now, now + bytes)) return true
        }
    }

    // for memory already in use or just freed, which is counted whether or not it fits
    internal fun adjust(bytes: Long) = used.update { it + bytes }

    companion object {
        const val UNCOUNTED_BYTES = 4L * 1024 * 1024

        // telegram's client copies a file whole to upload it, so what is held can briefly weigh twice, and the
        // rest of the bot needs its share beside that
        private const val HEAP_SHARE = 3

        private val log = KotlinLogging.logger {}

        private fun shareOfHeap(): Long = Runtime.getRuntime().maxMemory() / HEAP_SHARE
    }
}

/** What one turn, or one tool call inside it, holds of the [FileMemory]; found in the coroutine context. */
class FileHold internal constructor(private val memory: FileMemory, private val outer: FileHold?) : AbstractCoroutineContextElement(Key) {

    private var held = 0L

    private val total: Long
        get() = synchronized(this) { held } + (outer?.total ?: 0L)

    /**
     * Runs one tool call. What it loads counts while it runs; after it only what it left behind does, which
     * [kept] measures over the whole turn.
     */
    suspend fun <T> duringCall(kept: () -> Long, block: suspend () -> T): T {
        val call = FileHold(memory, outer = this)

        return holding(call) {
            try {
                block()
            } finally {
                // before the call lets go of its share, so what it kept is never counted as free
                resizeTo(kept)
            }
        }
    }

    internal suspend fun take(bytes: Long) {
        memory.take(bytes, alreadyHeld = total)
        synchronized(this) { held += bytes }
    }

    internal fun giveBack(bytes: Long) {
        synchronized(this) { held -= bytes }
        memory.adjust(-bytes)
    }

    internal fun release() = resizeTo { 0L }

    private fun resizeTo(bytes: () -> Long) =
        synchronized(this) {
            val size = bytes()
            memory.adjust(size - held)
            held = size
        }

    companion object Key : CoroutineContext.Key<FileHold>
}

private suspend fun <T> holding(hold: FileHold, block: suspend () -> T): T =
    try {
        withContext(hold) { block() }
    } finally {
        hold.release()
    }

/**
 * Loads a file of [atMost] bytes with its room in the turn's [FileMemory] taken first, and keeps only the room it
 * turned out to need. Outside a turn, and for a file too small to count, it just loads.
 */
suspend fun loadingFile(atMost: Long, load: suspend () -> ByteArray): ByteArray {
    val hold = currentCoroutineContext()[FileHold]?.takeIf { atMost > FileMemory.UNCOUNTED_BYTES } ?: return load()
    var spare = atMost

    hold.take(atMost)

    try {
        return load().also { spare = (atMost - it.size).coerceAtLeast(0) }
    } finally {
        hold.giveBack(spare)
    }
}
