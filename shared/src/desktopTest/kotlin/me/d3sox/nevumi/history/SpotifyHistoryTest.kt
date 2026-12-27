package me.d3sox.nevumi.history

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.storage.MusicStore
import me.d3sox.nevumi.storage.openMusicStore
import okio.Buffer
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*

class SpotifyHistoryTest {
    private val start = Instant.parse("2026-01-31T18:00:00Z").epochSecond

    private fun withStore(test: suspend (MusicStore) -> Unit) = runBlocking {
        val directory = Files.createTempDirectory("spotify-history")
        val store = openMusicStore(directory.resolve("library.db").toString())
        try { test(store) } finally { store.close(); directory.toFile().deleteRecursively() }
    }

    /** A play in the extended streaming history that ended [second] seconds after [start]. */
    private fun extended(second: Long, playedMs: Long, title: String?, reason: String = "trackdone") =
        """{"ts":"${Instant.ofEpochSecond(start + second)}","username":"fixture","ms_played":$playedMs,"ip_addr":"192.0.2.1","master_metadata_track_name":${title?.let { "\"$it\"" }},
        "master_metadata_album_artist_name":"Mira Vale","master_metadata_album_album_name":"Violet Hour","episode_name":null,"reason_end":"$reason","skipped":null}"""
    /** The same in the account data, which cuts off the seconds. */
    private fun account(second: Long, playedMs: Long, title: String) =
        """{"endTime":"${Instant.ofEpochSecond(start + second).toString().take(16).replace('T', ' ')}","artistName":"Mira Vale","trackName":"$title","msPlayed":$playedMs}"""
    private fun json(vararg plays: String) = Buffer().writeUtf8(plays.joinToString(",\n", "[\n", "\n]"))
    private fun zip(vararg files: Pair<String, String>) = Buffer().write(ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { zip -> for ((name, text) in files) { zip.putNextEntry(ZipEntry(name)); zip.write(text.encodeToByteArray()) } }
    }.toByteArray())

    @Test
    fun aZipAddsWhatWasListenedOfEachSong() = withStore { store ->
        val library = MusicLibrary(store)
        val history = ListeningHistory(store, library)
        val song = library.importTrack(TrackMetadata("Glass Harbour", "Mira Vale", "Violet Hour", 240_000), TrackSource("own", SourceKind.LOCAL, "/own.flac"))
        val export = zip("MyData/ReadMeFirst.pdf" to "PDF", "MyData/Userdata.json" to """{"username":"fixture"}""",
            "MyData/Streaming_History_Audio_2025-2026_1.json" to json(extended(4_000, 35_000, "Elsewhere", "fwdbtn"), extended(300, 239_500, "Glass Harbour - 2011 Remaster")).readUtf8(),
            // A podcast episode, a skipped song and another play of the song that is not in the library.
            "MyData/endsong_0.json" to json(extended(5_000, 900_000, null), extended(5_100, 4_000, "Glass Harbour", "fwdbtn"), extended(6_000, 180_000, "Elsewhere")).readUtf8())
        assertEquals(3, history.spotify.import(export))
        val listens = history.all().sortedBy { it.startedAt }
        assertEquals(listOf(239_500L, 35_000, 180_000), listens.map { it.listenedMs })
        assertEquals(song.id, listens.first().trackId)
        assertEquals((start + 300) * 1_000 - 239_500 - 500, listens.first().startedAt)
        // The play that reached the end tells how long the unknown song is, so the short one is only a partial listen.
        assertEquals(listOf(180_000L, 180_000), listens.drop(1).map { it.durationMs })
        assertEquals(listOf(true, false, true), listens.map { it.qualified })
        assertTrue(listens.none { it.fromService })
        assertEquals(SpotifyPlays(3, listens.first().startedAt, listens.last().startedAt), history.spotify.observe().first())
        // They are no recorded listens, so they are neither scrobbled nor synced, and they can leave again.
        assertEquals(emptyList(), history.recorded())
        history.spotify.remove()
        assertEquals(emptyList(), history.all())
        assertNull(history.spotify.observe().first())
    }

    @Test
    fun overlappingExportsAddEachPlayOnce() = withStore { store ->
        val history = ListeningHistory(store, MusicLibrary(store))
        val plays = listOf(200L to 180_000L, 430L to 180_000L, 700L to 95_250L)
        assertEquals(3, history.spotify.import(json(plays.joinToString(",") { (second, ms) -> account(second, ms, "Glass Harbour") })))
        val later = plays + (9_000L to 180_000L)
        assertEquals(1, history.spotify.import(json(later.joinToString(",") { (second, ms) -> extended(second, ms, "Glass Harbour") })))
        assertEquals(0, history.spotify.import(json(account(200, 180_000, "Glass Harbour"))))
        val listens = history.all().sortedBy { it.startedAt }
        // The extended history is more exact and names the album.
        assertEquals(later.map { (second, ms) -> start + second - (ms + 999) / 1_000 }, listens.map { it.startedAt / 1_000 })
        assertTrue(listens.all { it.metadata.album == "Violet Hour" })
    }

    @Test
    fun aShortSongOnRepeatCountsEachTime() = withStore { store ->
        val history = ListeningHistory(store, MusicLibrary(store))
        val ends = listOf(60L, 105, 150)
        assertEquals(3, history.spotify.import(json(ends.joinToString(",") { extended(it, 45_000, "Interlude") })))
        // Another export can round the ends up.
        assertEquals(0, history.spotify.import(json(ends.joinToString(",") { extended(it + 1, 45_000, "Interlude") })))
        assertEquals(0, history.spotify.import(json(ends.joinToString(",") { account(it, 45_000, "Interlude") })))
    }

    @Test
    fun aScrobbledPlayIsMeasuredAgainstThoseFromSpotify() = withStore { store ->
        val library = MusicLibrary(store)
        val history = ListeningHistory(store, library)
        library.importTrack(TrackMetadata("Glass Harbour", "Mira Vale", "Violet Hour", 240_000), TrackSource("own", SourceKind.LOCAL, "/own.flac"))
        // Stopped after 35 seconds, which ListenBrainz still has, then played on another player. The last song began before a scrobbled one was over.
        history.spotify.import(json(extended(35, 35_000, "Glass Harbour", "fwdbtn"), extended(1_380, 200_000, "Elsewhere")))
        store.put("lastfm-plays:fixture:0", SERVICE_PLAYS, ServicePlays("fixture", 0, listOf(1L, 60, 1_000).map { ServicePlay(start + it, "Mira Vale", "Glass Harbour") }))
        assertEquals(listOf(SPOTIFY_ORIGIN to 35_000L, SERVICE_ORIGIN to 240_000L, SERVICE_ORIGIN to 180_000L, SPOTIFY_ORIGIN to 200_000L),
            history.all().sortedBy { it.startedAt }.map { it.originDeviceId to it.listenedMs })
    }

    @Test
    fun aPlayThatNevumiOrAScrobblerAlsoHasCountsOnce() = withStore { store ->
        val library = MusicLibrary(store)
        val history = ListeningHistory(store, library)
        val song = library.importTrack(TrackMetadata("Glass Harbour", "Mira Vale", "Violet Hour", 240_000), TrackSource("own", SourceKind.LOCAL, "/own.flac"))
        history.import(listOf(Listen("own", song.id, "own", start * 1_000 + 456, song.metadata, 240_000, 240_000, 240_000, ended = true)))
        history.spotify.import(json(extended(240, 239_000, "Glass Harbour"), extended(1_200, 200_000, "Glass Harbour", "fwdbtn")))
        // Last.fm heard about both plays from Spotify, and about one from another app.
        store.put("lastfm-plays:fixture:0", SERVICE_PLAYS, ServicePlays("fixture", 0, listOf(0L, 1_001, 5_000).map { ServicePlay(start + it, "Mira Vale", "Glass Harbour") }))
        assertEquals(listOf(null to 240_000L, SPOTIFY_ORIGIN to 200_000L, SERVICE_ORIGIN to 240_000L),
            history.all().sortedBy { it.startedAt }.map { it.originDeviceId to it.listenedMs })
        // Restored from a backup with the plays of another export.
        history.import(listOf(Listen("restored", song.id, "restored", start * 1_000 + 999_000, TrackMetadata("Glass Harbour (Edit)", "Vale, Mira"), 200_000, 200_000, ended = true, originDeviceId = "backup")))
        assertEquals(listOf(null, "backup", SERVICE_ORIGIN), history.all().sortedBy { it.startedAt }.map { it.originDeviceId })
        history.clear()
        assertNull(history.spotify.observe().first())
    }

    @Test
    fun aStoppedPlayInTheAccountDataMatchesItsScrobble() = withStore { store ->
        val history = ListeningHistory(store, MusicLibrary(store))
        // The last two end in the first and the last second of a minute.
        val starts = listOf(0L, 1_000, 2_015, 4_045, 5_064)
        history.spotify.import(json(starts.joinToString(",") { account(it + 35, 35_000, "Glass Harbour") }))
        store.put("lastfm-plays:fixture:0", SERVICE_PLAYS, ServicePlays("fixture", 0, starts.map { ServicePlay(start + it, "Mira Vale", "Glass Harbour", durationMs = 240_000) }))
        assertEquals(starts.map { SPOTIFY_ORIGIN }, history.all().map { it.originDeviceId })
    }

    @Test
    fun otherFilesAreRejectedAndChangeNothing() = withStore { store ->
        val spotify = ListeningHistory(store, MusicLibrary(store)).spotify
        val valid = json(extended(300, 200_000, "Glass Harbour")).readUtf8()
        for (file in listOf(zip("notes.json" to "[]"), Buffer().writeUtf8("no JSON"), Buffer(), json("""{"title":"Glass Harbour"}"""),
            Buffer().writeUtf8("""{"format":"nevumi-backup"}"""), zip("endsong_0.json" to valid, "endsong_1.json" to valid.dropLast(20))))
            assertFailsWith<SpotifyExportException> { spotify.import(file) }
        assertNull(spotify.observe().first())
    }
}
