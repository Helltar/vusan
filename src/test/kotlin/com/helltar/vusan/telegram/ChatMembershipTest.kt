package com.helltar.vusan.telegram

import com.helltar.vusan.request.testChat
import com.helltar.vusan.request.testUser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import org.telegram.telegrambots.meta.api.objects.chatmember.ChatMember
import tools.jackson.databind.json.JsonMapper

class ChatMembershipTest {

    private val mapper = JsonMapper()

    private fun member(fields: String): ChatMember =
        mapper.readValue("""{"user": {"id": 5, "is_bot": false, "first_name": "Ada"}, $fields}""", ChatMember::class.java)

    private fun hasLeft(answer: () -> Any): Boolean =
        runBlocking { ChatProfiles(recordingTelegramClient(mutableListOf()) { answer() }, botId = 1).hasLeft(testChat(-100), testUser(5)) }

    @Test
    fun `only what telegram says is a leave counts as one`() {
        assertEquals(true, hasLeft { member(""""status": "left"""") })
        assertEquals(true, hasLeft { member(""""status": "kicked", "until_date": 0""") })
        assertEquals(true, hasLeft { member(""""status": "restricted", "is_member": false""") })
        assertEquals(false, hasLeft { member(""""status": "restricted", "is_member": true""") })
        assertEquals(false, hasLeft { member(""""status": "member"""") })
        assertEquals(false, hasLeft { error("telegram is out") })
    }
}
