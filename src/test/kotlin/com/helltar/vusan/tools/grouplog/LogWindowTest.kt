package com.helltar.vusan.tools.grouplog

import java.time.Instant
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class LogWindowTest {

    private val zone = ZoneId.of("Europe/Kyiv")

    // 2026-12-04 14:00 in Kyiv
    private val now: Instant = Instant.parse("2026-12-04T12:00:00Z")

    @Test
    fun `a day alone reads that whole day in the chat's zone`() {
        val (from, to) = logWindow("2025-11-30", null, zone, now)

        assertEquals(Instant.parse("2025-11-29T22:00:00Z"), from)
        assertEquals(Instant.parse("2025-11-30T21:59:59.999Z"), to)
    }

    @Test
    fun `a month alone reads that whole month`() {
        val (from, to) = logWindow("2026-02", null, zone, now)

        assertEquals(Instant.parse("2026-01-31T22:00:00Z"), from)
        assertEquals(Instant.parse("2026-02-28T21:59:59.999Z"), to)
    }

    @Test
    fun `a duration reads back from now, up to now`() {
        assertEquals(Instant.parse("2026-12-04T10:00:00Z") to now, logWindow("2h", null, zone, now))
    }

    @Test
    fun `a minute starts a read that runs to now, and as an end it is included whole`() {
        assertEquals(Instant.parse("2026-12-04T08:30:00Z") to now, logWindow("2026-12-04 10:30", null, zone, now))
        assertEquals(Instant.parse("2026-12-04T08:31:59.999Z"), logWindow("2026-12-04", "2026-12-04 10:31", zone, now).second)
    }

    @Test
    fun `a range of days reaches the end of the last one`() {
        val (from, to) = logWindow("2026-11-01", "2026-11-03", zone, now)

        assertEquals(Instant.parse("2026-10-31T22:00:00Z"), from)
        assertEquals(Instant.parse("2026-11-03T21:59:59.999Z"), to)
    }

    @Test
    fun `no start means the beginning of the log`() {
        assertEquals(Instant.EPOCH to now, logWindow(null, null, zone, now))
    }

    @Test
    fun `an unreadable time or a reversed range is refused with what to write`() {
        val unreadable = assertFailsWith<IllegalArgumentException> { logWindow("last tuesday", null, zone, now) }

        assertEquals(true, unreadable.message?.contains("yyyy-MM-dd"))
        assertFailsWith<IllegalArgumentException> { logWindow("2026-11-03", "2026-11-01", zone, now) }
        assertNull(parseLogMoment("soon", zone, now))
    }
}
