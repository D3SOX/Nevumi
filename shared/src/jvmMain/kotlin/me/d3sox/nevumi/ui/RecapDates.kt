package me.d3sox.nevumi.ui

import java.time.LocalDate
import java.time.Month
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

private val recapDay = DateTimeFormatter.ofPattern("d MMMM", Locale.ENGLISH)
internal actual fun formatRecapDay(year: Int, day: Int): String = recapDay.format(LocalDate.ofYearDay(year, day + 1))
internal actual fun monthName(month: Int): String = Month.of(month + 1).getDisplayName(TextStyle.FULL, Locale.ENGLISH)
