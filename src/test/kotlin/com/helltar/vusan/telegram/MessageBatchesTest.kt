package com.helltar.vusan.telegram

import com.helltar.vusan.telegram.MessageBatches.Kind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import org.telegram.telegrambots.meta.api.objects.message.Message

class MessageBatchesTest {

    private val time = TestTimeSource()
    private val batches = MessageBatches(time)

    private fun message(id: Int) = Message.builder().messageId(id).build()

    @Test
    fun `a batch is whole once nothing joined it for its quiet period, whatever other chats do`() {
        batches.add(Kind.LINES, "ada", message(1), updateId = 11)
        time += 600.milliseconds
        batches.add(Kind.LINES, "ada", message(2), updateId = 12)
        batches.add(Kind.LINES, "bob", message(3), updateId = 13)
        time += 600.milliseconds
        batches.add(Kind.LINES, "bob", message(4), updateId = 14)

        assertTrue(batches.takeDue().isEmpty())
        assertEquals(400.milliseconds, batches.nextDueIn)

        time += 400.milliseconds
        val due = batches.takeDue().single()

        assertEquals(listOf(1, 2), due.parts.map { it.messageId })
        assertEquals(listOf(11, 12), due.updateIds)

        time += 5000.milliseconds
        assertEquals(Duration.ZERO, batches.nextDueIn)
    }

    @Test
    fun `a full batch does not wait`() {
        repeat(9) { assertNull(batches.add(Kind.ALBUM, "album", message(it), updateId = it)) }

        assertEquals(10, assertNotNull(batches.add(Kind.ALBUM, "album", message(9), updateId = 9)).parts.size)
        assertTrue(batches.isEmpty)
    }
}
