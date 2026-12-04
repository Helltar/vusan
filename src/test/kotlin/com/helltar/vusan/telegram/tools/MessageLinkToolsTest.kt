package com.helltar.vusan.telegram.tools

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MessageLinkToolsTest {

    @Test
    fun `a private supergroup links by its number without the -100`() {
        assertEquals("https://t.me/c/1234567890/42", messageLink(null, -1001234567890, null, 42))
    }

    @Test
    fun `a public group links by its username, which opens for anyone`() {
        assertEquals("https://t.me/weekend_plans/42", messageLink("weekend_plans", -1001234567890, null, 42))
    }

    @Test
    fun `a message in a forum topic carries the topic between chat and message`() {
        assertEquals("https://t.me/c/1234567890/7/42", messageLink(null, -1001234567890, "7", 42))
    }

    @Test
    fun `a basic group has no message links`() {
        assertContains(assertFailsWith<IllegalArgumentException> { messageLink(null, -4012345, null, 42) }.message.orEmpty(), "supergroup")
    }
}
