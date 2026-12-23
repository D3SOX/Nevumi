package me.d3sox.nevumi.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.style.TextAlign
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.artists
import me.d3sox.nevumi.resources.plays
import me.d3sox.nevumi.resources.recap_cover_complete
import me.d3sox.nevumi.resources.recap_cover_so_far
import me.d3sox.nevumi.resources.recap_days
import me.d3sox.nevumi.resources.recap_genres
import me.d3sox.nevumi.resources.recap_hours
import me.d3sox.nevumi.resources.recap_minutes
import me.d3sox.nevumi.resources.recap_months_detail
import me.d3sox.nevumi.resources.recap_months_intro
import me.d3sox.nevumi.resources.recap_recorded
import me.d3sox.nevumi.resources.recap_recorded_one_day
import me.d3sox.nevumi.resources.recap_time_days
import me.d3sox.nevumi.resources.recap_time_intro
import me.d3sox.nevumi.resources.recap_time_scrobbled
import me.d3sox.nevumi.resources.recap_time_whole
import me.d3sox.nevumi.resources.songs
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToLong
import kotlin.math.sin

/** The days the recorded history covers, which can start or stop within the year. */
@Composable
internal fun recordedPeriod(content: RecapContent): String = with(content.recap) {
    if (firstDay == lastDay) stringResource(Res.string.recap_recorded_one_day, formatRecapDay(year, firstDay))
    else stringResource(Res.string.recap_recorded, formatRecapDay(year, firstDay), formatRecapDay(year, lastDay))
}

@Composable
internal fun coverPage(content: RecapContent): RecapPage {
    val title = stringResource(if (content.recap.complete) Res.string.recap_cover_complete else Res.string.recap_cover_so_far)
    val recorded = recordedPeriod(content)
    val year = content.recap.year.toString()
    return RecapPage("cover", 6f, "$year. $title. $recorded", RecapColors.lavender, RecapColors.ink) {
        val drawn = smooth(progress(time, .2f, 2.6f))
        val turn = time * 6f - 60f * (1 - settle(progress(time, 0f, 3f)))
        fun words(left: Float, width: Float, bottom: Float, numberHeight: Float) {
            val shown = progress(time, .9f, .5f)
            val recordedTop = bottom - 22f
            text(recorded, Offset(left, recordedTop), width, 15f, RecapColors.ink, alpha = shown)
            val line = type.fill(year, width, numberHeight)
            headline(line, Offset(left, recordedTop - 16f - numberHeight), RecapColors.ink, squash = spring(progress(time, .25f, .7f)))
            text(title, Offset(left, recordedTop - 16f - numberHeight - 40f), width, 23f, RecapColors.ink, alpha = shown)
        }
        if (wide) {
            disc(content.disc, DiscShape(Offset(width * .75f, height * .53f), minOf(height * .53f, width * .33f)), turn, drawn)
            words(margin * 1.5f, width * .34f, height - bottom - margin, height * .34f)
        } else {
            val numberHeight = height * .2f
            // As large as the space above the words allows, reaching up behind the controls.
            val above = height - bottom - margin - 90f - numberHeight
            val radius = minOf(width * .58f, (above - top * .6f) / 2)
            disc(content.disc, DiscShape(Offset(width * .6f, above - radius), radius), turn, drawn)
            words(margin, width - margin * 2, height - bottom - margin, numberHeight)
        }
    }
}

/** The listening time in days and hours; empty for so few hours that whole ones would be too far off. */
@Composable
private fun withoutBreak(hours: Long): String {
    val daysLabel = groupedCount(hours / 24, Res.plurals.recap_days)
    val hoursLabel = groupedCount(hours % 24, Res.plurals.recap_hours)
    return when {
        hours < 5 -> ""
        hours < 24 -> stringResource(Res.string.recap_time_whole, hoursLabel)
        hours % 24 == 0L -> stringResource(Res.string.recap_time_whole, daysLabel)
        else -> stringResource(Res.string.recap_time_days, daysLabel, hoursLabel)
    }
}

@Composable
internal fun timePage(content: RecapContent): RecapPage {
    val report = content.recap.report
    val hours = report.listenedMs / 3_600_000
    val minutes = content.minutes
    val intro = stringResource(Res.string.recap_time_intro)
    val unit = pluralStringResource(Res.plurals.recap_minutes, minutes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), "").trim()
    val detail = withoutBreak(hours)
    val counts = listOf(groupedCount(report.playCount.toLong(), Res.plurals.plays), groupedCount(content.recap.songs.size.toLong(), Res.plurals.songs),
        groupedCount(content.recap.artists.size.toLong(), Res.plurals.artists))
    val estimated = content.recap.servicePlays.takeIf { it > 0 }?.let { stringResource(Res.string.recap_time_scrobbled, groupedCount(it.toLong(), Res.plurals.plays)) }.orEmpty()
    return RecapPage("time", 7f, "$intro ${groupedNumber(minutes)} $unit. $detail ${counts.joinToString()}. $estimated".trim(), RecapColors.violet, RecapColors.mint) {
        val column = if (wide) width * .4f else width - margin * 2
        val left = if (wide) margin * 1.5f else margin
        val reach = if (wide) minOf(height * .66f, width * .42f) else width * .78f
        var y = if (wide) maxOf(height * .2f, top + 8f) else top + 8f
        y += text(intro, Offset(left, y), column, 23f, RecapColors.mint, alpha = progress(time, .1f, .4f)) + 14f
        // The digits squeeze together as the number grows.
        val counted = (minutes * settle(progress(time, .3f, 2.8f)).toDouble()).roundToLong()
        val numberHeight = if (wide) height * .28f else height * .2f
        headline(type.fill(groupedNumber(counted), column, numberHeight), Offset(left, y), RecapColors.mint)
        y += numberHeight + 12f
        val word = type.fit(unit, column, numberHeight * .42f)
        headline(word, Offset(left, y), RecapColors.mint, squash = spring(progress(time, .5f, .6f)))
        y += word.height + 18f
        val told = progress(time, 2.4f, .5f)
        if (detail.isNotEmpty()) y += text(detail, Offset(left, y), column, 18f, RecapColors.paper, alpha = told) + 6f
        y += text(counts.joinToString(", "), Offset(left, y), column, 15f, RecapColors.paper, alpha = told) + 6f
        if (estimated.isNotEmpty()) y += text(estimated, Offset(left, y), column, 13f, RecapColors.paper, alpha = told)
        // On a phone the record rises right below the words, however many there are.
        val center = if (wide) Offset(width * .89f, height * .56f) else Offset(width / 2, minOf(y + 26f + reach, height + reach * .3f))
        disc(content.disc, DiscShape(center, reach * mix(.6f, 1f, settle(progress(time, 0f, 1.4f)))), time * 12f + 180f)
    }
}

@Composable
internal fun monthsPage(content: RecapContent): RecapPage {
    val recap = content.recap
    val totals = recap.months
    val biggest = totals.indices.maxBy { totals[it] }
    val longest = recap.days.indices.maxBy { recap.days[it] }
    val intro = stringResource(Res.string.recap_months_intro)
    val name = monthName(biggest)
    val detail = stringResource(Res.string.recap_months_detail, content.measured(minutesLabel(totals[biggest])), formatRecapDay(recap.year, longest),
        formatListeningDuration(recap.days[longest]))
    val months = totals.indices.map { monthName(it) }
    val spoken = months.zip(totals.map { formatListeningDuration(it) }).joinToString { (month, time) -> "$month $time" }
    val heights = totals.map { it.toFloat() / totals[biggest].coerceAtLeast(1) }
    return RecapPage("months", 8.5f, "$intro $name. $detail $spoken", RecapColors.sun, RecapColors.ink) {
        val column = if (wide) width * .4f else width - margin * 2
        val left = if (wide) margin * 1.5f else margin
        // The record turns once more, opens at the bottom and rolls out into the months.
        val flat = smooth(progress(time, 1.1f, 1.5f))
        val merged = smooth(progress(time, 2.7f, .8f))
        val floor = height - bottom - 44f
        val chartHeight = height * if (wide) .4f else .44f
        val reach = if (wide) height * .3f else width * .4f
        val center = Offset(width / 2, floor - chartHeight * .55f)
        val roll = Roll(center, reach * .34f, reach * .61f, 180f * smooth(progress(time, 0f, 1.1f)), flat, Rect(0f, floor - chartHeight, width, floor))
        plate(roll, flat, floor)
        roll(content.disc, roll, merged = merged, totals = heights)
        for (groove in 1..11) groove(roll, groove / 12f)
        monthLabels(months, biggest, floor, progress(time, 3.1f, .4f))
        val shown = progress(time, 3.1f, .5f)
        var y = if (wide) maxOf(height * .12f, top) else top + 8f
        y += text(intro, Offset(left, y), column, 23f, RecapColors.ink, alpha = progress(time, .1f, .4f)) + 14f
        // A short window leaves the name only what the chart does not need.
        val nameHeight = if (wide) minOf(height * .26f, floor - chartHeight * 1.07f - y - 12f) else height * .15f
        headline(type.fill(name, column, nameHeight), Offset(left, y), RecapColors.ink, squash = spring(progress(time, 3f, .7f)))
        if (wide) text(detail, Offset(width * .5f, maxOf(height * .12f, top) + 6f), width * .42f, 18f, RecapColors.ink, alpha = shown)
        else text(detail, Offset(left, y + nameHeight + 16f), column, 16f, RecapColors.ink, alpha = shown)
    }
}

/** The record's black vinyl, which rolls out with the days until it covers the page down to its edge. */
private fun RecapCanvas.plate(roll: Roll, flat: Float, floor: Float) {
    val steps = 96
    val below = mix(-.16f, -(height - floor + 6f) / roll.height, flat * flat)
    val path = Path()
    for (step in 0..steps) roll.point(step / steps.toFloat(), 1.07f).let { if (step == 0) path.moveTo(it.x, it.y) else path.lineTo(it.x, it.y) }
    for (step in steps downTo 0) roll.point(step / steps.toFloat(), below).let { path.lineTo(it.x, it.y) }
    path.close()
    drawPath(path, RecapColors.ink)
}

private fun RecapCanvas.groove(roll: Roll, out: Float) {
    val steps = 72
    val path = Path()
    for (step in 0..steps) roll.point(step / steps.toFloat(), out).let { if (step == 0) path.moveTo(it.x, it.y) else path.lineTo(it.x, it.y) }
    drawPath(path, RecapColors.ink, style = Stroke(1.3f))
}

private fun RecapCanvas.monthLabels(months: List<String>, biggest: Int, floor: Float, alpha: Float) {
    val cell = width / months.size
    months.forEachIndexed { month, name ->
        val label = if (cell < 40f) name.take(1) else name.take(3)
        text(label, Offset(cell * month, floor + 10f), cell, 14f, if (month == biggest) RecapColors.months[month] else RecapColors.paper, TextAlign.Center, alpha = alpha)
    }
}

@Composable
internal fun genresPage(content: RecapContent): RecapPage {
    val title = stringResource(Res.string.recap_genres)
    val genres = content.genres
    val plays = genres.map { playsLabel(it) }
    val colors = listOf(RecapColors.rose, RecapColors.tangerine, RecapColors.mint, RecapColors.violet, RecapColors.sun)
    val inks = listOf(RecapColors.ink, RecapColors.ink, RecapColors.ink, RecapColors.mint, RecapColors.ink)
    val most = genres.first().playCount.toFloat()
    // Small genres keep enough height to read.
    val shares = genres.map { .3f + it.playCount / most }.let { weights -> weights.map { it / weights.sum() } }
    return RecapPage("genres", 6f, "$title: ${genres.map { it.name }.zip(plays).joinToString { (name, count) -> "$name, $count" }}", RecapColors.ink, RecapColors.paper) {
        text(title, Offset(margin, top + 8f), width - margin * 2, 23f, RecapColors.paper, alpha = progress(time, 0f, .4f))
        val start = top + 60f
        val swells = genres.indices.map { .07f * sin(time * 1.4f - it * 1.3f) * smooth(progress(time, 1.8f, 1f)) }
        var y = start
        genres.forEachIndexed { index, genre ->
            val grown = spring(progress(time, .35f + index * .22f, .75f))
            // Once they are in, the bands swell and shrink slightly, each in turn.
            val inner = (height - bottom - start) * shares[index] * (1 + swells[index]) / shares.indices.sumOf { (shares[it] * (1 + swells[it])).toDouble() }.toFloat()
            // The last band reaches on to the edge of the screen.
            val band = inner + if (index == genres.lastIndex) bottom else 0f
            drawRect(colors[index], Offset(0f, y), Size(width, band * grown + 1f))
            val side = if (wide) 150f else 66f
            val padding = (inner * .14f).coerceAtMost(18f)
            val line = type.fill(genre.name, width - margin * 2 - side, (inner - padding * 2).coerceAtLeast(1f))
            headline(line, Offset(margin, y + (padding - line.height * (1 - grown)) * grown.coerceAtMost(1f)), inks[index], squash = grown)
            val told = progress(time, .9f + index * .22f, .4f)
            val count = if (wide) plays[index] else plays[index].replaceFirst(' ', '\n')
            text(count, Offset(width - margin - side + 10f, y + inner - padding - if (wide) 18f else 36f), side - 10f, 14f, inks[index], TextAlign.End, alpha = told)
            y += band * grown
        }
    }
}
