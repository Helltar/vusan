package com.helltar.vusan.agent.grouplog

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LogQueryTest {

    @Test
    fun `words are quoted so punctuation is matched as text`() {
        assertEquals(""""t.me/olena" "hotel"""", fullTextQuery("t.me/olena hotel"))
    }

    @Test
    fun `a trailing star stays a prefix, inside quotes or out`() {
        assertEquals(""""ticket"* "new year"*""", fullTextQuery("""ticket* "new year"*"""))
    }

    @Test
    fun `operators and balanced parentheses pass through where they join terms`() {
        assertEquals("""( "cat" OR "kitten" ) NOT "dog"""", fullTextQuery("(cat OR kitten) NOT dog"))
    }

    @Test
    fun `an operator with nothing to join is dropped`() {
        assertEquals(""""cat"""", fullTextQuery("OR cat AND"))
        assertEquals(""""cat" OR "dog"""", fullTextQuery("cat OR OR dog"))
    }

    @Test
    fun `lowercase operators are ordinary words`() {
        assertEquals(""""cat" "or" "dog"""", fullTextQuery("cat or dog"))
    }

    @Test
    fun `unbalanced parentheses are dropped and empty groups go`() {
        assertEquals(""""cat" "dog"""", fullTextQuery("(cat dog"))
        assertEquals(""""cat"""", fullTextQuery("cat ( )"))
    }

    @Test
    fun `a stray quote splits words rather than breaking the query`() {
        assertEquals(""""say" "hi"""", fullTextQuery("\"say \"hi"))
        assertEquals(""""open ended"""", fullTextQuery("\"open ended"))
    }

    @Test
    fun `a query with no words is no query`() {
        assertNull(fullTextQuery("  OR ( ) * "))
    }

    @Test
    fun `a cursor reads back the token it gave`() {
        val before = LogCursor(42, newer = false)
        val after = LogCursor(42, newer = true)

        assertEquals(before, LogCursor.parse(before.token))
        assertEquals(after, LogCursor.parse(" ${after.token} "))
        assertNull(LogCursor.parse("before:soon"))
        assertNull(LogCursor.parse("42"))
    }
}
