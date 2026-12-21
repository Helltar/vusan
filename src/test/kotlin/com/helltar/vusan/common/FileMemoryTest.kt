package com.helltar.vusan.common

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class FileMemoryTest {

    private val memory = FileMemory(capacityBytes = 10L * MB, patience = 50.milliseconds)

    @Test
    fun `a file holds its own size until the turn ends`() = runBlocking {
        memory.forTurn {
            loadingFile(atMost = 8L * MB) { ByteArray(5 * MB) }

            assertEquals(5L * MB, memory.usedBytes)
        }

        assertEquals(0, memory.usedBytes)
    }

    @Test
    fun `a file nobody has room for is refused before it is read`() = runBlocking {
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        val other =
            launch {
                memory.forTurn {
                    loadingFile(6L * MB) { ByteArray(6 * MB) }
                    held.complete(Unit)
                    release.await()
                }
            }

        held.await()
        var read = false

        val refusal = assertFailsWith<FileMemoryFull> { memory.forTurn { loadingFile(6L * MB) { ByteArray(1).also { read = true } } } }

        assertFalse(read)
        assertContains(refusal.message.orEmpty(), "try again in a few minutes")

        release.complete(Unit)
        other.join()
        assertEquals(0, memory.usedBytes)
    }

    @Test
    fun `a file waits for another turn to finish`() = runBlocking {
        val patient = FileMemory(capacityBytes = 10L * MB, patience = 1.minutes)
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        val first =
            launch {
                patient.forTurn {
                    loadingFile(6L * MB) { ByteArray(6 * MB) }
                    held.complete(Unit)
                    release.await()
                }
            }

        held.await()
        val second = async { patient.forTurn { loadingFile(6L * MB) { ByteArray(6 * MB) }.size } }
        delay(20.milliseconds)
        assertFalse(second.isCompleted)

        release.complete(Unit)
        assertEquals(6 * MB, second.await())
        first.join()
        assertEquals(0, patient.usedBytes)
    }

    // waiting would be for itself
    @Test
    fun `a turn that holds the room itself is told so at once`() = runBlocking {
        val patient = FileMemory(capacityBytes = 10L * MB, patience = 1.minutes)

        val refusal =
            assertFailsWith<FileMemoryFull> {
                patient.forTurn {
                    loadingFile(6L * MB) { ByteArray(6 * MB) }
                    loadingFile(6L * MB) { ByteArray(6 * MB) }
                }
            }

        assertContains(refusal.message.orEmpty(), "this turn already holds")
        assertEquals(0, patient.usedBytes)
    }

    @Test
    fun `a call gives back what it only looked at and leaves what it kept`() = runBlocking {
        memory.forTurn {
            val turn = checkNotNull(currentCoroutineContext()[FileHold])

            turn.duringCall(kept = { 0L }) { loadingFile(8L * MB) { ByteArray(8 * MB) } }
            assertEquals(0, memory.usedBytes)

            turn.duringCall(kept = { 7L * MB }) { loadingFile(7L * MB) { ByteArray(7 * MB) } }
            assertEquals(7L * MB, memory.usedBytes)
        }

        assertEquals(0, memory.usedBytes)
    }

    @Test
    fun `a failed load and a canceled wait hold nothing`() = runBlocking {
        val patient = FileMemory(capacityBytes = 10L * MB, patience = 1.minutes)

        patient.forTurn {
            runCatching { loadingFile(8L * MB) { error("the disk is gone") } }
            assertEquals(0, patient.usedBytes)

            loadingFile(8L * MB) { ByteArray(8 * MB) }
            val waiting = launch { patient.forTurn { loadingFile(8L * MB) { ByteArray(8 * MB) } } }
            delay(20.milliseconds)
            waiting.cancelAndJoin()

            assertEquals(8L * MB, patient.usedBytes)
        }

        assertEquals(0, patient.usedBytes)
    }

    @Test
    fun `a small file and a load outside a turn are not counted`() = runBlocking {
        loadingFile(8L * MB) { ByteArray(8 * MB) }
        memory.forTurn { loadingFile(1L * MB) { ByteArray(1 * MB) } }

        assertEquals(0, memory.usedBytes)
    }

    private companion object {
        const val MB = 1024 * 1024
    }
}
