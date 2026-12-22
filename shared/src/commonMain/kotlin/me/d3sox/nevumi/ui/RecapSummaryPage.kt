package me.d3sox.nevumi.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import me.d3sox.nevumi.history.ListeningRank
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.recap_minutes
import me.d3sox.nevumi.resources.recap_top_artists
import me.d3sox.nevumi.resources.recap_top_genre
import me.d3sox.nevumi.resources.recap_top_songs
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/** Everything on one page, which is also the image most people will share. */
@Composable
internal fun summaryPage(content: RecapContent): RecapPage {
    val minutes = groupedNumber(content.minutes)
    val words = SummaryWords(content.recap.year.toString(), minutes,
        content.measured(pluralStringResource(Res.plurals.recap_minutes, content.minutes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), "").trim()),
        listOf(stringResource(Res.string.recap_top_artists) to content.artists, stringResource(Res.string.recap_top_songs) to content.songs).filter { it.second.isNotEmpty() },
        content.genres.firstOrNull()?.let { stringResource(Res.string.recap_top_genre) to it.name }, recordedPeriod(content))
    val first = content.songs.firstOrNull()
    val cover = first?.let(content::cover)
    return RecapPage("summary", Float.POSITIVE_INFINITY, words.spoken, RecapColors.lavender, RecapColors.ink) {
        // Color blocks from the pages before, stacked from the bottom up; the record looks out from behind them.
        val blocks = SummaryBlocks(this, words)
        val yearWidth = if (wide) blocks.left - margin * 2 else width * .3f
        val yearHeight = height * if (wide) .17f else .1f
        // Beside the year rather than behind it, unless there is room below.
        val radius = when {
            wide -> minOf(blocks.left * .56f, (height - top - yearHeight - 22f) / 1.72f)
            blocks.time.top - top - yearHeight > width * .55f -> width * .46f
            else -> (width - margin - yearWidth - 14f) / 1.66f
        }
        val center = if (wide) Offset(blocks.left * .5f, height - radius * .72f) else Offset(width - radius * .66f, blocks.time.top - radius * .55f)
        disc(content.disc, DiscShape(center, radius * mix(.7f, 1f, settle(progress(time, 0f, .7f)))), time * 6f, label = first == null)
        first?.let { cover(cover, it.name, Rect(center, radius * .31f), radius * .31f, time * 6f) }
        headline(type.fill(words.year, yearWidth, yearHeight), Offset(margin, top + 10f), RecapColors.ink, squash = spring(progress(time, .1f, .6f)))
        summaryTime(words, blocks.time)
        words.lists.forEachIndexed { index, (title, ranks) ->
            val column = blocks.lists.width / words.lists.size
            summaryList(title, ranks, Rect(Offset(blocks.left + column * index, blocks.lists.top), Size(column, blocks.lists.height)), index)
        }
        summaryFoot(words.recorded, blocks)
    }
}

private class SummaryWords(val year: String, val minutes: String, val unit: String, val lists: List<Pair<String, List<ListeningRank>>>,
    val genre: Pair<String, String>?, val recorded: String) {
    val spoken get() = (listOf(year, "$minutes $unit") + lists.map { (title, ranks) -> "$title: ${ranks.joinToString { it.name }}" } +
        listOfNotNull(genre?.let { (title, name) -> "$title: $name" }, recorded)).joinToString(". ")
}

/** Where the blocks lie: below the record on a phone, right of it on a window. */
private class SummaryBlocks(canvas: RecapCanvas, words: SummaryWords) {
    val left = if (canvas.wide) canvas.width * .4f else 0f
    private val listed = if (words.lists.isEmpty()) 0f else 34f + 23f * words.lists.maxOf { it.second.size }
    private val floor = canvas.height - canvas.bottom - 30f
    /** A phone on its side has no room for the genre. */
    val genre = words.genre?.takeIf { !canvas.wide || floor - 64f - listed - canvas.top > 100f }
    val foot = Rect(left, floor - if (genre == null) 0f else 64f, canvas.width, canvas.height)
    val lists = Rect(left, foot.top - listed, canvas.width, foot.top)
    val time = Rect(left, if (canvas.wide) maxOf(lists.top - canvas.height * .3f, canvas.top - 8f) else lists.top - canvas.height * .17f, canvas.width, lists.top)
}

/** Draws a block that comes up from below after [delay]; it reaches down to the edge, so nothing shows between blocks on their way. */
private fun RecapCanvas.risingBlock(at: Rect, color: Color, delay: Float, paint: (lower: Float) -> Unit) {
    val lower = (1 - settle(progress(time, delay, .7f))) * (height - at.top)
    drawRect(color, Offset(at.left, at.top + lower), Size(at.width + .5f, height - at.top))
    paint(lower)
}

private fun RecapCanvas.summaryTime(words: SummaryWords, at: Rect) = risingBlock(if (wide) at.copy(top = 0f) else at, RecapColors.violet, .15f) { lower ->
    val high = at.height - 52f
    headline(type.fill(words.minutes, at.width - margin * 2, high), Offset(at.left + margin, at.top + 18f + lower), RecapColors.mint)
    text(words.unit, Offset(at.left + margin, at.top + 22f + high + lower), at.width - margin * 2, 17f, RecapColors.mint)
}

private fun RecapCanvas.summaryList(title: String, ranks: List<ListeningRank>, at: Rect, index: Int) =
    risingBlock(at, if (index == 0) RecapColors.tangerine else RecapColors.rose, .3f + index * .1f) { lower ->
        val start = at.left + if (index == 0) margin else 14f
        val column = at.right - start - 8f
        var y = at.top + 11f + lower
        y += text(title, Offset(start, y), column, 13f, RecapColors.ink) + 3f
        ranks.forEachIndexed { place, rank ->
            // Counted down from the last place, so the first one lands last.
            val told = progress(time, .9f + index * .1f + (ranks.lastIndex - place) * .22f, .3f)
            text("${place + 1}", Offset(start, y), 14f, 15f, RecapColors.ink, alpha = told)
            text(rank.name, Offset(start + 16f + 12f * (1 - settle(told)), y), column - 16f, 15f, RecapColors.ink, maxLines = 1, alpha = told)
            y += 22f
        }
    }

private fun RecapCanvas.summaryFoot(recorded: String, blocks: SummaryBlocks) = risingBlock(blocks.foot, RecapColors.ink, .5f) { lower ->
    val at = blocks.foot
    val start = at.left + margin
    blocks.genre?.let { (title, name) ->
        val label = textWidth(title, 13f) + 14f
        text(title, Offset(start, at.top + 25f + lower), label, 13f, RecapColors.paper)
        headline(type.fit(name, at.right - start - label - 14f, 38f), Offset(start + label, at.top + 14f + lower), RecapColors.sun, spring(progress(time, 2.2f, .6f)))
    }
    text(recorded, Offset(start, height - bottom - 26f + lower), at.right - start - 14f, 12f, RecapColors.paper)
}
