package me.d3sox.nevumi.history

import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.playback.PlaybackStatus
import me.d3sox.nevumi.storage.openMusicStore
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.*

class ListeningReportTest {
    @Test
    fun recommendationsFavorUnheardSongsFromListenedArtistsAndGenresAndAvoidRecentReplays() = runBlocking {
        val directory = Files.createTempDirectory("listening-recommendations")
        val store = openMusicStore(directory.resolve("library.db").toString())
        try {
            val library = MusicLibrary(store)
            suspend fun song(title: String, artist: String, genres: List<String>, available: Boolean = true) =
                library.importTrack(TrackMetadata(title, artist, durationMs = 20_000, genres = genres),
                    TrackSource(title, SourceKind.LOCAL, "/$title.flac", available = available))
            val seed = song("Heard favorite", "Favorite artist", listOf("Ambient", "ambient"))
            val other = song("Heard other", "Other artist", listOf("Rock"))
            val artist = song("New favorite artist", "Favorite artist", listOf("Ambient"))
            val genre = song("New ambient", "New artist", listOf("ambient"))
            val rock = song("New rock", "New artist", listOf("Rock"))
            song("Unrelated", "Unrelated artist", listOf("Pop"))
            song("Unavailable", "Favorite artist", listOf("Ambient"), available = false)
            var wall = 1_800_000_000_000L
            var elapsed = 0L
            val history = ListeningHistory(store, library, wallClock = { wall }, elapsedClock = { elapsed })
            for ((index, track) in listOf(seed, seed, seed, other).withIndex()) {
                val playing = PlaybackStatus(track.id, playing = true, playbackId = "listen-$index", durationMs = 20_000)
                history.record(playing); elapsed += 10_000; history.record(playing.copy(playing = false, ended = true))
            }
            val tracks = library.tracks()
            suspend fun recommend(songs: List<Track>, limit: Int = 20) = listeningRecommendations(history.all(), songs, limit, now = wall)
            assertEquals(listOf(artist.id, genre.id, rock.id), recommend(tracks).map { it.track.id })
            assertEquals(ListeningRecommendation.Reason.ARTIST to "Favorite artist", recommend(tracks).first().let { it.reason to it.name })
            assertEquals(ListeningRecommendation.Reason.GENRE to "Ambient", recommend(tracks)[1].let { it.reason to it.name })
            assertEquals(listOf(artist.id, genre.id), recommend(tracks, limit = 2).map { it.track.id })
            assertEquals(listOf(genre.id), recommend(listOf(genre)).map { it.track.id })
            wall += 8 * 86_400_000L
            // Songs already heard come last, the one by another artist first since the favorite artist was just picked.
            assertEquals(listOf(artist.id, genre.id, rock.id, other.id, seed.id), recommend(tracks).map { it.track.id })
            history.clear()
            assertEquals(emptyList(), recommend(tracks))
            assertFailsWith<IllegalArgumentException> { recommend(tracks, limit = 0) }
            Unit
        } finally { store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun recommendationsFollowCurrentTasteAndMixArtistsDespiteAnOldFavorite() {
        val now = 1_800_000_000_000L
        val day = 86_400_000L
        fun song(title: String, artist: String) = Track("$artist/$title", TrackMetadata(title, artist, durationMs = 200_000),
            listOf(TrackSource("$artist/$title", SourceKind.LOCAL, "/$artist/$title.flac")))
        fun plays(artist: String, count: Int, daysAgo: Int) = (1..count).map {
            Listen("$artist-$daysAgo-$it", "heard-$artist", "$artist-$it", now - daysAgo * day, TrackMetadata("Heard", artist), playedMs = 200_000, durationMs = 200_000)
        }
        val current = (1..6).map { "Artist $it" }
        val tracks = (listOf("Old favorite") + current).flatMap { artist -> (1..30).map { song("Song $it", artist) } }
        val old = plays("Old favorite", 3_000, daysAgo = 6 * 365)
        fun artists(listens: List<Listen>, at: Long = now) = listeningRecommendations(listens, tracks, now = at).map { it.track.metadata.artist }

        val recent = artists(old + current.flatMap { plays(it, 20, daysAgo = 30) })
        assertEquals(20, recent.size)
        assertEquals(current.toSet(), recent.take(6).toSet())
        assertTrue(recent.count { it == "Old favorite" } <= 1, "$recent")

        // Even without newer listens, one artist neither fills the list nor plays twice in a row.
        val imported = artists(old + current.flatMap { plays(it, 100, daysAgo = 6 * 365) })
        assertEquals("Old favorite", imported.first())
        assertEquals((current + "Old favorite").toSet(), imported.toSet())
        assertTrue(imported.count { it == "Old favorite" } <= 6, "$imported")
        assertTrue(imported.zipWithNext().none { (a, b) -> a == b }, "$imported")

        // Even two artists take turns, though one was played far more.
        val two = listeningRecommendations(old + plays("Artist 1", 1, daysAgo = 6 * 365), tracks.filter { it.metadata.artist in setOf("Old favorite", "Artist 1") }, now = now)
        assertTrue(two.zipWithNext().none { (a, b) -> a.name == b.name }, "$two")

        // A library with nothing else still fills the list, with other songs on another day.
        assertEquals(20, artists(old).size)
        fun titles(at: Long) = listeningRecommendations(old, tracks, now = at).map { it.track.id }
        assertEquals(titles(now), titles(now + 60_000))
        assertNotEquals(titles(now), titles(now + day))
    }

    @Test
    fun recommendationsHoldOneCopyOfASongAndNoneOfRecentlyPlayedOnes() {
        val now = 1_800_000_000_000L
        fun song(id: String, title: String, artist: String) = Track(id, TrackMetadata(title, artist),
            listOf(TrackSource(id, SourceKind.LOCAL, "/$id.flac")))
        val tracks = listOf(song("a", "absolute in doubt (feat. Guest)", "Singer"), song("b", "Absolute in Doubt (feat. Guest)", "Singer, Guest"),
            song("c", "Absolute in Doubt", "Singer"), song("d", "Played (feat. Guest)", "Singer"), song("e", "Another", "Singer"))
        val listens = listOf(Listen("1", "elsewhere", "1", now - 86_400_000L, TrackMetadata("Played", "Singer"), playedMs = 200_000, durationMs = 200_000))
        val ids = listeningRecommendations(listens, tracks, now = now).map { it.track.id }
        assertEquals(2, ids.size, "$ids")
        assertTrue("e" in ids && "d" !in ids, "$ids")
        // A song counts as heard whichever copy was played, so one never heard comes first.
        val earlier = listOf(listens.single().copy(startedAt = now - 30 * 86_400_000L, metadata = TrackMetadata("Absolute in Doubt", "Singer")))
        assertEquals(listOf("d", "e"), listeningRecommendations(earlier, tracks, now = now).map { it.track.id }.take(2).sorted())
    }

    @Test
    fun recommendationsKeepSongsOfAnArtistApartWhenAllShareAGenre() {
        val now = 1_800_000_000_000L
        fun song(title: String, artist: String, vararg genres: String) = Track("$artist/$title", TrackMetadata(title, artist, genres = genres.toList()),
            listOf(TrackSource("$artist/$title", SourceKind.LOCAL, "/$artist/$title.flac")))
        val tracks = (1..3).map { song("Song $it", "A", "Rock", "Pop", "Jazz") } + listOf("B", "C", "D").map { song("Song", it, "Rock") }
        val listens = listOf(Listen("1", "elsewhere", "1", now - 30 * 86_400_000L,
            TrackMetadata("Heard", "Singer", genres = listOf("Rock", "Pop", "Jazz")), playedMs = 200_000, durationMs = 200_000))
        val artists = listeningRecommendations(listens, tracks, now = now).map { it.track.metadata.artist }
        assertEquals("A", artists.first())
        assertEquals(setOf("A", "B", "C", "D"), artists.take(4).toSet())
    }

    @Test
    fun timeRangesAndGroupsCountActualListeningWithoutDoubleCountingMultiGenreSongs() = runBlocking {
        val directory = Files.createTempDirectory("listening-report")
        val store = openMusicStore(directory.resolve("library.db").toString())
        try {
            val library = MusicLibrary(store)
            val first = library.importTrack(TrackMetadata("First", "Artist", "Shared title", durationMs = 20_000,
                genres = listOf("Ambient", "Electronic", "ambient")), TrackSource("first", SourceKind.LOCAL, "/first.flac"))
            val second = library.importTrack(TrackMetadata("Second", "Other artist", "Shared title", durationMs = 20_000,
                genres = listOf("Ambient")), TrackSource("second", SourceKind.LOCAL, "/second.flac"))
            var wall = 1_800_000_000_000L
            var elapsed = 0L
            val history = ListeningHistory(store, library, wallClock = { wall }, elapsedClock = { elapsed })
            suspend fun listen(track: Track, id: String, milliseconds: Long) {
                val playing = PlaybackStatus(track.id, playing = true, playbackId = id, durationMs = 20_000)
                history.record(playing); elapsed += milliseconds; history.record(playing.copy(playing = false, ended = true))
            }
            listen(second, "old", 10_000)
            wall += 8 * 86_400_000L
            listen(first, "recent", 12_000)
            listen(second, "partial", 2_000)
            val tracks = library.tracks()
            suspend fun report(songs: List<Track>, period: ListeningPeriod = ListeningPeriod.ALL_TIME) = listeningReport(history.all(), songs, period, now = wall)
            val report = report(tracks, ListeningPeriod.LAST_7_DAYS)
            assertEquals(1, report.playCount)
            assertEquals(14_000, report.listenedMs)
            assertEquals(listOf(first.id), report.songs.filter { it.playCount > 0 }.flatMap { it.trackIds })
            assertEquals(1, report.genres.single { it.name == "Ambient" }.playCount)
            assertEquals(14_000, report.genres.single { it.name == "Ambient" }.listenedMs)
            assertEquals(12_000, report.genres.single { it.name == "Electronic" }.listenedMs)
            assertEquals(2, report.albums.size) // Identically named albums by different artists remain distinct.
            assertEquals(listOf("Artist", "Other artist"), report.artists.map { it.name })
            val all = report(tracks)
            assertEquals(2, all.playCount)
            assertEquals(24_000, all.listenedMs)
            assertEquals(2, all.genres.single { it.name == "Ambient" }.playCount)
            assertEquals(1, report(listOf(first), ListeningPeriod.LAST_30_DAYS).playCount)
            wall += 366 * 86_400_000L
            assertEquals(0, report(tracks, ListeningPeriod.LAST_365_DAYS).playCount)
            assertEquals(2, report(tracks).playCount)
        } finally { store.close(); directory.toFile().deleteRecursively() }
    }
}
