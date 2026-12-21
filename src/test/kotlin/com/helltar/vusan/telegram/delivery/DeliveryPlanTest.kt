package com.helltar.vusan.telegram.delivery

import com.helltar.vusan.outbox.AgentResult
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.outbox.OutboxItem
import com.helltar.vusan.telegram.delivery.DeliveryPlan.Companion.COMMENT_INDEX
import kotlin.test.Test
import kotlin.test.assertEquals

class DeliveryPlanTest {

    private val photo = BotOutput.Photo(ByteArray(1), "a.png")
    private val sticker = BotOutput.Sticker("file-id", catalogId = 1)

    @Test
    fun `one photo takes the comment as its caption, with the ping and the button`() {
        assertEquals(DeliveryPlan(captionIndex = 1, pingIndex = 1, keyboardIndex = 1), plan("done", sticker, photo))
    }

    @Test
    fun `two photos leave the comment to go alone, last`() {
        assertEquals(DeliveryPlan(captionIndex = null, pingIndex = COMMENT_INDEX, keyboardIndex = COMMENT_INDEX), plan("done", photo, photo))
    }

    @Test
    fun `without a comment the first text is pinged and the last message takes the button`() {
        assertEquals(DeliveryPlan(captionIndex = null, pingIndex = 0, keyboardIndex = 1), plan(null, BotOutput.Text("one"), photo, sticker))
    }

    @Test
    fun `a ping with no words to ride on leaves the button to the message that carries it`() {
        assertEquals(DeliveryPlan(captionIndex = null, pingIndex = null, keyboardIndex = null), plan(null, photo))
    }

    @Test
    fun `words for the private chat do not ride on the chat's photo`() {
        val result = AgentResult(listOf(OutboxItem(photo, toPrivate = false)), comment = "for you", commentToPrivate = true)

        assertEquals(DeliveryPlan(captionIndex = null, pingIndex = null, keyboardIndex = 0), DeliveryPlan.of(result, tagged = true, pings = false))
    }

    private fun plan(comment: String?, vararg outputs: BotOutput): DeliveryPlan =
        DeliveryPlan.of(AgentResult(outputs.map { OutboxItem(it, toPrivate = false) }, comment), tagged = true, pings = true)
}
