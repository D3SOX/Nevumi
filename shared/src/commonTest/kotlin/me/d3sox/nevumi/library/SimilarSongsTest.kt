package me.d3sox.nevumi.library

import me.d3sox.nevumi.history.Listen
import me.d3sox.nevumi.playlists.Playlist
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SimilarSongsTest {
    private fun song(id: String, artist: String, title: String = id, album: String = "", genres: List<String> = emptyList(), minutes: Int = 3, available: Boolean = true) =
        Track(id, TrackMetadata(title, artist, album, minutes * 60_000L, genres), listOf(TrackSource("source:$id", SourceKind.LOCAL, "/$id", available)))

    private fun played(vararg sessions: List<String>) = sessions.flatMapIndexed { session, songs ->
        songs.mapIndexed { place, id ->
            Listen("$session:$place", id, "$session:$place", session * 86_400_000L + place * 180_000L, TrackMetadata(id), 180_000, 180_000, 180_000, true)
        }
    }

    private fun radio(tracks: List<Track>, listens: List<Listen> = emptyList(), playlists: List<Playlist> = emptyList(), limit: Int = 50, seed: String = tracks.first().id) =
        SimilarSongs(tracks, playlists, emptyMap(), ArtistSplitting()).let { it.radio(seed, it.playedTogether(listens), limit, Random(1)) }.map { it.id }

    @Test fun findsWhatIsPlayedAndKeptTogether() {
        val tracks = listOf(song("seed", "A"), song("playedNext", "B"), song("sharedList", "C"), song("otherSession", "D"), song("unrelated", "E"))
        val found = radio(tracks, played(listOf("seed", "playedNext"), listOf("otherSession", "unrelated")), listOf(Playlist("p", "P", listOf("seed", "sharedList"))))
        assertEquals("seed", found.first())
        assertEquals(setOf("seed", "playedNext", "sharedList"), found.toSet())
    }

    @Test fun aSongPlayedAloneIsFoundByItsArtist() {
        assertEquals(listOf("seed", "same"), radio(listOf(song("seed", "A"), song("same", "A"), song("other", "B")), played(listOf("seed"), listOf("other"))))
    }

    @Test fun reachesSongsThroughThoseInBetween() {
        val between = (0 until 8).map { song("between$it", "Between $it") }
        val tracks = listOf(song("seed", "A"), song("reached", "C"), song("unrelated", "D")) + between
        val sessions = between.flatMap { listOf(listOf("seed", it.id), listOf(it.id, "reached")) }
        val found = radio(tracks, played(*List(5) { sessions }.flatten().toTypedArray()))
        assertEquals((between.map { it.id } + "seed" + "reached").toSet(), found.toSet())
    }

    @Test fun songsWithoutAnArtistOrARealGenreAreNotAlike() {
        assertEquals(emptyList(), radio(listOf(song("seed", ""), song("nameless", ""), song("various", "Various Artists"))))
        assertEquals(emptyList(), radio(listOf(song("seed", "Various Artists", genres = listOf("Other")), song("sampler", "Various Artists", genres = listOf("Other")))))
    }

    @Test fun knowsArtistsByTheirWholeName() {
        val credits = SongCredits(ArtistSplitting())
        assertTrue(credits.match(TrackMetadata("Song", "Low"), "Someone & Low"))
        assertFalse(credits.match(TrackMetadata("Song", "Low"), "Slowdive"))
        for (symbols in listOf("!!!", "X")) assertFalse(credits.match(TrackMetadata("Song", symbols), "Slowdive"), symbols)
        assertTrue(credits.match(TrackMetadata("Song"), "Slowdive"), "Nothing tells who made it")
        assertEquals(setOf("seed", "same"), radio(listOf(song("seed", "!!!"), song("same", "!!!"), song("other", "Slowdive"))).toSet())
    }

    @Test fun readsGenresHoweverTheyAreWritten() {
        val tracks = listOf(song("seed", "A", genres = listOf("UKG")), song("spelled", "B", genres = listOf("Dance; UK Garage")), song("joined", "C", genres = listOf("House/ukgarage")),
            song("other", "D", genres = listOf("Metal")))
        assertEquals(setOf("seed", "spelled", "joined"), radio(tracks).toSet())
        assertEquals(emptyList(), radio(listOf(song("seed", "A", genres = listOf("-")), song("other", "B", genres = listOf("-")))))
    }

    @Test fun keepsVarietyWhereThereIsEnough() {
        val tracks = (0 until 20).flatMap { artist -> (0 until 15).map { song("$artist-$it", "Artist $artist", album = "Album ${it / 5}", genres = listOf("House")) } }
        val found = radio(tracks).map { id -> tracks.first { it.id == id }.metadata }
        assertTrue(found.size >= 25)
        assertTrue(found.drop(1).groupingBy { it.artist }.eachCount().values.all { it <= 8 })
        assertTrue(found.drop(1).groupingBy { it.artist + it.album }.eachCount().values.all { it <= 2 })
        assertTrue(found.windowed(4).all { songs -> songs.distinctBy { it.artist }.size == 4 }, "The same artist returns only after three others")
    }

    @Test fun anArtistFeaturedOrRemixingCountsToo() {
        val tracks = listOf(song("seed", "Lead")) + (0 until 20).map { song("feature$it", "Guest $it & Lead", genres = listOf("Pop")) } +
            (0 until 40).map { song("other$it", "Other $it", genres = listOf("Pop")) } + song("remix", "Someone", "Song (Lead Remix)")
        val found = radio(tracks, playlists = listOf(Playlist("p", "P", tracks.map { it.id })))
        assertTrue("remix" in radio(listOf(tracks.first(), tracks.last())))
        assertEquals(5, found.drop(1).count { it == "remix" || it.startsWith("feature") })
    }

    @Test fun aSmallLibraryOfOneArtistStillGivesARadio() {
        assertEquals(15, radio((0 until 40).map { song("$it", "Only") }).size)
    }

    @Test fun listsASongOnceWhateverItsVersion() {
        val tracks = listOf(song("seed", "A", "Song"), song("remaster", "A", "Song - 2011 Remaster"), song("extended", "A", "Song (Extended Mix)"), song("live", "A", "Other (Live)"), song("studio", "A", "Other"))
        val found = radio(tracks)
        assertEquals(2, found.size)
        assertTrue(found.last() == "live" || found.last() == "studio")
        assertEquals("intro", workTitle("(Intro)"))
        for (title in listOf("Track (Other Remix) Extended Mix", "Track", "Track - Other Remix", "Track - 2011 Remaster", "Track - Remastered 2011", "Track - Live at the Arena", "Track - Original",
            "Track (feat. Guest) [Official Video]", "Track feat. Guest - Radio Edit", "Track (with Guest)", "Track (Remixed by Other)"))
            assertEquals("track", workTitle(title), title)
        // Other brackets tell songs apart.
        assertEquals(3, radio(listOf(song("one", "A", "Wall (Part 1)"), song("two", "A", "Wall (Part 2)"), song("reprise", "A", "Wall (Reprise)"))).size)
        // An uploader's title may begin with the artist, but what follows a dash can also be a part of the title.
        assertEquals(2, radio(listOf(song("seed", "Uploader"), song("upload", "Uploader", "Someone - Track (Uploader Remix) Extended Mix"), song("copy", "Uploader", "Track"), song("known", "Someone"))).size)
        assertEquals(3, radio(listOf(song("seed", "A"), song("one", "A", "One - Intro"), song("two", "A", "Two - Intro"))).size)
    }

    @Test fun leavesOutWhatCannotOrShouldNotPlay() {
        val tracks = listOf(song("seed", "A"), song("gone", "A", available = false), song("skit", "A", minutes = 0).let { it.copy(metadata = it.metadata.copy(durationMs = 20_000)) },
            song("episode", "A").let { it.copy(sources = it.sources + TrackSource("podcast", SourceKind.PODCAST, "/episode")) },
            song("mix", "A", minutes = 70), song("set", "A", minutes = 90), song("fine", "A"))
        assertEquals(listOf("seed", "fine"), radio(tracks))
        assertTrue("set" in radio(tracks, seed = "mix"), "A long mix goes with others")
    }

    @Test fun staysTheSameForTheSameRandom() {
        val tracks = (0 until 200).map { song("$it", "Artist $it", genres = listOf("House")) }
        assertEquals(radio(tracks), radio(tracks))
        assertFalse(radio(tracks).isEmpty())
    }

    @Test fun endsWhereNothingSpeaksForMoreSongs() {
        val everything = (0 until 3_000).map { song("any$it", "Any $it") }
        val tracks = listOf(song("seed", "A")) + (0 until 12).map { song("close$it", "Close $it") } + everything
        val found = radio(tracks, playlists = listOf(Playlist("mood", "Mood", tracks.take(13).map { it.id }), Playlist("all", "All", tracks.map { it.id })))
        assertEquals(tracks.take(13).map { it.id }.toSet(), found.toSet())
    }
}
