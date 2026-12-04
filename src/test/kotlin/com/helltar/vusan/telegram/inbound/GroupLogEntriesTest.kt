package com.helltar.vusan.telegram.inbound

import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import com.helltar.vusan.request.testChat
import com.helltar.vusan.agent.grouplog.GroupLogEntry
import com.helltar.vusan.request.AttachedFileKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.helltar.vusan.telegram.SentPoll
import org.telegram.telegrambots.meta.api.objects.message.Message
import org.telegram.telegrambots.meta.api.objects.polls.PollAnswer

class GroupLogEntriesTest {

    private val mapper = JsonMapper()

    private val quiz = SentPoll(chatId = -100L, options = listOf("Lviv", "Kyiv"), correctOptionIndex = 1)

    @Test
    fun `a text message keeps its sender, text and telegram timestamp`() {
        val entry =
            assertNotNull(
                message(
                    """"text": "hello everyone",
                    "from": {"id": 7, "is_bot": false, "first_name": "Olena", "last_name": "Petrenko", "username": "olena"}""",
                ).toGroupLogEntry(),
            )

        assertEquals(testChat(-100), entry.chat)
        assertEquals("1", entry.messageId)
        assertEquals("text", entry.kind)
        assertEquals("hello everyone", entry.text)
        assertEquals("7", entry.senderId)
        assertEquals("olena", entry.senderUsername)
        assertEquals("Olena Petrenko", entry.senderName)
        assertEquals(Instant.ofEpochSecond(1_774_000_000L), entry.sentAt)
    }

    @Test
    fun `a forward from a channel names the channel and is capped harder than plain text`() {
        val long = "p".repeat(3_000)
        val entry =
            assertNotNull(
                message(
                    """"text": "$long",
                    "forward_origin": {"type": "channel", "date": 1774000000,
                        "chat": {"id": -1001, "type": "channel", "title": "BBC News"}, "message_id": 5}""",
                ).toGroupLogEntry(),
            )

        assertEquals("BBC News", entry.forwardFrom)
        assertTrue(entry.text!!.length <= 1_000, "a forwarded post must be capped tighter than typed text")
    }

    @Test
    fun `every forward origin variant resolves to a label`() {
        assertEquals(
            "BBC News",
            message(
                """"text": "x", "forward_origin": {"type": "channel", "date": 1, "message_id": 5,
                "chat": {"id": -1001, "type": "channel", "title": "BBC News"}}""",
            ).forwardOriginLabel(),
        )

        assertEquals(
            "Some Group",
            message(
                """"text": "x", "forward_origin": {"type": "chat", "date": 1,
                "sender_chat": {"id": -1002, "type": "supergroup", "title": "Some Group"}}""",
            ).forwardOriginLabel(),
        )

        assertEquals(
            "Serhii Koval",
            message(
                """"text": "x", "forward_origin": {"type": "user", "date": 1,
                "sender_user": {"id": 9, "is_bot": false, "first_name": "Serhii", "last_name": "Koval"}}""",
            ).forwardOriginLabel(),
        )

        assertEquals(
            "Anonymous",
            message(
                """"text": "x", "forward_origin": {"type": "hidden_user", "date": 1, "sender_user_name": "Anonymous"}""",
            ).forwardOriginLabel(),
        )
    }

    @Test
    fun `a message that is not a forward has no origin label`() {
        assertNull(message(""""text": "just typing"""").forwardOriginLabel())
    }

    @Test
    fun `media becomes a kind and a short descriptor, never a file id`() {
        val sticker =
            assertNotNull(
                message(
                    """"sticker": {"file_id": "abc", "file_unique_id": "u", "type": "regular",
                    "width": 512, "height": 512, "is_animated": false, "is_video": false,
                    "emoji": "😂", "set_name": "HotCat"}""",
                ).toGroupLogEntry(),
            )

        assertEquals("sticker", sticker.kind)
        assertEquals("😂 HotCat", sticker.descriptor)
        assertNull(sticker.text)

        val voice =
            assertNotNull(
                message(""""voice": {"file_id": "abc", "file_unique_id": "u", "duration": 74}""").toGroupLogEntry(),
            )

        assertEquals("voice", voice.kind)
        assertEquals("1:14", voice.descriptor)

        val document =
            assertNotNull(
                message(
                    """"document": {"file_id": "abc", "file_unique_id": "u", "file_name": "report.pdf"}""",
                ).toGroupLogEntry(),
            )

        assertEquals("document", document.kind)
        assertEquals("report.pdf", document.descriptor)

        assertTrue(
            listOf(sticker, voice, document).none { it.descriptor?.contains("abc") == true },
            "file ids must never reach the transcript",
        )
    }

    @Test
    fun `a captioned photo keeps the caption as its text`() {
        val entry =
            assertNotNull(
                message(
                    """"caption": "there it is",
                    "photo": [{"file_id": "abc", "file_unique_id": "u", "width": 90, "height": 60}]""",
                ).toGroupLogEntry(),
            )

        assertEquals("photo", entry.kind)
        assertEquals("there it is", entry.text)
    }

    @Test
    fun `a long duration renders with hours`() {
        val entry =
            assertNotNull(
                message(
                    """"audio": {"file_id": "abc", "file_unique_id": "u", "duration": 3723}""",
                ).toGroupLogEntry(),
            )

        assertEquals("1:02:03", entry.descriptor)
    }

    @Test
    fun `a reply records what it answers`() {
        val entry =
            assertNotNull(
                message(
                    """"text": "agreed", "reply_to_message": {"message_id": 40, "date": 1774000000,
                    "chat": {"id": -100, "type": "supergroup"}}""",
                ).toGroupLogEntry(),
            )

        assertEquals("40", entry.replyToMessageId)
    }

    @Test
    fun `a service message with neither text nor media is not recorded`() {
        assertNull(message(""""group_chat_created": true""").toGroupLogEntry())
    }

    @Test
    fun `a member who joins by themselves is the sender of the line`() {
        val entry = assertNotNull(message(""""from": $OLENA, "new_chat_members": [$OLENA]""").toGroupLogEntry())

        assertEquals("joined", entry.kind)
        assertEquals("olena", entry.senderUsername)
        assertNull(entry.text)
    }

    @Test
    fun `a member added or removed by someone else is named under the one who did it`() {
        val added = assertNotNull(message(""""from": $PETRO, "new_chat_members": [$OLENA]""").toGroupLogEntry())
        val removed = assertNotNull(message(""""from": $PETRO, "left_chat_member": $OLENA""").toGroupLogEntry())
        val left = assertNotNull(message(""""from": $OLENA, "left_chat_member": $OLENA""").toGroupLogEntry())

        assertEquals("added" to "Olena Petrenko @olena", added.kind to added.text)
        assertEquals("removed" to "Olena Petrenko @olena", removed.kind to removed.text)
        assertEquals("petro", removed.senderUsername)
        assertEquals("left" to null, left.kind to left.text)
    }

    @Test
    fun `a pin points at the pinned message and carries its words`() {
        val entry =
            assertNotNull(
                message(
                    """"from": $PETRO, "pinned_message": {"message_id": 40, "date": 1774000000,
                    "chat": {"id": -100, "type": "supergroup"}, "text": "meet at noon"}""",
                ).toGroupLogEntry(),
            )

        assertEquals("pinned", entry.kind)
        assertEquals("40", entry.replyToMessageId)
        assertEquals("meet at noon", entry.text)
    }

    @Test
    fun `a new chat title and a new topic are recorded by name`() {
        val title = assertNotNull(message(""""from": $PETRO, "new_chat_title": "Weekend plans"""").toGroupLogEntry())
        val topic =
            assertNotNull(
                message(
                    """"from": $PETRO, "message_thread_id": 1, "is_topic_message": true,
                    "forum_topic_created": {"name": "Trips", "icon_color": 7322096}""",
                ).toGroupLogEntry(),
            )

        assertEquals("renamed the chat" to "Weekend plans", title.kind to title.text)
        assertEquals(GroupLogEntry.TOPIC_CREATED_KIND to "Trips", topic.kind to topic.text)
        assertEquals("1", topic.threadId)
    }

    @Test
    fun `a message keeps its forum topic but not a reply chain's id`() {
        val inTopic = assertNotNull(message(""""text": "hi", "message_thread_id": 12, "is_topic_message": true""").toGroupLogEntry())
        val inChain = assertNotNull(message(""""text": "hi", "message_thread_id": 12""").toGroupLogEntry())

        assertEquals("12", inTopic.threadId)
        assertNull(inChain.threadId)
    }

    @Test
    fun `a link hidden behind words keeps its address after them`() {
        val entry =
            assertNotNull(
                message(
                    """"text": "the hotel is here, book soon",
                    "entities": [{"type": "text_link", "offset": 13, "length": 4, "url": "https://example.com/rooms"}]""",
                ).toGroupLogEntry(),
            )

        assertEquals("the hotel is here (https://example.com/rooms), book soon", entry.text)
    }

    @Test
    fun `a captioned photo keeps the address of a link in its caption`() {
        val entry =
            assertNotNull(
                message(
                    """"photo": [{"file_id": "f", "file_unique_id": "u", "width": 1, "height": 1}],
                    "caption": "map", "caption_entities": [{"type": "text_link", "offset": 0, "length": 3, "url": "https://example.com/map"}]""",
                ).toGroupLogEntry(),
            )

        assertEquals("map (https://example.com/map)", entry.text)
    }

    @Test
    fun `a voice message keeps the way to fetch its file again, and a text message keeps none`() {
        val voice =
            assertNotNull(
                message(""""voice": {"file_id": "voice-id", "file_unique_id": "v1", "duration": 14, "mime_type": "audio/ogg", "file_size": 2048}""")
                    .toGroupLogEntry(),
            )
        val text = assertNotNull(message(""""text": "hello"""").toGroupLogEntry())

        assertEquals(
            LoggedMedia("voice-id", "voice-v1.ogg", AttachedFileKind.OTHER, "audio/ogg", 2048),
            LoggedMedia.decodeOrNull(assertNotNull(voice.media)),
        )
        assertNull(text.media)
    }

    @Test
    fun `a photo keeps its largest size and a video note its length and preview`() {
        val photo =
            message(
                """"photo": [{"file_id": "small", "file_unique_id": "p1", "width": 90, "height": 90, "file_size": 100},
                {"file_id": "large", "file_unique_id": "p2", "width": 1280, "height": 1280, "file_size": 90000}]""",
            ).loggedMediaOrNull()
        val note =
            message(
                """"video_note": {"file_id": "note-id", "file_unique_id": "n1", "length": 240, "duration": 31,
                "thumbnail": {"file_id": "thumb-id", "file_unique_id": "t1", "width": 90, "height": 90}}""",
            ).loggedMediaOrNull()

        assertEquals("large" to AttachedFileKind.IMAGE, photo?.fileId to photo?.kind)
        assertEquals(LoggedMedia("note-id", "video-note-n1.mp4", AttachedFileKind.VIDEO, "video/mp4", null, 31, "thumb-id"), note)
    }

    @Test
    fun `a document is kept as the kind its name says and a still sticker as a picture`() {
        val document =
            message(""""document": {"file_id": "doc-id", "file_unique_id": "d1", "file_name": "plan.pdf", "mime_type": "application/pdf"}""")
                .loggedMediaOrNull()
        val sticker =
            message(
                """"sticker": {"file_id": "st-id", "file_unique_id": "s1", "type": "regular", "width": 512, "height": 512,
                "is_animated": false, "is_video": false}""",
            ).loggedMediaOrNull()

        assertEquals("plan.pdf" to AttachedFileKind.OTHER, document?.name to document?.kind)
        assertEquals("sticker-s1.webp" to AttachedFileKind.IMAGE, sticker?.name to sticker?.kind)
    }

    @Test
    fun `a record that cannot be read is no file rather than an error`() {
        assertNull(LoggedMedia.decodeOrNull("not json"))
        assertEquals("id", LoggedMedia.decodeOrNull("""{"f": "id", "n": "a.ogg", "k": "OTHER", "x": 1}""")?.fileId)
    }

    // `date` must stay non-zero: the bot api models a zero date as InaccessibleMessage.
    @Test
    fun `a vote on a quiz says who answered what, and whether it was right`() {
        val entry =
            assertNotNull(
                pollAnswer(""""option_ids": [1]""").toGroupLogEntry(quiz),
            )

        assertEquals(testChat(-100), entry.chat)
        assertEquals("poll answer", entry.kind)
        assertEquals("answered: Kyiv (correct)", entry.text)
        assertEquals("7", entry.senderId)
        assertEquals("olena", entry.senderUsername)
        assertEquals("Olena Petrenko", entry.senderName)
        // a vote is not a message: nothing replies to it and it has no id.
        assertNull(entry.messageId)
    }

    @Test
    fun `a wrong quiz answer is recorded as one`() {
        val entry = assertNotNull(pollAnswer(""""option_ids": [0]""").toGroupLogEntry(quiz))

        assertEquals("answered: Lviv (wrong)", entry.text)
    }

    @Test
    fun `an ordinary poll has no right answer to judge`() {
        val poll = SentPoll(chatId = -100L, options = listOf("Tea", "Coffee"), correctOptionIndex = null)
        val entry = assertNotNull(pollAnswer(""""option_ids": [1]""").toGroupLogEntry(poll))

        assertEquals("answered: Coffee", entry.text)
    }

    @Test
    fun `a multiple-choice vote names every option picked`() {
        val poll = SentPoll(chatId = -100L, options = listOf("Tea", "Coffee", "Water"), correctOptionIndex = null)
        val entry = assertNotNull(pollAnswer(""""option_ids": [0, 2]""").toGroupLogEntry(poll))

        assertEquals("answered: Tea, Water", entry.text)
    }

    // telegram sends a retraction as an answer with nothing chosen; otherwise the transcript would show an
    // answer of silence.
    @Test
    fun `a retracted vote is not an answer`() {
        assertNull(pollAnswer(""""option_ids": []""").toGroupLogEntry(quiz))
    }

    @Test
    fun `an anonymous vote names nobody and is left out`() {
        val answer =
            mapper.readValue(
                """{"poll_id": "p1", "option_ids": [1], "voter_chat": {"id": -100, "type": "supergroup"}}""",
                PollAnswer::class.java,
            )

        assertNull(answer.toGroupLogEntry(quiz))
    }

    private fun pollAnswer(fields: String): PollAnswer =
        mapper.readValue(
            """{"poll_id": "p1", "user": {"id": 7, "is_bot": false, "first_name": "Olena", "last_name": "Petrenko", "username": "olena"}, ${fields.trim()}}""",
            PollAnswer::class.java,
        )

    private fun message(fields: String): Message =
        mapper.readValue(
            """{"message_id": 1, "date": 1774000000, "chat": {"id": -100, "type": "supergroup"}, ${fields.trim()}}""",
            Message::class.java,
        )

    private companion object {
        const val OLENA = """{"id": 7, "is_bot": false, "first_name": "Olena", "last_name": "Petrenko", "username": "olena"}"""
        const val PETRO = """{"id": 9, "is_bot": false, "first_name": "Petro", "username": "petro"}"""
    }
}
