package com.helltar.vusan.telegram.delivery

import java.io.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking
import org.telegram.telegrambots.meta.api.objects.ApiResponse
import org.telegram.telegrambots.meta.api.objects.ResponseParameters
import org.telegram.telegrambots.meta.exceptions.TelegramApiRequestException
import java.net.ConnectException
import java.net.SocketTimeoutException

class TelegramSendFallbacksTest {

    @Test
    fun `waits out flood control and sends again`() = runBlocking {
        var attempts = 0

        withSendRetry(CHAT_ID) {
            attempts++
            if (attempts == 1) throw floodError(retryAfter = 1)
        }

        assertEquals(2, attempts)
    }

    @Test
    fun `gives up after one repeat rather than looping on a chat that stays flooded`() = runBlocking {
        var attempts = 0

        assertFailsWith<TelegramApiRequestException> {
            withSendRetry(CHAT_ID) {
                attempts++
                throw floodError(retryAfter = 1)
            }
        }

        assertEquals(2, attempts)
    }

    @Test
    fun `does not sit through a wait longer than a turn is worth`() = runBlocking {
        var attempts = 0

        assertFailsWith<TelegramApiRequestException> {
            withSendRetry(CHAT_ID) {
                attempts++
                throw floodError(retryAfter = 600)
            }
        }

        assertEquals(1, attempts)
    }

    @Test
    fun `sends again once a connection can be made`() = runBlocking {
        var attempts = 0

        withSendRetry(CHAT_ID) {
            attempts++
            if (attempts == 1) throw ConnectException("Connection refused")
        }

        assertEquals(2, attempts)
    }

    // it may have arrived, and a repeat would show it twice
    @Test
    fun `does not repeat a send nobody answered`() = runBlocking {
        var attempts = 0

        assertFailsWith<SocketTimeoutException> {
            withSendRetry(CHAT_ID) {
                attempts++
                throw SocketTimeoutException("timeout")
            }
        }

        assertEquals(1, attempts)
    }

    @Test
    fun `leaves every other failure to the fallbacks`() = runBlocking {
        var attempts = 0

        assertFailsWith<IllegalStateException> {
            withSendRetry(CHAT_ID) {
                attempts++
                error("sendPhoto failed")
            }
        }

        assertEquals(1, attempts)
    }

    @Test
    fun `turns a fenced block into a pre with its language and escapes the code`() {
        val text = "Like so:\n```kotlin\nif (a < b && c > d) run()\n```\nDone."

        assertEquals(
            "Like so:\n<pre><code class=\"language-kotlin\">if (a &lt; b &amp;&amp; c &gt; d) run()</code></pre>\nDone.",
            text.withModelMarkupRepaired(),
        )
    }

    @Test
    fun `turns a fence without a language into a bare pre`() {
        assertEquals("<pre>total 4\ndrwx------ 2 me me 4096 Jan 1 .</pre>", "```\ntotal 4\ndrwx------ 2 me me 4096 Jan 1 .\n```".withModelMarkupRepaired())
    }

    @Test
    fun `turns a backticked span into inline code`() {
        assertEquals("run <code>make &lt;target&gt;</code> first", "run `make <target>` first".withModelMarkupRepaired())
    }

    @Test
    fun `keeps an entity the model already wrote inside the code`() {
        assertEquals("<pre>x &lt; y &amp;&amp; z</pre>", "```\nx &lt; y && z\n```".withModelMarkupRepaired())
    }

    @Test
    fun `leaves a backtick inside html code alone`() {
        val text = "<pre>const s = `hi ${'$'}{name}`;</pre> and <code>`</code> but `this`"

        assertEquals("<pre>const s = `hi ${'$'}{name}`;</pre> and <code>`</code> but <code>this</code>", text.withModelMarkupRepaired())
    }

    @Test
    fun `leaves a run of backticks that is not a fence as typed`() {
        assertEquals("``` not a block ```", "``` not a block ```".withModelMarkupRepaired())
    }

    @Test
    fun `keeps a br the code itself is about`() {
        assertEquals("use <code>&lt;br&gt;</code>\nhere", "use `<br>`<br>here".withModelMarkupRepaired())
    }

    @Test
    fun `still turns br tags into newlines`() {
        assertEquals("one\ntwo\n<code>three</code>", "one<br>two<br/>`three`".withModelMarkupRepaired())
    }

    @Test
    fun `escapes an angle bracket that opens no tag, inside a listing too`() {
        assertEquals(
            "if a &lt; b, a List&lt;String> of\n<pre>27 38 &lt;- kept\n5c 27 &lt;&lt; dropped</pre>",
            "if a < b, a List<String> of\n<pre>27 38 <- kept\n5c 27 << dropped</pre>".withModelMarkupRepaired(),
        )
    }

    @Test
    fun `shows a tag telegram has no use for as typed`() {
        assertEquals("&lt;h1>Plan&lt;/h1>\n&lt;!-- later --> <b>go</b>", "<h1>Plan</h1>\n<!-- later --> <b>go</b>".withModelMarkupRepaired())
    }

    @Test
    fun `leaves every tag telegram takes as written`() {
        val text =
            "<b>a</b><strong>a</strong><i>a</i><em>a</em><u>a</u><ins>a</ins><s>a</s><strike>a</strike><del>a</del><B>a</B>" +
                    """<span class="tg-spoiler">a</span><tg-spoiler>a</tg-spoiler><a href="https://example.com/?q=a>b">a</a>""" +
                    """<tg-emoji emoji-id="5368324170671202286">a</tg-emoji><tg-time unix="1647531900" format="wDT">a</tg-time>""" +
                    "<code>a</code><pre><code class='language-python'>a</code></pre><blockquote expandable>a</blockquote>"

        assertEquals(text, text.withModelMarkupRepaired())
    }

    // a long text is repaired before it is split and each piece again when sent
    @Test
    fun `repairs a repaired text into itself`() {
        val once = "x < y, `a < b` and <pre>c <- d</pre>".withModelMarkupRepaired()

        assertEquals("x &lt; y, <code>a &lt; b</code> and <pre>c &lt;- d</pre>", once)
        assertEquals(once, once.withModelMarkupRepaired())
    }

    private fun floodError(retryAfter: Int): TelegramApiRequestException =
        TelegramApiRequestException(
            "Error executing request",
            ApiResponse.builder<Serializable>()
                .ok(false)
                .errorCode(429)
                .errorDescription("Too Many Requests: retry after $retryAfter")
                .parameters(ResponseParameters(null, retryAfter))
                .build(),
        )

    private companion object {
        const val CHAT_ID = -100_1234567890L
    }
}
