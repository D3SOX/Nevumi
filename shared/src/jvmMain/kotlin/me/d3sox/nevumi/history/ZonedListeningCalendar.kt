package me.d3sox.nevumi.history

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal class ZonedListeningCalendar(private val zone: ZoneId) : ListeningCalendar {
    // Some zones skip midnight when their clocks change, so the zone decides when the day starts.
    override fun startOf(year: Int): Long = LocalDate.of(year, 1, 1).atStartOfDay(zone).toInstant().toEpochMilli()
    override fun dateOf(epochMillis: Long): RecapDate =
        Instant.ofEpochMilli(epochMillis).atZone(zone).let { RecapDate(it.year, it.dayOfYear - 1) }
}

actual fun deviceCalendar(): ListeningCalendar = ZonedListeningCalendar(ZoneId.systemDefault())
