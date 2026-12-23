package me.d3sox.nevumi.history

import me.d3sox.nevumi.library.ArtistSplitting
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.library.inLibrary

/**
 * Calendar years in one time zone. A year runs from midnight on 1 January to the next, in that zone, and a listen counts in full
 * for the day it started, so one that runs past midnight on New Year's Eve stays in the old year.
 */
interface ListeningCalendar {
    /** When [year] starts, in epoch milliseconds. */
    fun startOf(year: Int): Long
    fun dateOf(epochMillis: Long): RecapDate
}

/** A day in [year]; [day] counts from 0 on 1 January. */
data class RecapDate(val year: Int, val day: Int)

/** The calendar in the time zone this device is set to now, which also decides the year of listens recorded in another zone. */
expect fun deviceCalendar(): ListeningCalendar

/** The first day of each month of [year], counted from 0 on 1 January, followed by the length of the year. */
internal fun monthStarts(year: Int): List<Int> {
    val leap = year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)
    return listOf(31, if (leap) 29 else 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31).runningFold(0, Int::plus)
}

/**
 * A calendar year of listening. Every recorded listen counts, whether or not its song is still in the library, and plays and
 * listening time follow the same rules as Statistics.
 */
data class ListeningRecap(val year: Int,
    /** Whether the year is over; until then the recap ends today. */
    val complete: Boolean,
    /** The days of the first and the last listen, since the history can start or stop within the year. */
    val firstDay: Int, val lastDay: Int,
    val report: ListeningReport,
    /** Milliseconds listened on each day of the year. */
    val days: List<Long>,
    /** For each song, the days it was played on with its plays. */
    val songDays: Map<String, Map<Int, Int>>,
    /** How many plays come from a scrobbling service, whose listening time is an estimate. */
    val servicePlays: Int = 0) {
    val monthStarts: List<Int> get() = monthStarts(year)
    val months: List<Long> get() = monthStarts.zipWithNext { start, end -> days.subList(start, end).sum() }
    // Songs without a tag still count toward the totals, but "Unknown artist" is nobody's favorite.
    val songs: List<ListeningRank> get() = report.songs.filter { it.playCount > 0 }
    val artists: List<ListeningRank> get() = report.artists.filter { it.playCount > 0 && it.name.isNotBlank() }
    val albums: List<ListeningRank> get() = report.albums.filter { it.playCount > 0 && it.name.isNotBlank() }
    val genres: List<ListeningRank> get() = report.genres.filter { it.playCount > 0 && it.name.isNotBlank() }

    /** Plays of all songs of [rank] on each day of the year. */
    fun plays(rank: ListeningRank): List<Int> = IntArray(days.size).also { plays ->
        for (song in rank.trackIds) songDays[song]?.forEach { (day, count) -> plays[day] += count }
    }.asList()

    /** Plays of all songs of [rank] in each month. */
    fun monthlyPlays(rank: ListeningRank): List<Int> =
        plays(rank).let { plays -> monthStarts.zipWithNext { start, end -> plays.subList(start, end).sum() } }
}

/** The years with recorded listens, newest first. */
fun recapYears(listens: List<Listen>, calendar: ListeningCalendar): List<Int> =
    listens.mapTo(HashSet()) { calendar.dateOf(it.startedAt).year }.sortedDescending()

/** The year whose recap to offer: the current one, but in January the one just over; a year without listens gives way to the latest with some. */
fun suggestedRecapYear(years: List<Int>, now: Long, calendar: ListeningCalendar): Int {
    val today = calendar.dateOf(now)
    val year = if (today.day < 31) today.year - 1 else today.year
    return year.takeIf { it in years } ?: years.firstOrNull() ?: today.year
}

/** Whether people look back on [year] now: from its December until the end of the following January. */
fun inRecapSeason(year: Int, now: Long, calendar: ListeningCalendar): Boolean = calendar.dateOf(now).let { today ->
    today.year == year && today.day >= monthStarts(year)[11] || today.year == year + 1 && today.day < 31
}

/** The listens that count for [year], oldest first; the clock may have been ahead when a listen was recorded, so none lie after [now]. */
internal fun recapEvents(listens: List<Listen>, year: Int, now: Long, calendar: ListeningCalendar): List<Listen> {
    val period = calendar.startOf(year) until calendar.startOf(year + 1)
    return listens.filter { it.startedAt in period && it.startedAt <= now }.sortedBy { it.startedAt }
}

/** Milliseconds of [events] on each day of [year]. */
internal fun listenedByDay(events: List<Listen>, year: Int, calendar: ListeningCalendar): List<Long> =
    LongArray(monthStarts(year).last()).also { days -> for (event in events) days[calendar.dateOf(event.startedAt).day] += event.listenedMs }.asList()

/** The recap of [year], or null when nothing was recorded in it before [now]. */
fun listeningRecap(listens: List<Listen>, tracks: List<Track>, year: Int, now: Long, calendar: ListeningCalendar,
    splitting: ArtistSplitting = ArtistSplitting()): ListeningRecap? {
    val events = recapEvents(listens, year, now, calendar)
    if (events.isEmpty()) return null
    val catalog = tracks.associate { it.id to it.metadata }
    // A song that left the library keeps the tags its latest listen recorded.
    val songs = events.associate { it.trackId to (catalog[it.trackId] ?: it.metadata) }
    val songDays = events.filter { it.qualified }.groupBy { it.trackId }
        .mapValues { (_, plays) -> plays.groupingBy { calendar.dateOf(it.startedAt).day }.eachCount() }
    return ListeningRecap(year, complete = now >= calendar.startOf(year + 1), calendar.dateOf(events.first().startedAt).day,
        calendar.dateOf(events.last().startedAt).day,
        rankListens(events, songs, splitting), listenedByDay(events, year, calendar), songDays, events.count { it.fromService })
}

/** The recap's most played songs that the library can still play, for its playlist. One on the music server [serverId] takes only the songs of that server. */
fun ListeningRecap.playlistTrackIds(tracks: List<Track>, serverId: String? = null, limit: Int = 100): List<String> {
    val playable = tracks.filter { track -> track.inLibrary && track.sources.any { it.available } &&
        (serverId == null || track.sources.any { it.kind == SourceKind.SERVER && it.id.startsWith("server:$serverId:") }) }.mapTo(HashSet()) { it.id }
    return songs.map { it.trackIds.single() }.filter { it in playable }.take(limit)
}
