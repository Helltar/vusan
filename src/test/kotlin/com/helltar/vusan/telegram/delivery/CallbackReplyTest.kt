package com.helltar.vusan.telegram.delivery

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient
import org.telegram.telegrambots.meta.TelegramUrl
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException

// the real client parses the answer, so these see what a press's reply meets on the wire
class CallbackReplyTest {

    @Test
    fun `a reply answered with the message telegram sent counts as sent`() = runBlocking {
        val bodies = mutableListOf<String>()

        withBotApi(SENT_MESSAGE, bodies) { client ->
            sendCallbackReply(client, "query-1", "Your tasks", parseMode = null)
        }

        val body = bodies.single()
        assertTrue(body.contains(""""callback_query_id":"query-1""""), body)
        assertFalse(body.contains("receiver_user_id"), body)
    }

    @Test
    fun `a reply answered with a bare success counts as sent`() = runBlocking {
        withBotApi("""{"ok":true,"result":true}""") { client ->
            sendCallbackReply(client, "query-1", "Your tasks", parseMode = null)
        }
    }

    @Test
    fun `a refused reply still fails`() = runBlocking {
        val refusal = """{"ok":false,"error_code":400,"description":"Bad Request: query is too old"}"""

        val error =
            assertFailsWith<TelegramApiRequestException> {
                withBotApi(refusal) { client -> sendCallbackReply(client, "query-1", "Your tasks", parseMode = null) }
            }

        assertEquals(400, error.errorCode)
    }

    private suspend fun withBotApi(
        answer: String,
        bodies: MutableList<String> = mutableListOf(),
        block: suspend (OkHttpTelegramClient) -> Unit,
    ) {
        val bot = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)

        bot.createContext("/") { exchange ->
            bodies += exchange.requestBody.readAllBytes().decodeToString()

            val bytes = answer.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }

        bot.start()

        try {
            block(OkHttpTelegramClient("1:token", TelegramUrl("http", "127.0.0.1", bot.address.port, false)))
        } finally {
            bot.stop(0)
        }
    }

    private companion object {
        // what the Bot API server answers a callback-only reply with: the ephemeral message it sent
        const val SENT_MESSAGE =
            """{"ok":true,"result":{"message_id":7,"date":1765700000,"chat":{"id":-1001,"type":"supergroup","title":"Club"},"text":"Your tasks"}}"""
    }
}
