package me.d3sox.nevumi.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import me.d3sox.nevumi.history.ListeningRank
import me.d3sox.nevumi.history.ListeningRecap
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.plays
import me.d3sox.nevumi.resources.recap_minutes
import me.d3sox.nevumi.resources.recap_partly_estimated
import org.jetbrains.compose.resources.PluralStringResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/** A recap with the covers its pages show. */
internal class RecapContent(val recap: ListeningRecap, private val artwork: Map<String, String>) {
    val disc = RecapDisc(recap.days, recap.monthStarts)
    /** The cover of the group's most played song that has one. */
    private val order = recap.report.songs.withIndex().associate { (index, song) -> song.trackIds.single() to index }
    fun cover(rank: ListeningRank): String? = rank.trackIds.filter { it in artwork }.minByOrNull { order[it] ?: Int.MAX_VALUE }?.let(artwork::get)

    val songs = recap.songs.take(5)
    val artists = recap.artists.take(5)
    val albums = recap.albums.take(5)
    val genres = recap.genres.take(5)
    /** The courses of the artists' ribbons, which are the same in every frame. */
    val courses = LayoutCache<List<Path>>()
    val covers: Set<String> = (songs + artists + albums).mapNotNullTo(LinkedHashSet(), ::cover)
    private val largeCovers = listOf(songs, artists, albums).mapNotNullTo(HashSet()) { ranks -> ranks.firstOrNull()?.let(::cover) }
    /** The covers in first place fill much of a page; the others are small on it. */
    fun coverSize(path: String) = if (path in largeCovers) 1024 else 512
    val minutes = recap.report.listenedMs / 60_000

    /** Every cover that can be read, by its path. */
    suspend fun loadCovers(): Map<String, ImageBitmap> = covers.mapNotNull { path -> ArtworkMemoryCache.load(path, coverSize(path))?.let { path to it } }.toMap()
}

/** A song, artist or album as its page lists it, in its [place] counted from 0. */
internal class RecapEntry(val place: Int, val name: String, val detail: String, val plays: String, val cover: String?) {
    val spoken get() = listOf("${place + 1}", name, detail, plays).filter { it.isNotBlank() }.joinToString()
}

/** Marks [time] as an estimate where plays from Last.fm are part of it, on every page, since each can be shared alone. */
@Composable
internal fun RecapContent.measured(time: String): String = if (recap.servicePlays == 0) time else stringResource(Res.string.recap_partly_estimated, time)

@Composable
internal fun RecapContent.entries(ranks: List<ListeningRank>): List<RecapEntry> =
    ranks.mapIndexed { place, rank -> RecapEntry(place, rank.name, rank.detail, playsLabel(rank), cover(rank)) }

/** One page: [description] is what a screen reader says, and [paint] draws it on [field] with controls in [ink]. */
internal class RecapPage(val id: String, val seconds: Float, val description: String, val field: Color, val ink: Color,
    val paint: RecapCanvas.() -> Unit)

/** The time by which every page has finished moving; shared images show pages at it. */
internal const val RECAP_SETTLED = 60f

/** Groups digits as in "48,806". */
internal fun groupedNumber(value: Long): String = value.toString().reversed().chunked(3).joinToString(",").reversed()

@Composable
internal fun groupedCount(value: Long, noun: PluralStringResource): String =
    pluralStringResource(noun, value.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), groupedNumber(value))

@Composable internal fun minutesLabel(milliseconds: Long): String = groupedCount(milliseconds / 60_000, Res.plurals.recap_minutes)
@Composable internal fun playsLabel(rank: ListeningRank): String = groupedCount(rank.playCount.toLong(), Res.plurals.plays)

/** A day such as "3 February"; [day] counts from 0 on 1 January. */
internal expect fun formatRecapDay(year: Int, day: Int): String
/** A month's name; [month] counts from 0. */
internal expect fun monthName(month: Int): String
