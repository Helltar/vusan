package com.helltar.vusan.agent.presence

import com.helltar.vusan.llm.LlmModel
import com.helltar.vusan.llm.Message
import com.helltar.vusan.llm.Part
import com.helltar.vusan.llm.RequestOptions
import com.helltar.vusan.llm.ScriptedLlmClient
import com.helltar.vusan.llm.textReply
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class InitiativeMindTest {

    @Test
    fun `a photo travels as a picture after the number of its line`() = runBlocking {
        val client = ScriptedLlmClient(textReply("""{"action": "silent"}"""))
        val mind = LlmInitiativeMind(client, LlmModel("test", contextWindowTokens = 16_384), RequestOptions(), "calm")
        val input =
            InitiativeInput(
                now = ZonedDateTime.parse("2026-03-02T10:00:00Z"),
                lines = listOf(ChatGlanceLine(2, "09:58", "Alice", "[photo]", fresh = true)),
                saidToday = 0,
                maySpeak = true,
                photos = listOf(GlancePhoto(line = 2, bytes = byteArrayOf(1, 2), mimeType = "image/jpeg")),
            )

        mind.decide(input)

        val parts = assertIs<Message.User>(client.requests.single().messages[1]).parts

        assertEquals(initiativeState(input), assertIs<Part.Text>(parts[0]).text)
        assertEquals("[2]", assertIs<Part.Text>(parts[1]).text)
        assertEquals(listOf<Byte>(1, 2), assertIs<Part.Image>(parts[2]).bytes.toList())
    }

    @Test
    fun `each action is read with what it needs`() {
        assertEquals(
            InitiativeDecision.Silent(why = "two people sorting out a trip"),
            parseInitiativeDecision("""{"action": "silent", "why": "two people sorting out a trip"}"""),
        )

        assertEquals(
            InitiativeDecision.React(target = 3, emoji = "😁"),
            parseInitiativeDecision("""{"action": "react", "target": 3, "emoji": "😁"}"""),
        )

        assertEquals(
            InitiativeDecision.Say(text = "take the ferry", replyTo = 2, why = "they asked the room"),
            parseInitiativeDecision("""{"action":"say","text":"take the ferry","reply_to":2,"why":"they asked the room"}"""),
        )

        assertEquals(
            InitiativeDecision.Sticker(id = 42, replyTo = 3, why = "the joke landed"),
            parseInitiativeDecision("""{"action": "sticker", "id": 42, "reply_to": 3, "why": "the joke landed"}"""),
        )
    }

    @Test
    fun `an act is read with its brief, and is no decision without one`() {
        assertEquals(
            InitiativeDecision.Act(brief = "redraw the photo as a postcard", target = 2, why = "it begs for it"),
            parseInitiativeDecision("""{"action": "act", "brief": "redraw the photo as a postcard", "target": 2, "why": "it begs for it"}"""),
        )
        assertEquals(InitiativeDecision.Act(brief = "look up the ferry times"), parseInitiativeDecision("""{"action": "act", "brief": "look up the ferry times"}"""))
        assertNull(parseInitiativeDecision("""{"action": "act", "brief": " "}"""))
    }

    @Test
    fun `the journal is shown to a look that has one`() {
        fun state(journal: String?) =
            initiativeState(InitiativeInput(ZonedDateTime.parse("2026-03-02T10:00:00Z"), emptyList(), saidToday = 0, maySpeak = true, journal = journal))

        assertTrue("<journal>\n2026-03-01 18:00: read about tide tables\n</journal>" in state("2026-03-01 18:00: read about tide tables"))
        assertFalse("<journal>" in state(null))
    }

    @Test
    fun `a look is told when an act is not open to it`() {
        fun state(mayAct: Boolean) =
            initiativeState(InitiativeInput(ZonedDateTime.parse("2026-03-02T10:00:00Z"), emptyList(), saidToday = 0, maySpeak = true, mayAct = mayAct))

        assertTrue("`act` is not open" in state(mayAct = false))
        assertFalse("`act` is not open" in state(mayAct = true))
    }

    @Test
    fun `a quiet look is told what is open to it, and a look how many turns of its own it had`() {
        val now = ZonedDateTime.parse("2026-03-02T15:00:00Z")
        val quiet =
            initiativeState(
                InitiativeInput(
                    now, emptyList(), saidToday = 1, maySpeak = false, mayAct = true,
                    ownTurnsToday = 0, quietSince = ZonedDateTime.parse("2026-03-02T11:40:00Z"),
                ),
            )
        val after =
            initiativeState(
                InitiativeInput(
                    now, emptyList(), saidToday = 1, maySpeak = true, mayAct = true,
                    ownTurnsToday = 1, lastOwnTurnAt = ZonedDateTime.parse("2026-03-02T12:05:00Z"),
                ),
            )
        val withoutTurns = initiativeState(InitiativeInput(now, emptyList(), saidToday = 0, maySpeak = true))
        val sinceLastEvening =
            initiativeState(
                InitiativeInput(
                    now, emptyList(), saidToday = 0, maySpeak = false, mayAct = true,
                    ownTurnsToday = 0, quietSince = ZonedDateTime.parse("2026-03-01T20:53:00Z"),
                ),
            )

        assertTrue("quiet since 11:40: only `act` and `silent` are open" in quiet, quiet)
        assertFalse("only `silent` and `react`" in quiet, quiet)
        assertTrue("Turns of your own today: 0." in quiet, quiet)
        assertTrue("Turns of your own today: 1, the last at 12:05." in after, after)
        assertFalse("Turns of your own" in withoutTurns, withoutTurns)
        assertTrue("quiet since yesterday at 20:53:" in sinceLastEvening, sinceLastEvening)
    }

    @Test
    fun `a decision wrapped in a code fence or in prose is still read`() {
        val answer = """
            Here you go:
            ```json
            {"action": "say", "text": "take the ferry"}
            ```
        """.trimIndent()

        assertEquals(InitiativeDecision.Say(text = "take the ferry"), parseInitiativeDecision(answer))
    }

    @Test
    fun `an answer missing what its action needs is no decision`() {
        assertNull(parseInitiativeDecision("""{"action": "react", "emoji": "😁"}"""))
        assertNull(parseInitiativeDecision("""{"action": "react", "target": 3}"""))
        assertNull(parseInitiativeDecision("""{"action": "say", "text": "  "}"""))
        assertNull(parseInitiativeDecision("""{"action": "sticker", "reply_to": 2}"""))
        assertNull(parseInitiativeDecision("""{"action": "sing", "text": "la"}"""))
        assertNull(parseInitiativeDecision("""{"action": "say", "text": "unterminated"""))
        assertNull(parseInitiativeDecision("nothing to add"))
    }

    @Test
    fun `new lines follow the separator and only numbered ones can be pointed at`() {
        val rendered =
            renderGlance(
                listOf(
                    ChatGlanceLine(number = null, time = "11:58", author = "alice", content = "ferry or bridge", fresh = false),
                    ChatGlanceLine(number = null, time = "11:59", author = "you", content = "ferry", fresh = false),
                    ChatGlanceLine(number = 1, time = "12:14", author = "bob", content = "bridge is closed", fresh = true),
                ),
            )

        assertEquals(
            """
            11:58 alice: ferry or bridge
            11:59 you: ferry
            --- new since you were last here ---
            [1] 12:14 bob: bridge is closed
            """.trimIndent(),
            rendered,
        )
    }

    @Test
    fun `a spent day is stated and an open one is not`() {
        val open = initiativeState(input(maySpeak = true))
        val spent = initiativeState(input(maySpeak = false))

        assertFalse("only `silent` and `react`" in open)
        assertTrue("only `silent` and `react`" in spent)
    }

    @Test
    fun `the diary and the quiet people appear only when there are any`() {
        val bare = initiativeState(input())
        val full = initiativeState(input(diary = "2026-10-03: the ferry won", quietLately = listOf("carol — last wrote 5 days ago")))

        assertFalse("<diary>" in bare)
        assertFalse("<quiet_lately>" in bare)
        assertTrue("<diary>\n2026-10-03: the ferry won\n</diary>" in full)
        assertTrue("<quiet_lately>\ncarol — last wrote 5 days ago\n</quiet_lately>" in full)
    }

    @Test
    fun `the sticker shortlist appears as the catalog wrote it, only when the chat has one`() {
        val block = "<sticker_catalog>\n#3 penguin waving\n</sticker_catalog>"

        assertFalse("<sticker_catalog>" in initiativeState(input()))
        assertTrue(block in initiativeState(input(stickerCatalog = block)))
    }

    private fun input(
        maySpeak: Boolean = true,
        diary: String? = null,
        quietLately: List<String> = emptyList(),
        stickerCatalog: String? = null,
    ) =
        InitiativeInput(
            now = ZonedDateTime.parse("2026-10-04T12:15:00Z"),
            lines = listOf(ChatGlanceLine(1, "12:14", "bob", "bridge is closed", fresh = true)),
            saidToday = 1,
            maySpeak = maySpeak,
            diary = diary,
            quietLately = quietLately,
            stickerCatalog = stickerCatalog,
        )
}
