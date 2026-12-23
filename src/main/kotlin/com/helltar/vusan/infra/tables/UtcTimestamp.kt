package com.helltar.vusan.infra.tables

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ColumnType
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.vendors.currentDialect

/** How an instant stands in the database: fixed width, so text order is time order. */
internal val STORED_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS")

/**
 * An instant as UTC text. Exposed's own `timestamp` writes SQLite text in the JVM's zone, where the hour a clock
 * change repeats reads as one and another `TZ` moves everything ever stored.
 */
internal fun Table.utcTimestamp(name: String): Column<Instant> = registerColumn(name, UtcInstantColumnType())

private class UtcInstantColumnType : ColumnType<Instant>() {

    override fun sqlType(): String = currentDialect.dataTypeProvider.timestampType()

    override fun valueFromDB(value: Any): Instant =
        if (value is Instant) value else LocalDateTime.parse(value.toString(), STORED_TIME).toInstant(ZoneOffset.UTC)

    override fun notNullValueToDB(value: Instant): Any = STORED_TIME.format(value.atOffset(ZoneOffset.UTC))

    override fun nonNullValueToString(value: Instant): String = "'${notNullValueToDB(value)}'"
}
