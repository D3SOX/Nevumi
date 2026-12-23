package me.d3sox.nevumi.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.style.TextAlign
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.recap_artists
import me.d3sox.nevumi.resources.recap_artists_month
import org.jetbrains.compose.resources.stringResource
import kotlin.math.hypot

/**
 * The place of each artist among the others in every month, 0 for first. An artist not played in a month keeps the order of the
 * year behind those who were, and [plays] is sorted by the year's ranking.
 */
internal fun monthlyPlaces(plays: List<List<Int>>): List<List<Int>> = plays.indices.map { artist ->
    plays[artist].indices.map { month -> plays.indices.count { other ->
        plays[other][month] > plays[artist][month] || plays[other][month] == plays[artist][month] && other < artist
    } }
}

/** The course of one artist through the months, which ends in their place of the year. */
private class Ribbon(private val places: List<Int>, private val finish: Int) {
    /** The place at [month], which may lie between two months or after the last, on a line without sharp bends. */
    fun place(month: Float): Float = (-5..5).sumOf { step(month + it * .1f).toDouble() }.toFloat() / 11

    private fun step(month: Float): Float {
        val before = month.toInt().coerceIn(0, places.lastIndex)
        val next = places.getOrElse(before + 1) { finish }
        return mix(places[before].toFloat(), next.toFloat(), smooth((month - before).coerceIn(0f, 1f)))
    }
}

/** Where months and places lie: months run down a phone and across a window. */
private class RaceTrack(private val down: Boolean, private val start: Float, val step: Float, private val firstLane: Float, val lane: Float) {
    fun point(month: Float, place: Float): Offset {
        val along = start + step * month
        val across = firstLane + lane * (place + .5f)
        return if (down) Offset(across, along) else Offset(along, across)
    }

    /** Where ribbons start, a little before the first month. */
    val lead = -minOf(.3f, 14f / step)

    /** The outline of a band [thickness] wide along [ribbon], from its start to [end]. */
    fun band(ribbon: Ribbon, end: Float, thickness: (Float) -> Float): Path {
        val steps = 260
        val left = ArrayList<Offset>(steps + 1)
        val right = ArrayList<Offset>(steps + 1)
        for (index in 0..steps) {
            val month = mix(lead, end, index / steps.toFloat())
            val point = point(month, ribbon.place(month))
            val ahead = point(month + .04f, ribbon.place(month + .04f)) - point(month - .04f, ribbon.place(month - .04f))
            val normal = Offset(-ahead.y, ahead.x) * (thickness(month) / 2 / hypot(ahead.x, ahead.y))
            left += point + normal
            right += point - normal
        }
        return Path().apply {
            (left + right.asReversed()).forEachIndexed { index, point -> if (index == 0) moveTo(point.x, point.y) else lineTo(point.x, point.y) }
            close()
        }
    }
}

private val ribbonColors = listOf(RecapColors.tangerine, RecapColors.lavender, RecapColors.mint, RecapColors.rose, RecapColors.sun)

@Composable
internal fun artistsPage(content: RecapContent): RecapPage {
    val artists = content.entries(content.artists)
    val recap = content.recap
    val months = recap.monthStarts.indexOfLast { it <= recap.firstDay }..recap.monthStarts.indexOfLast { it <= recap.lastDay }
    val title = stringResource(if (months.first == months.last) Res.string.recap_artists_month else Res.string.recap_artists)
    val places = monthlyPlaces(content.artists.map { recap.monthlyPlays(it).slice(months) })
    val ribbons = places.mapIndexed { index, course -> Ribbon(course, index) }
    val names = months.map { monthName(it).take(3) }
    return RecapPage("artists", 9f, "$title. ${artists.joinToString(". ") { it.spoken }}", RecapColors.ink, RecapColors.paper) {
        val left = if (wide) margin * 1.5f else margin
        text(title, Offset(left, top + 8f), width - left * 2, 23f, RecapColors.paper, alpha = progress(time, 0f, .4f))
        val start = top + if (wide) 58f else 74f
        val track = raceTrack(names.size, artists.size, left, start)
        val end = if (wide) (width - left) / track.step + 1f else names.size + 1f
        val slim = track.lane * if (wide) .32f else .42f
        val full = track.lane * if (wide) .78f else .86f
        fun thickness(month: Float) = mix(slim, full, smooth(((month - names.size + .1f) / .85f).coerceIn(0f, 1f)))
        months(track, names, start)
        val bands = content.courses.get(this) { ribbons.map { track.band(it, end, ::thickness) } }
        val run = smooth(progress(time, .3f, 3.8f))
        clipped(Rect(0f, 0f, if (wide) width * run else width, if (wide) height else mix(start - 30f, height, run))) {
            for (artist in artists.indices.reversed()) {
                drawPath(bands[artist], RecapColors.ink, style = Stroke(5f))
                drawPath(bands[artist], ribbonColors[artist])
                drawCircle(ribbonColors[artist], slim / 2, track.point(track.lead, ribbons[artist].place(track.lead)))
            }
        }
        for (artist in artists) {
            val told = progress(time, 3.3f + (artists.lastIndex - artist.place) * .22f, .6f)
            val middle = track.point(names.size + .9f, artist.place.toFloat())
            if (wide) runway(artist, middle, full, told) else finisher(artist, middle, full, told)
        }
    }
}

/** The track for [months], which stay close together when only a few were recorded, so the finish is always in view. */
private fun RecapCanvas.raceTrack(months: Int, artists: Int, left: Float, start: Float): RaceTrack {
    if (wide) return RaceTrack(false, left + 14f, minOf((width * .62f - left) / months, 90f), start, (height - bottom - 44f - start) / artists)
    val room = height - bottom - 168f - start
    val step = minOf(room / months, 64f)
    return RaceTrack(true, start + (room - step * months) / 2, step, 30f, (width - 40f) / artists)
}

/** The months beside the race; on a window they stand below it. */
private fun RecapCanvas.months(track: RaceTrack, names: List<String>, start: Float) = names.forEachIndexed { month, name ->
    val at = track.point(month.toFloat(), 0f)
    val shown = progress(time, .3f + month * .25f, .3f)
    if (wide) text(name, Offset(at.x - 24f, height - bottom - 34f), 48f, 13f, RecapColors.paper, TextAlign.Center, alpha = shown)
    else if (at.y >= start) text(name, Offset(6f, at.y - 8f), 30f, 12f, RecapColors.paper, alpha = shown)
}

/** On a window, an artist's cover and name on their ribbon, which is [size] high there. */
private fun RecapCanvas.runway(artist: RecapEntry, end: Offset, size: Float, told: Float) {
    val radius = size * .42f * spring(told)
    cover(artist.cover, artist.name, Rect(end, radius), radius)
    val left = end.x + size / 2 + 10f
    val column = width - left - 16f
    // Low ribbons, as on a phone on its side, have the plays beside the name instead of below it.
    val low = size < 46f
    val plays = if (low) textWidth(artist.plays, 14f) + 2f else column
    text(artist.name, Offset(left, end.y - if (low) 11f else 21f), if (low) column - plays - 8f else column, 18f, RecapColors.ink, maxLines = 1, alpha = told)
    text(artist.plays, Offset(left + column - plays, end.y + if (low) -8f else 2f), plays, 14f, RecapColors.ink, maxLines = 1, alpha = told)
}

/** On a phone, an artist's cover at the end of their ribbon, which is [size] wide there, with the name below it. */
private fun RecapCanvas.finisher(artist: RecapEntry, end: Offset, size: Float, told: Float) {
    val color = ribbonColors[artist.place]
    val radius = size * .43f * spring(told)
    drawCircle(color, size / 2 * spring(progress(time, .2f + artist.place * .08f, .6f)), end)
    cover(artist.cover, artist.name, Rect(end, radius), radius)
    // Left to right is first to last, which the number makes sure of.
    val badge = end + Offset(0f, size * .5f)
    drawCircle(RecapColors.ink, 11f * spring(told), badge)
    val place = type.fit("${artist.place + 1}", 9f, 10f)
    headline(place, badge - Offset(place.width / 2, place.height / 2), color, spring(told))
    val box = size * .98f
    val block = type.poster(artist.name, box, 58f, maxLines = 3, gap = 4f)
    headline(block, Offset(end.x - box / 2, end.y + size / 2 + 19f), color) { line -> spring(progress(told, line * .15f, .7f)) }
}
