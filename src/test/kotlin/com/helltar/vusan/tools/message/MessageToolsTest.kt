package com.helltar.vusan.tools.message

import com.helltar.vusan.outbox.hasQueuedOutput
import com.helltar.vusan.tools.TurnNarrator
import com.helltar.vusan.outbox.BotOutput
import com.helltar.vusan.outbox.BotOutbox
import com.helltar.vusan.tools.toolFailure
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class MessageToolsTest {

    @Test
    fun `sendMessage enqueues trimmed text`() = runBlocking {
        val outbox = BotOutbox()
        val tools = MessageTools(outbox)

        val result = tools.sendMessage("   Hello, world!   ")

        assertTrue(result.startsWith("Queued"))
        val text = assertIs<BotOutput.Text>(outbox.pending.single().output)
        assertEquals("Hello, world!", text.text)
    }

    // an announcement reaches the chat now and is recorded, so history and the group transcript still carry
    // it.
    @Test
    fun `sendMessage answers the message it is told to`() = runBlocking {
        val outbox = BotOutbox()

        val result = MessageTools(outbox).sendMessage("this one", replyTo = 40)

        assertEquals(40, outbox.pending.single().replyTo)
        assertTrue(result.startsWith("Queued as a reply to message 40:"), result)

        // a message of the group is not in the private chat
        outbox.useDirectMessages()
        assertTrue(MessageTools(outbox).sendMessage("in private", replyTo = 40).startsWith("Queued:"))
    }

    @Test
    fun `announcePlan goes out through the live status and is recorded as delivered`() = runBlocking {
        val outbox = BotOutbox()
        val narrator = RecordingNarrator(reaches = true)

        val result = MessageTools(outbox, narrator).announcePlan("  I will build the game  ")

        assertTrue(result.startsWith("Sent"))
        assertEquals(listOf("I will build the game"), narrator.said)

        val item = outbox.pending.single()

        assertTrue(item.delivered)
        assertEquals("I will build the game", assertIs<BotOutput.Text>(item.output).text)
    }

    // nobody watches a scheduled run, so the words travel with the answer instead of being dropped.
    @Test
    fun `announcePlan falls back to the queue when no one is watching`() = runBlocking {
        val outbox = BotOutbox()

        val result = MessageTools(outbox, narrator = null).announcePlan("I will build the game")

        assertTrue(result.contains("queued"))

        val item = outbox.pending.single()

        assertFalse(item.delivered)
        assertEquals("I will build the game", assertIs<BotOutput.Text>(item.output).text)
    }

    // the first announcement is what the user read; a second would rewrite it, and history would claim two
    // messages where the chat shows one.
    @Test
    fun `announcePlan refuses to announce twice`() = runBlocking {
        val outbox = BotOutbox()
        val narrator = RecordingNarrator(reaches = true)
        val tools = MessageTools(outbox, narrator)

        tools.announcePlan("I will build the game")
        val result = tools.announcePlan("actually, I will draw a picture")

        assertTrue(result.startsWith("You have already announced"))
        assertEquals(listOf("I will build the game"), narrator.said)
        assertEquals(1, outbox.pending.size)
    }

    @Test
    fun `announcePlan refuses empty text`() = runBlocking<Unit> {
        toolFailure { MessageTools(BotOutbox(), RecordingNarrator(reaches = true)).announcePlan("   ") }
    }

    @Test
    fun `staySilent declares the turn's silence with its reason`() = runBlocking {
        val outbox = BotOutbox()

        val result = MessageTools(outbox).staySilent("  asked to be quiet  ")

        assertTrue(result.startsWith("Nothing was sent"), result)
        assertEquals("asked to be quiet", outbox.silence)
        assertTrue(outbox.pending.isEmpty())
    }

    // silence is an answer only where there is no other: once something is on its way the turn finishes with
    // that, and history records the call as a mistake
    @Test
    fun `staySilent is refused once a message is queued`() = runBlocking {
        val outbox = BotOutbox()
        val tools = MessageTools(outbox)
        tools.sendMessage("here it is")

        val message = toolFailure { tools.staySilent("changed my mind") }

        assertTrue("no longer open" in message, message)
        assertEquals(null, outbox.silence)
        assertEquals(1, outbox.pending.size)
    }

    @Test
    fun `staySilent needs a reason`() = runBlocking<Unit> {
        toolFailure { MessageTools(BotOutbox()).staySilent("   ") }
    }

    @Test
    fun `sendMessage coalesces consecutive small messages into one bubble`() = runBlocking {
        val outbox = BotOutbox()
        val tools = MessageTools(outbox)

        tools.sendMessage("first")
        tools.sendMessage("second")
        tools.sendMessage("third")

        val text = assertIs<BotOutput.Text>(outbox.pending.single().output)
        assertEquals("first\n\nsecond\n\nthird", text.text)
    }

    @Test
    fun `sendMessage caps full-size bubbles per turn`() = runBlocking {
        val outbox = BotOutbox()
        val tools = MessageTools(outbox)

        // full-size messages cannot coalesce, so each takes its own bubble up to the cap.
        val fullSize = "a".repeat(BotOutbox.MAX_TEXT_MESSAGE_CHARS)
        repeat(BotOutbox.MAX_TEXT_MESSAGES) {
            assertTrue(tools.sendMessage(fullSize).startsWith("Queued"))
        }

        val overflow = tools.sendMessage(fullSize)

        assertTrue(overflow.startsWith("Message limit reached"))
        assertEquals(
            BotOutbox.MAX_TEXT_MESSAGES,
            outbox.pending.count { it.output is BotOutput.Text },
        )
    }

    @Test
    fun `sendRichMessage enqueues a trimmed rich message`() = runBlocking {
        val outbox = BotOutbox()
        val tools = MessageTools(outbox)

        val result = tools.sendRichMessage("  # Title\n\n- one\n- two  ")

        assertTrue(result.startsWith("Queued"))
        val rich = assertIs<BotOutput.RichMessage>(outbox.pending.single().output)
        assertEquals("# Title\n\n- one\n- two", rich.markdown)
    }

    @Test
    fun `sendRichMessage shares the bubble budget with plain text`() = runBlocking {
        val outbox = BotOutbox()
        val tools = MessageTools(outbox)

        val fullSize = "a".repeat(BotOutbox.MAX_TEXT_MESSAGE_CHARS)
        repeat(BotOutbox.MAX_TEXT_MESSAGES) {
            assertTrue(tools.sendMessage(fullSize).startsWith("Queued"))
        }

        assertTrue(tools.sendRichMessage("# late").startsWith("Message limit reached"))
        assertTrue(outbox.pending.none { it.output is BotOutput.RichMessage })
    }

    @Test
    fun `sendRichMessage rejects blank markdown`() = runBlocking {
        val outbox = BotOutbox()
        val tools = MessageTools(outbox)

        val message = toolFailure { tools.sendRichMessage("   ") }

        assertEquals("Tool failed: Rich message must not be empty", message)
        assertTrue(outbox.pending.isEmpty())
    }

    @Test
    fun `sendMessage rejects blank text`() = runBlocking {
        val outbox = BotOutbox()
        val tools = MessageTools(outbox)

        val message = toolFailure { tools.sendMessage("   ") }

        assertEquals("Tool failed: Message text must not be empty", message)
        assertTrue(outbox.pending.isEmpty())
    }

    @Test
    fun `replyInPrivateMessages routes subsequent messages to private chat`() = runBlocking {
        val outbox = BotOutbox()
        val tools = MessageTools(outbox)

        tools.replyInPrivateMessages()
        tools.sendMessage("secret")

        val item = outbox.pending.single()
        assertIs<BotOutput.Text>(item.output)
        assertTrue(item.toPrivate)
        assertTrue(outbox.redirectToPrivate)
    }

    // an interim message is an answer already given: in the chat now, recorded in history, not a promise
    // leaving the turn owing a delivery
    @Test
    fun `sendMessageNow goes out through the live chat and counts as delivered`() = runBlocking {
        val outbox = BotOutbox()
        val narrator = RecordingNarrator(reaches = true)

        val result = MessageTools(outbox, narrator).sendMessageNow("  First version is up  ")

        assertTrue(result.startsWith("Sent"))
        assertEquals(listOf("First version is up"), narrator.sent)

        val item = outbox.pending.single()

        assertTrue(item.delivered)
        assertFalse(item.announcement)
        assertTrue(outbox.hasAnswered)
        assertFalse(outbox.hasQueuedOutput, "nothing is left to send")
        assertFalse(outbox.hasAnnounced, "an interim message is not the plan")
        assertEquals("First version is up", assertIs<BotOutput.Text>(item.output).text)
    }

    @Test
    fun `sendMessageNow queues the text when nobody is watching, and is rationed`() = runBlocking {
        val queued = MessageTools(BotOutbox(), narrator = null).sendMessageNow("First version is up")
        assertTrue(queued.contains("queued"))

        val outbox = BotOutbox()
        val tools = MessageTools(outbox, RecordingNarrator(reaches = true))

        repeat(3) { assertTrue(tools.sendMessageNow("step $it").startsWith("Sent")) }

        assertTrue(tools.sendMessageNow("step 4").contains("already sent"))
        assertEquals(3, outbox.pending.size)
    }

    // the live status is in the turn's chat; a reply the user wants in private goes there with the rest
    // instead of surfacing in the group
    @Test
    fun `a reply routed to private messages keeps the plan and interim messages out of the chat`() = runBlocking {
        val outbox = BotOutbox()
        val narrator = RecordingNarrator(reaches = true)
        val tools = MessageTools(outbox, narrator)

        tools.replyInPrivateMessages()

        assertTrue(tools.announcePlan("compiling your report").contains("private chat"))
        assertTrue(tools.sendMessageNow("the first page").contains("private chat"))

        assertTrue(narrator.said.isEmpty())
        assertTrue(narrator.sent.isEmpty())
        // queued text coalesces into one private message carrying both
        val queued = assertIs<BotOutput.Text>(outbox.pending.single().output).text
        assertTrue(outbox.pending.single().toPrivate && !outbox.pending.single().delivered)
        assertTrue("compiling your report" in queued && "the first page" in queued)
    }

    // a full queue must refuse the words, never leak them into the chat
    @Test
    fun `a private reply whose queue is full refuses the plan and the interim message outright`() = runBlocking {
        val outbox = BotOutbox()
        val narrator = RecordingNarrator(reaches = true)
        val tools = MessageTools(outbox, narrator)

        tools.replyInPrivateMessages()
        repeat(BotOutbox.MAX_TEXT_MESSAGES) { assertTrue(outbox.enqueueRichMessage("# part $it")) }

        assertTrue(tools.announcePlan("compiling your report").startsWith("Message limit reached"))
        assertTrue(tools.sendMessageNow("the first page").startsWith("Message limit reached"))

        assertTrue(narrator.said.isEmpty())
        assertTrue(narrator.sent.isEmpty())
        assertEquals(BotOutbox.MAX_TEXT_MESSAGES, outbox.pending.size)
    }

    @Test
    fun `announcePlan is still allowed after an interim message`() = runBlocking {
        val outbox = BotOutbox()
        val tools = MessageTools(outbox, RecordingNarrator(reaches = true))

        tools.sendMessageNow("a finding")

        assertTrue(tools.announcePlan("now the build").startsWith("Sent"))
        assertTrue(outbox.hasAnnounced)
    }

    private class RecordingNarrator(private val reaches: Boolean) : TurnNarrator {

        val said = mutableListOf<String>()
        val sent = mutableListOf<String>()

        override suspend fun say(text: String): Boolean {
            if (reaches) said += text

            return reaches
        }

        override suspend fun send(text: String): Boolean {
            if (reaches) sent += text

            return reaches
        }
    }
}
