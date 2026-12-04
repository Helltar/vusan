package com.helltar.vusan.tools.grouplog

import com.helltar.vusan.tasks.Recurrence
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * A time the model named for a log read: the instant it starts and the last one it covers. [period] is set for
 * a day or a month, which names a whole stretch on its own; a duration back from now or a minute is a point.
 */
internal data class LogMoment(val start: Instant, val end: Instant, val period: Boolean)

private val MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

/**
 * [value] as a [LogMoment] in [zone]: a duration back from [now] (`30m`, `2h`, `7d`), a month (`yyyy-MM`), a
 * day (`yyyy-MM-dd`) or a minute (`yyyy-MM-dd HH:mm`). `null` when it is none of them.
 */
internal fun parseLogMoment(value: String, zone: ZoneId, now: Instant): LogMoment? {
    val text = value.trim().replace('T', ' ')

    Recurrence.parseInterval(text)?.let { ago ->
        val at = now.minusSeconds(ago.inWholeSeconds)
        return LogMoment(at, at, period = false)
    }

    runCatching { YearMonth.parse(text) }.getOrNull()?.let { month ->
        val start = month.atDay(1).atStartOfDay(zone).toInstant()
        val next = month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant()
        return LogMoment(start, next.minusMillis(1), period = true)
    }

    runCatching { LocalDate.parse(text) }.getOrNull()?.let { day ->
        val start = day.atStartOfDay(zone).toInstant()
        val next = day.plusDays(1).atStartOfDay(zone).toInstant()
        return LogMoment(start, next.minusMillis(1), period = true)
    }

    return runCatching { LocalDateTime.parse(text, MINUTE) }.getOrNull()?.let { minute ->
        val start = minute.atZone(zone).toInstant()
        LogMoment(start, start.plusSeconds(SECONDS_PER_MINUTE).minusMillis(1), period = false)
    }
}

/**
 * The stretch [from] and [to] name, both included. A missing [to] ends a day or month [from] names with it, and
 * anything else now; a missing [from] starts at the beginning of the log.
 */
internal fun logWindow(from: String?, to: String?, zone: ZoneId, now: Instant): Pair<Instant, Instant> {
    val start = from?.let { requireNotNull(parseLogMoment(it, zone, now)) { badMoment("from", it) } }
    val end = to?.let { requireNotNull(parseLogMoment(it, zone, now)) { badMoment("to", it) } }

    val first = start?.start ?: Instant.EPOCH
    val last = end?.end ?: start?.takeIf { it.period }?.end ?: now

    require(!first.isAfter(last)) { "`from` must not be after `to`" }

    return first to last
}

private fun badMoment(label: String, value: String): String =
    "`$label` must be a duration back from now (`2h`, `7d`), a month (`yyyy-MM`), a day (`yyyy-MM-dd`) " +
            "or a minute (`yyyy-MM-dd HH:mm`), not `$value`"

private const val SECONDS_PER_MINUTE = 60L
