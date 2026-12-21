package com.helltar.vusan.telegram.delivery

import com.helltar.vusan.outbox.AgentResult
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.outbox.OutboxItem
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class LongTextTest {

    @Test
    fun `an answer that fits is left as it is`() {
        val result = AgentResult(listOf(OutboxItem(BotOutput.Text("short"), toPrivate = false)), comment = "short too")

        assertSame(result, result.withLongTextsSplit())
    }

    @Test
    fun `a long closing text follows the outputs in pieces, to the chat it was meant for`() {
        val photo = OutboxItem(BotOutput.Photo(ByteArray(1), "a.png"), toPrivate = false)
        val split = AgentResult(listOf(photo), comment = paragraphs(6), commentToPrivate = true).withLongTextsSplit()

        assertNull(split.comment)
        assertSame(photo, split.outputs.first())
        assertEquals(paragraphs(6), split.outputs.drop(1).joinToString("\n\n") { assertIs<BotOutput.Text>(it.output).text })
        assertTrue(split.outputs.drop(1).all { it.toPrivate })
    }

    @Test
    fun `a wall of text becomes one file`() {
        val split = AgentResult(emptyList(), comment = paragraphs(40)).withLongTextsSplit()

        val file = assertIs<BotOutput.Document>(split.outputs.single().output)
        assertContains(file.bytes.decodeToString(), "paragraph 39")
    }

    @Test
    fun `a text already in the chat is not sent again in pieces`() {
        val sent = AgentResult(listOf(OutboxItem(BotOutput.Text(paragraphs(6)), toPrivate = false, delivered = true)), comment = null)

        assertSame(sent, sent.withLongTextsSplit())
    }

    @Test
    fun `a tag open at a cut is closed and opened again`() {
        val code = (1..60).joinToString("\n") { "    line $it" }
        val pieces = "<b>Log</b>\n<pre><code class=\"language-sh\">$code</code></pre>".splitIntoMessages(400)

        assertTrue(pieces.size > 1)
        assertTrue(pieces.all { it.length <= 400 })
        assertTrue(pieces.all { it.countOf("<pre>") == it.countOf("</pre>") && it.countOf("<code") == it.countOf("</code>") })
        assertTrue(pieces.drop(1).all { it.startsWith("<pre><code class=\"language-sh\">    line ") }, "the indentation is content")
        assertEquals("Log\n$code", pieces.joinToString("\n") { it.replace(Regex("<[^>]+>"), "") })
    }

    @Test
    fun `a cut never lands inside a tag, an entity or an emoji`() {
        val link = "<a href=\"https://example.com/a b\">word</a>"
        val spaced = "x".repeat(180) + link + "y".repeat(300)
        val solid = "&amp;".repeat(200)
        val emoji = "a" + "\uD83D\uDE00".repeat(300)

        assertEquals(1, spaced.splitIntoMessages(320).count { "href=\"https://example.com/a b\"" in it && "word</a>" in it })
        assertTrue(solid.splitIntoMessages(300).all { it.replace("&amp;", "").isEmpty() })
        assertTrue(emoji.splitIntoMessages(301).none { it.last().isHighSurrogate() || it.first().isLowSurrogate() })
        assertEquals(emoji, emoji.splitIntoMessages(301).joinToString(""))
    }

    private fun paragraphs(count: Int): String =
        (0 until count).joinToString("\n\n") { "paragraph $it " + "the pump runs and the valve holds ".repeat(28).trim() }

    private fun String.countOf(part: String): Int = split(part).size - 1
}
