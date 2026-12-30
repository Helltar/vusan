package com.helltar.vusan.telegram

import com.helltar.vusan.request.testChat
import com.helltar.vusan.request.testUser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import org.telegram.telegrambots.meta.api.objects.chat.ChatFullInfo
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

    private fun canPost(membership: String, membersMayWrite: Boolean = true): Boolean {
        val chat =
            mapper.readValue(
                """{"id": -100, "type": "supergroup", "permissions": {"can_send_messages": $membersMayWrite}}""",
                ChatFullInfo::class.java,
            )
        val client = recordingTelegramClient(mutableListOf()) { if (it.equals("getChat", ignoreCase = true)) chat else member(membership) }

        return runBlocking { ChatProfiles(client, botId = 1).canPost(testChat(-100)) }
    }

    @Test
    fun `the bot may write where neither its membership nor the group's permissions refuse it`() {
        assertEquals(true, canPost(""""status": "member""""))
        assertEquals(false, canPost(""""status": "member"""", membersMayWrite = false))
        assertEquals(true, canPost(""""status": "administrator"""", membersMayWrite = false))
        assertEquals(true, canPost(""""status": "restricted", "is_member": true, "can_send_messages": true"""))
        assertEquals(false, canPost(""""status": "restricted", "is_member": true, "can_send_messages": false"""))
        assertEquals(false, canPost(""""status": "left""""))
    }

    @Test
    fun `an unanswered question is no leave to write`() {
        val client = recordingTelegramClient(mutableListOf()) { error("telegram is out") }

        assertEquals(false, runBlocking { ChatProfiles(client, botId = 1).canPost(testChat(-100)) })
    }
}
