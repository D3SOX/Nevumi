package me.d3sox.nevumi.history

import kotlinx.coroutines.runBlocking
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.playlists.PlaylistServer
import me.d3sox.nevumi.playlists.Playlists
import me.d3sox.nevumi.storage.openMusicStore
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.*

class ListeningRecapTest {
    private val berlin = ZoneId.of("Europe/Berlin")
    private val calendar = ZonedListeningCalendar(berlin)
    private fun at(date: String, zone: ZoneId = berlin) = LocalDateTime.parse(date).atZone(zone).toInstant().toEpochMilli()
    private var listens = 0
    private fun listen(track: Track, date: String, playedMs: Long = 100_000, metadata: TrackMetadata = track.metadata) =
        Listen("listen-${listens++}", track.id, "playback", at(date), metadata, playedMs, playedMs, 180_000, ended = true)
    private fun song(title: String, artist: String = "Mira Vale", album: String = "Violet Hour", kind: SourceKind = SourceKind.LOCAL, available: Boolean = true) =
        Track(title, TrackMetadata(title, artist, album, 180_000, listOf("Dream Pop")), listOf(TrackSource(title, kind, "/$title.flac", available = available)))
    private fun recap(events: List<Listen>, tracks: List<Track>, year: Int, now: String = "2030-01-01T00:00", calendar: ListeningCalendar = this.calendar) =
        listeningRecap(events, tracks, year, at(now), calendar)

    @Test
    fun aListenCountsInFullForTheYearItStartedInTheDevicesTimeZone() {
        val song = song("Side Streets")
        val beforeMidnight = listen(song, "2025-12-31T23:59")
        val atMidnight = listen(song, "2026-01-01T00:00")
        val events = listOf(beforeMidnight, atMidnight)
        assertEquals(100_000, assertNotNull(recap(events, listOf(song), 2025)).report.listenedMs)
        assertEquals(364, recap(events, listOf(song), 2025)?.lastDay)
        assertEquals(1, recap(events, listOf(song), 2026)?.report?.playCount)
        assertEquals(0, recap(events, listOf(song), 2026)?.firstDay)
        // The same moments lie in the new year already in Auckland, and still in the old one in New York.
        assertNull(recap(events, listOf(song), 2025, calendar = ZonedListeningCalendar(ZoneId.of("Pacific/Auckland"))))
        assertNull(recap(events, listOf(song), 2026, calendar = ZonedListeningCalendar(ZoneId.of("America/New_York"))))
        assertEquals(listOf(2026, 2025), recapYears(events, calendar))
    }

    @Test
    fun partialAndEmptyYearsSayWhichDaysTheyCover() {
        val song = song("Side Streets")
        val events = listOf(listen(song, "2026-03-14T12:00"), listen(song, "2026-10-02T12:00", playedMs = 5_000), listen(song, "2026-12-24T12:00"))
        val soFar = assertNotNull(recap(events, listOf(song), 2026, now = "2026-12-22T12:00"))
        assertFalse(soFar.complete)
        assertEquals(listOf(72, 274), listOf(soFar.firstDay, soFar.lastDay))
        // A listen shorter than a play still adds its time, and one after today is left out.
        assertEquals(1 to 105_000L, soFar.report.playCount to soFar.report.listenedMs)
        assertEquals(listOf(2 to 100_000L, 9 to 5_000L), soFar.months.withIndex().filter { it.value > 0 }.map { it.index to it.value })
        assertTrue(assertNotNull(recap(events, listOf(song), 2026, now = "2027-01-01T00:00")).complete)
        assertNull(recap(events, listOf(song), 2024))
        assertNull(recap(emptyList(), emptyList(), 2026))
        assertEquals(366, recap(listOf(listen(song, "2028-12-31T12:00")), listOf(song), 2028)?.days?.size)
    }

    @Test
    fun songsThatLeftTheLibraryKeepTheirPlaceButCannotJoinThePlaylist() {
        val kept = song("Kept")
        val removed = song("Removed", artist = "The Night Ferries", album = "Low Tide Radio")
        val missing = song("Missing file", available = false)
        val streamed = song("Streamed", kind = SourceKind.YOUTUBE)
        val retagged = removed.metadata.copy(title = "Removed, retagged")
        val events = listOf(listen(removed, "2026-02-01T12:00"), listen(removed, "2026-02-02T12:00"), listen(removed, "2026-02-03T12:00", metadata = retagged),
            listen(missing, "2026-02-04T12:00"), listen(missing, "2026-02-05T12:00"), listen(kept, "2026-02-06T12:00", metadata = TrackMetadata("Old title")),
            listen(streamed, "2026-02-07T12:00"))
        val library = listOf(kept, missing, streamed)
        val recap = assertNotNull(recap(events, library, 2026))
        assertEquals(listOf("Removed, retagged" to 3, "Missing file" to 2, "Kept" to 1, "Streamed" to 1), recap.songs.map { it.name to it.playCount })
        assertEquals(listOf("Mira Vale" to 4, "The Night Ferries" to 3), recap.artists.map { it.name to it.playCount })
        assertEquals(7, recap.report.playCount)
        assertEquals(3, recap.plays(recap.artists[1]).sum())
        assertEquals(listOf(0, 7), recap.monthlyPlays(recap.genres.single()).take(2))
        assertEquals(listOf("Kept"), recap.playlistTrackIds(library))
        // The limit applies to the songs that the playlist can take, not before them.
        val served = song("Served").copy(sources = listOf(TrackSource("server:home:1", SourceKind.SERVER, "1")))
        val mixed = assertNotNull(recap(listOf(listen(kept, "2026-03-01T12:00"), listen(kept, "2026-03-02T12:00"), listen(served, "2026-03-03T12:00")), library + served, 2026))
        assertEquals(listOf("Kept"), mixed.playlistTrackIds(library + served, limit = 1))
        assertEquals(listOf("Served"), mixed.playlistTrackIds(library + served, serverId = "home", limit = 1))
    }

    @Test
    fun genresThatAServerSplitInsideParenthesesCountAsOne() {
        val metadata = TrackMetadata("Side Streets", "Mira Vale", durationMs = 180_000,
            genres = listOf("Trance", "Techno (Raw", "Deep", "Hypnotic)", "Techno (Peak Time", "Driving)", "House", "Live (Unfinished", "Garage"))
        val song = song("Side Streets").copy(metadata = metadata)
        val recap = assertNotNull(recap(listOf(listen(song, "2026-02-01T12:00")), listOf(song), 2026))
        // A parenthesis that never closes says nothing about where the genre ends.
        assertEquals(setOf("Trance", "Techno (Raw / Deep / Hypnotic)", "Techno (Peak Time / Driving)", "House", "Live (Unfinished", "Garage"),
            recap.genres.map { it.name }.toSet())
    }

    @Test
    fun theOfferedYearIsTheLastOneDuringJanuary() {
        val years = listOf(2026, 2025, 2023)
        assertEquals(2026, suggestedRecapYear(years, at("2026-12-22T12:00"), calendar))
        assertEquals(2025, suggestedRecapYear(years, at("2026-01-31T12:00"), calendar))
        assertEquals(2026, suggestedRecapYear(years, at("2026-02-01T12:00"), calendar))
        assertEquals(2026, suggestedRecapYear(years, at("2028-05-01T12:00"), calendar))
        assertEquals(2028, suggestedRecapYear(emptyList(), at("2028-05-01T12:00"), calendar))
        assertEquals(listOf(false, true, true, false), listOf("2026-11-30T23:59", "2026-12-01T00:00", "2027-01-31T23:59", "2027-02-01T00:00")
            .map { inRecapSeason(2026, at(it), calendar) })
    }

    @Test
    fun savingTheRecapPlaylistAgainUpdatesItInsteadOfAddingAnother() = runBlocking {
        val directory = Files.createTempDirectory("recap-playlist")
        val store = openMusicStore(directory.resolve("library.db").toString())
        try {
            val playlists = Playlists(store)
            val saved = playlists.saveRecap(2026, "Your 2026 in review", "The songs you played most in 2026", ) { listOf("one", "two") }.second
            playlists.edit(saved.id, "Best of 2026", "")
            val (before, after) = playlists.saveRecap(2026, "Your 2026 in review", "The songs you played most in 2026") { listOf("two", "one", "three") }
            assertEquals(listOf(saved.id, saved.id), listOf(before?.id, after.id))
            playlists.saveRecap(2025, "Your 2025 in review", "The songs you played most in 2025") { listOf("one") }
            assertEquals(mapOf("Best of 2026" to listOf("two", "one", "three"), "Your 2025 in review" to listOf("one")), playlists.all().associate { it.name to it.trackIds })
            // Published to a music server, it can take only the songs that server has.
            store.put("playlist:${saved.id}", "playlists", after.copy(server = PlaylistServer("home", "7", "Best of 2026", emptyList(), "fixture")))
            assertFailsWith<IllegalArgumentException> { playlists.saveRecap(2026, "", "") { serverId -> assertEquals("home", serverId); emptyList() } }
            store.put("playlist:${saved.id}", "playlists", after)
            playlists.delete(saved.id)
            // A music server or a paired device may still have to delete that one, so the next must not take its ID.
            val (none, next) = playlists.saveRecap(2026, "Your 2026 in review", "") { listOf("one") }
            assertNull(none)
            assertNotEquals(saved.id, next.id)
            assertEquals(2, playlists.all().size)
            assertFailsWith<IllegalArgumentException> { playlists.saveRecap(2024, "Your 2024 in review", "") { emptyList() } }
            Unit
        } finally { store.close(); directory.toFile().deleteRecursively() }
    }
}
