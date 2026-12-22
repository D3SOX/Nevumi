package me.d3sox.nevumi.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.recap_albums
import me.d3sox.nevumi.resources.recap_artist_detail
import me.d3sox.nevumi.resources.recap_artist_intro
import me.d3sox.nevumi.resources.recap_song_detail
import me.d3sox.nevumi.resources.recap_song_intro
import me.d3sox.nevumi.resources.recap_song_once
import me.d3sox.nevumi.resources.recap_songs
import me.d3sox.nevumi.resources.songs
import me.d3sox.nevumi.resources.unknown_artist
import org.jetbrains.compose.resources.stringResource
import kotlin.math.sin

@Composable
internal fun songPage(content: RecapContent): RecapPage {
    val recap = content.recap
    val song = content.songs.first()
    val intro = stringResource(Res.string.recap_song_intro)
    val artist = song.detail.ifBlank { stringResource(Res.string.unknown_artist) }
    val first = formatRecapDay(recap.year, recap.plays(song).indexOfFirst { it > 0 })
    val detail = if (song.playCount == 1) stringResource(Res.string.recap_song_once, first) else stringResource(Res.string.recap_song_detail, playsLabel(song), first)
    val cover = content.cover(song)
    // This record holds only the days the song played on.
    val disc = RecapDisc(recap.plays(song).map { it.toLong() }, recap.monthStarts)
    return RecapPage("song", 8f, "$intro: ${song.name}, $artist. $detail", RecapColors.tangerine, RecapColors.ink) {
        val radius = if (wide) minOf(height * .4f, width * .25f) else minOf(width * .47f, (height - top - bottom) * .29f)
        val enter = settle(progress(time, .2f, 1.1f))
        val rest = if (wide) Offset(width * .73f, height * .53f) else Offset(width / 2, top + 48f + radius)
        val center = Offset(rest.x, mix(-radius * 1.2f, rest.y, enter))
        val turn = time * 24f
        disc(disc, DiscShape(center, radius, .56f), turn, smooth(progress(time, .9f, 1.8f)), label = false)
        cover(cover, song.name, Rect(center, radius * .54f), radius * .54f, turn)
        drawCircle(RecapColors.tangerine, radius * .022f, center)
        val left = if (wide) margin * 1.5f else margin
        val column = if (wide) width * .4f else width - margin * 2
        text(intro, Offset(left, if (wide) maxOf(height * .2f, top + 6f) else top + 6f), column, 23f, RecapColors.ink, alpha = progress(time, .1f, .4f))
        val titleTop = if (wide) maxOf(height * .2f, top + 6f) + 44f else rest.y + radius + 24f
        val titleHeight = minOf(if (wide) height * .4f else height, height - bottom - margin - 74f - titleTop)
        val block = type.poster(song.name, column, titleHeight, maxLines = 3)
        headline(block, Offset(left, titleTop), RecapColors.ink) { spring(progress(time, 1.5f + it * .13f, .6f)) }
        val told = progress(time, 2.2f, .5f)
        val y = titleTop + block.height + 16f
        val used = text(artist, Offset(left, y), column, 20f, RecapColors.ink, maxLines = 1, alpha = told)
        text(detail, Offset(left, y + used + 4f), column, 15f, RecapColors.ink, alpha = told)
    }
}

@Composable
internal fun songsPage(content: RecapContent): RecapPage {
    val title = stringResource(Res.string.recap_songs)
    val songs = content.entries(content.songs)
    return RecapPage("songs", 7f, "$title. ${songs.joinToString(". ") { it.spoken }}", RecapColors.rose, RecapColors.ink) {
        val left = if (wide) margin * 1.5f else margin
        text(title, Offset(left, top + 8f), width - margin * 2, 23f, RecapColors.ink, alpha = progress(time, 0f, .4f))
        val start = top + 56f
        val room = height - bottom - margin - start
        val large = if (wide) minOf(room - 92f, width * .36f) else minOf(room * .42f, width * .6f)
        val first = Rect(Offset(left, start), Size(large, large))
        cover(songs[0].cover, songs[0].name, risen(first, 0), large * .035f)
        if (wide) songWords(songs[0], Offset(left, first.bottom + 12f), large * 1.2f, 20f) else topSongBeside(songs[0], first)
        val listLeft = if (wide) left + large * 1.2f + 40f else left
        val listTop = if (wide) start else first.bottom + 20f
        val row = (height - bottom - margin - listTop + 12f) / 4
        val side = (row - 12f).coerceAtMost(96f)
        for (song in songs.drop(1)) {
            val y = listTop + row * (song.place - 1)
            headline(type.fill("${song.place + 1}", 30f, side * .56f), Offset(listLeft, y + side * .22f), RecapColors.ink, squash = spring(progress(time, .6f + song.place * .16f, .6f)))
            cover(song.cover, song.name, risen(Rect(Offset(listLeft + 44f, y), Size(side, side)), song.place), side * .05f)
            val column = width - margin - listLeft - 58f - side
            val lines = if (side > 76f && textWidth(song.name, 17f) > column) 2 else 1
            songWords(song, Offset(listLeft + 58f + side, y + (side - 35f - lines * 21f) / 2), column, 17f, lines)
        }
    }
}

/** On a phone, a large 1 and the name of the first [song] stand right of its [cover]. */
private fun RecapCanvas.topSongBeside(song: RecapEntry, cover: Rect) {
    val left = cover.right + 14f
    val column = width - 14f - left
    headline(type.fill("1", column * .72f, cover.height * .4f), Offset(left, cover.top), RecapColors.ink, squash = spring(progress(time, .6f, .6f)))
    val below = Offset(left, cover.top + cover.height * .4f + 14f)
    val name = type.poster(song.name, column, cover.height * .32f, maxLines = 3, gap = 5f)
    // A long title would shrink too far to read as a headline this narrow.
    if (name.lines.any { it.height < 14f }) return songWords(song, below, column, 16f, lines = 4)
    headline(name, below, RecapColors.ink) { spring(progress(time, .8f + it * .1f, .6f)) }
    songWords(song, below + Offset(0f, name.height + 8f), column, 16f, lines = 0)
}

/** Where a cover that rests at [bounds] is while it comes up from below; those in a later [place] follow later. */
private fun RecapCanvas.risen(bounds: Rect, place: Int) =
    bounds.translate(0f, (1 - settle(progress(time, .2f + place * .14f, .8f))) * (height - bounds.top + 20f))

/** The name of [song] in up to [lines] lines, or without it for 0, above its artist and plays. */
private fun RecapCanvas.songWords(song: RecapEntry, at: Offset, column: Float, size: Float, lines: Int = 1) {
    val told = progress(time, .7f + song.place * .14f, .4f)
    var y = at.y
    if (lines > 0) y += text(song.name, Offset(at.x, y), column, size, RecapColors.ink, maxLines = lines, alpha = told)
    if (song.detail.isNotBlank()) y += text(song.detail, Offset(at.x, y), column, size * .82f, RecapColors.ink, maxLines = 1, alpha = told)
    text(song.plays, Offset(at.x, y), column, size * .82f, RecapColors.ink, maxLines = 1, alpha = told)
}

@Composable
internal fun albumsPage(content: RecapContent): RecapPage {
    val title = stringResource(Res.string.recap_albums)
    val albums = content.entries(content.albums)
    return RecapPage("albums", 7f, "$title. ${albums.joinToString(". ") { it.spoken }}", RecapColors.mint, RecapColors.ink) {
        text(title, Offset(if (wide) margin * 1.5f else margin, top + 8f), width - margin * 2, 23f, RecapColors.ink, alpha = progress(time, 0f, .4f))
        albumWall(albums.size, Rect(0f, top + 54f, width, height), wide).zip(albums) { tile, album ->
            // Each sleeve swings round its left edge, as when leafing through a crate of records.
            val swung = settle(progress(time, .25f + album.place * .22f, .7f))
            clipped(Rect(tile.left, tile.top, tile.left + tile.width * swung, tile.bottom)) {
                cover(album.cover, album.name, Rect(tile.center, maxOf(tile.width, tile.height) / 2), 0f)
            }
            albumLabel(album, tile)
        }
    }
}

/** A sticker in the lower left corner of [tile] that names [album]. */
private fun RecapCanvas.albumLabel(album: RecapEntry, tile: Rect) {
    val told = progress(time, .8f + album.place * .22f, .4f)
    val size = if (album.place == 0) 20f else 15f
    val lines = listOf("${album.place + 1}  ${album.name}" to size, album.detail to size * .82f, album.plays to size * .82f).filter { it.first.isNotBlank() }
    val column = lines.maxOf { (line, lineSize) -> textWidth(line, lineSize) + 2f }.coerceAtMost(minOf(tile.width, 300f) - 30f)
    val label = lines.sumOf { (it.second * RecapCanvas.LINE).toDouble() }.toFloat() + 14f
    val edge = tile.bottom - if (tile.bottom >= height) bottom else 0f
    drawRect(RecapColors.mint, Offset(tile.left, edge - label * settle(told)), Size(column + 22f, label * settle(told)))
    var y = edge - label + 7f
    for ((line, lineSize) in lines) y += text(line, Offset(tile.left + 11f, y), column, lineSize, RecapColors.ink, maxLines = 1, alpha = told)
}

/** Tiles for [count] covers that fill [bounds] edge to edge, the first one largest. */
private fun albumWall(count: Int, bounds: Rect, wide: Boolean): List<Rect> {
    if (count == 1) return listOf(bounds)
    val large = if (wide) Rect(bounds.left, bounds.top, bounds.left + bounds.width * .44f, bounds.bottom)
        else Rect(bounds.left, bounds.top, bounds.right, bounds.top + minOf(bounds.width, bounds.height * .56f))
    val rest = if (wide) Rect(large.right, bounds.top, bounds.right, bounds.bottom) else Rect(bounds.left, large.bottom, bounds.right, bounds.bottom)
    val rows = (1 until count).chunked(2)
    return listOf(large) + rows.flatMapIndexed { row, tiles ->
        tiles.indices.map { column -> Rect(Offset(rest.left + rest.width / tiles.size * column, rest.top + rest.height / rows.size * row),
            Size(rest.width / tiles.size, rest.height / rows.size)) }
    }
}

@Composable
internal fun artistPage(content: RecapContent): RecapPage {
    val artist = content.artists.first()
    val intro = stringResource(Res.string.recap_artist_intro)
    val detail = content.measured(stringResource(Res.string.recap_artist_detail, playsLabel(artist), groupedCount(artist.trackIds.size.toLong(), Res.plurals.songs),
        formatListeningDuration(artist.listenedMs)))
    val cover = content.cover(artist)
    return RecapPage("artist", 7.5f, "$intro: ${artist.name}. $detail", RecapColors.forest, RecapColors.mint) {
        // The name fills the page in lines that swell and shrink like a wave.
        val rows = if (wide) 5 else 8
        val waves = (0 until rows).map { 1f + .72f * sin(time * 1.5f - it * .85f) }
        val room = height - top - 8f * (rows + 1)
        var y = top + 8f
        for (row in 0 until rows) {
            val rowHeight = room * waves[row] / waves.sum()
            val line = type.fill(artist.name, width - 16f, rowHeight)
            val shown = spring(progress(time, 1.1f + .05f * row, .7f))
            headline(line, Offset(8f, y), if (row % 2 == 0) RecapColors.mint else RecapColors.fern, squash = shown)
            y += rowHeight + 8f
        }
        val size = settle(progress(time, 1.8f, .9f))
        val radius = (if (wide) height * .3f else width * .34f) * size
        val center = Offset(width / 2, mix(top, height, .42f))
        drawCircle(RecapColors.forest, radius * 1.08f, center)
        cover(cover, artist.name, Rect(center, radius), radius)
        // The question comes first; the name answers it, and the numbers follow.
        val cardHeight = 104f + bottom
        val cardTop = height - cardHeight * settle(progress(time, .1f, .6f))
        drawRect(RecapColors.tangerine, Offset(0f, cardTop), Size(width, cardHeight + 1f))
        val head = text(intro, Offset(margin, cardTop + 18f), width - margin * 2, 23f, RecapColors.ink)
        text(detail, Offset(margin, cardTop + 22f + head), width - margin * 2, 15f, RecapColors.ink, alpha = progress(time, 2.3f, .5f))
    }
}
