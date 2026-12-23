package me.d3sox.nevumi.history

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.security.CredentialVault
import me.d3sox.nevumi.storage.MusicStore
import me.d3sox.nevumi.storage.openMusicStore
import java.nio.file.Files
import kotlin.test.*

class LastFmHistoryTest {
    private val start = 1_780_000_000L
    private fun song(title: String, artist: String = "Mira Vale", album: String = "Violet Hour", durationMs: Long = 240_000, kind: SourceKind = SourceKind.LOCAL) =
        Track("$artist/$title/$album", TrackMetadata(title, artist, album, durationMs), listOf(TrackSource("$artist/$title/$album", kind, "/$title.flac")))
    private fun recorded(track: Track, second: Long, id: String = "recorded-$second") =
        Listen(id, track.id, id, second * 1_000 + 456, track.metadata, 240_000, 240_000, 240_000, ended = true)

    private fun withStore(test: suspend (MusicStore) -> Unit) = runBlocking {
        val directory = Files.createTempDirectory("lastfm-history")
        val store = openMusicStore(directory.resolve("library.db").toString())
        try { connect(store, "fixture"); test(store) } finally { store.close(); directory.toFile().deleteRecursively() }
    }
    private suspend fun connect(store: MusicStore, id: String) =
        store.put("scrobbling-profile:$id", "scrobbling-profiles", ScrobblingProfile(id, ScrobblingService.LASTFM, id, "", enabledSince = 0))

    /** Last.fm as it pages: [size] plays at a time, newest first, that started from the first until before the second time. */
    private class Account(var plays: List<LastFmPlay>, private val size: Int = 2) {
        var requests = 0
        var failAt: Int? = null
        fun read(from: Long, until: Long, page: Int): LastFmPage {
            if (++requests == failAt) throw ScrobbleException(ScrobbleFailure.RETRYABLE, "Last.fm request failed: code 29")
            val matching = plays.filter { it.at in from..<until }.sortedByDescending { it.at }
            return LastFmPage(matching.drop((page - 1) * size).take(size), (matching.size + size - 1) / size, matching.size)
        }
    }

    @Test
    fun playsLinkToTheLibrarySongHoweverItsTitleIsWritten() {
        val plain = song("Glass Harbour")
        val single = song("Afterimage", album = "Afterimage")
        val album = song("Afterimage", album = "Collected")
        val streamed = song("Glass Harbour", album = "Glass Harbour", kind = SourceKind.YOUTUBE)
        val duet = song("Slow Signal", artist = "Mira Vale feat. Oskar Lindqvist")
        val tracks = listOf(streamed, plain, single, album, duet)
        fun linked(artist: String, title: String, album: String = "") = lastFmListens(listOf(LastFmPlay(start, artist, title, album)), tracks).single().trackId
        assertEquals(plain.id, linked("mira vale", "Glass Harbour - 2011 Remaster"))
        assertEquals(plain.id, linked("Mira Vále", "Glass Harbour (feat. The Night Ferries)"))
        assertEquals(album.id, linked("Mira Vale", "Afterimage", "Collected"))
        assertEquals(duet.id, linked("Mira Vale", "Slow Signal"))
        // Another recording is another song, and spellings of an unknown one stay together.
        assertNotEquals(plain.id, linked("Mira Vale", "Glass Harbour (Live)"))
        assertEquals(linked("Nobody", "Elsewhere"), linked("NOBODY", "Elsewhere (Remastered 2020)"))
        assertNotEquals(linked("!!!", "???"), linked("???", "!!!"))
    }

    @Test
    fun listeningTimeIsTheSongsLengthUnlessTheNextOneStartedSooner() {
        val song = song("Glass Harbour")
        fun play(second: Long, title: String = "Glass Harbour") = LastFmPlay(start + second, "Mira Vale", title)
        // At 184 another scrobbler reports the play from 180 again, which must not cut that one short.
        val plays = listOf(play(0), play(180), play(184), play(1_000), play(1_010, "Elsewhere"), play(2_000, "Elsewhere"))
        val listens = lastFmListens(plays, listOf(song))
        // Last.fm heard at least half of every song it lists.
        assertEquals(listOf(180_000L, 240_000, 120_000, 210_000, 210_000), listens.map { it.listenedMs })
        assertTrue(listens.all { it.qualified && it.fromLastFm })
    }

    @Test
    fun aPlayThatNevumiOrAnotherScrobblerReportedCountsOnce() {
        val song = song("Glass Harbour")
        val other = song("Afterimage")
        val own = listOf(recorded(song, start), recorded(other, start + 5_000))
        fun kept(plays: List<LastFmPlay>) = newListens(lastFmListens(plays, listOf(song, other)), own).map { it.startedAt / 1_000 - start }
        fun kept(vararg plays: LastFmPlay) = kept(plays.toList())
        assertEquals(emptyList(), kept(LastFmPlay(start, "Mira Vale", "Glass Harbour")))
        // Last.fm corrected the artist or the title, while another device can have started another song in the same second.
        assertEquals(emptyList(), kept(LastFmPlay(start, "Vale, Mira", "Glass Harbour")))
        assertEquals(emptyList(), kept(LastFmPlay(start, "Mira Vale", "Glass Harbor")))
        assertEquals(listOf(0L), kept(LastFmPlay(start, "Juno Okafor", "Marigold")))
        assertEquals(emptyList(), kept(LastFmPlay(start + 90, "Mira Vale", "Glass Harbour")))
        assertEquals(listOf(-240L, 240), kept(LastFmPlay(start - 240, "Mira Vale", "Glass Harbour"), LastFmPlay(start + 240, "Mira Vale", "Glass Harbour")))
        assertEquals(listOf(90L), kept(LastFmPlay(start + 90, "Mira Vale", "Afterimage")))
        // Nobody knows how long an unknown song is, so a short one may well have played again.
        assertEquals(listOf(7_000L, 7_070, 7_140), kept(listOf(7_000L, 7_004, 7_070, 7_140).map { LastFmPlay(start + it, "Nobody", "Interlude") }))
        assertEquals(listOf(9_000L), kept(LastFmPlay(start + 9_000, "Mira Vale", "Afterimage"), LastFmPlay(start + 9_004, "Mira Vale", "Afterimage - Remastered")))
    }

    @Test
    fun aSongStoppedEarlyDoesNotHideAPlaySoonAfterIt() {
        val song = song("Glass Harbour")
        val stopped = recorded(song, start).copy(listenedMs = 1_000, playedMs = 1_000)
        val later = lastFmListens(listOf(LastFmPlay(start + 60, "Mira Vale", "Glass Harbour")), listOf(song))
        assertEquals(later, newListens(later, listOf(stopped)))
        assertEquals(emptyList(), newListens(later, listOf(stopped.copy(ended = false))))
    }

    @Test
    fun aPlaySoonAfterTheRunningSongAppearsOnceThatSongIsStoppedEarly() = withStore { store ->
        val library = MusicLibrary(store)
        val history = ListeningHistory(store, library)
        val song = library.importTrack(TrackMetadata("Glass Harbour", "Mira Vale", durationMs = 240_000), TrackSource("own", SourceKind.LOCAL, "/own.flac"))
        val stopped = recorded(song, start).copy(listenedMs = 1_000, playedMs = 1_000)
        store.put("lastfm-plays:fixture:0", LASTFM_PLAYS, LastFmPlays("fixture", 0, listOf(LastFmPlay(start + 60, "Mira Vale", "Glass Harbour"))))
        store.put("listen:${stopped.id}", "listens", stopped.copy(ended = false))
        assertEquals(1, history.all().size)
        store.put("listen:${stopped.id}", "listens", stopped)
        assertEquals(2, history.all().size)
    }

    @Test
    fun anInterruptedImportGoesOnWhereItStoppedAndLaterChecksAddLatePlays() = withStore { store ->
        val account = Account((0L..6).map { LastFmPlay(start + it * 300, "Mira Vale", "Song $it") } + LastFmPlay(start + 900, "Echo", "Same second") + LastFmPlay(12, "Nova", "Unset clock"))
        var now = (start + 10_000) * 1_000
        val history = LastFmHistory(store, { now }) { _, from, until, page -> account.read(from, until, page) }
        suspend fun stored() = store.list<LastFmPlays>(LASTFM_PLAYS).flatMap { it.plays }.map { it.title }.sorted()
        // The request to include an account can come after its disconnection.
        history.include("disconnected")
        history.refresh()
        assertEquals(0, account.requests)
        history.include("fixture")
        account.failAt = 3
        assertFalse(history.refresh())
        val interrupted = history.observe().first().single()
        assertTrue(interrupted.importing)
        assertEquals("Last.fm request failed: code 29", interrupted.error)
        assertEquals(8, interrupted.expected)
        assertEquals(interrupted.plays, stored().size)
        val requests = account.requests
        account.failAt = null
        assertTrue(history.refresh())
        assertEquals((0..6).map { "Song $it" } + "Same second", stored().sortedBy { it == "Same second" })
        assertTrue(account.requests - requests < 8, "The import must not start over")
        assertEquals(LastFmHistoryStatus("fixture", 8, 8, importing = false, checkedAt = now), history.observe().first().single())
        // Nothing is asked for again within a few hours.
        val finished = account.requests
        history.refresh()
        assertEquals(finished, account.requests)
        now += 7 * 3_600_000
        account.plays += listOf(LastFmPlay(start + 20_000, "Nova", "New"), LastFmPlay(start - 86_400, "Nova", "Reported late"))
        history.refresh()
        assertEquals(10, stored().size)
        history.remove("fixture")
        assertEquals(emptyList(), stored())
        assertEquals(emptyList(), history.observe().first())
    }

    @Test
    fun aSecondFullOfPlaysOrAPageWithoutTimesDoesNotEndOrStallTheImport() = withStore { store ->
        // As after a bulk import elsewhere; whether Last.fm counts the last second in or not must not matter either.
        val account = Account((0..4).map { LastFmPlay(start, "Mira Vale", "Bulk $it") } + LastFmPlay(start - 500, "Mira Vale", "Before"))
        for (inclusive in 0L..1) {
            var requests = 0
            val history = LastFmHistory(store, { (start + 10_000) * 1_000 }) { _, from, until, page ->
                check(++requests < 20) { "The import does not come to an end" }
                account.read(from, until + inclusive, page)
            }
            history.include("fixture")
            assertTrue(history.refresh())
            assertEquals(account.plays.toSet(), store.list<LastFmPlays>(LASTFM_PLAYS).flatMap { it.plays }.toSet())
            history.remove()
        }
        var broken = true
        val history = LastFmHistory(store, { (start + 10_000) * 1_000 }) { _, from, until, page -> if (broken) LastFmPage(emptyList(), 3, 6) else account.read(from, until, page) }
        history.include("fixture")
        assertFalse(history.refresh())
        assertTrue(history.observe().first().single().importing)
        broken = false
        assertTrue(history.refresh())
        assertNull(history.observe().first().single().error)
        assertEquals(account.plays.toSet(), store.list<LastFmPlays>(LASTFM_PLAYS).flatMap { it.plays }.toSet())
    }

    @Test
    fun oneAccountThatCannotBeReadDoesNotHoldBackTheOthers() = withStore { store ->
        val account = Account(listOf(LastFmPlay(start, "Mira Vale", "Song")))
        val history = LastFmHistory(store, { (start + 10_000) * 1_000 }) { profile, from, until, page ->
            if (profile == "a-hidden") throw ScrobbleException(ScrobbleFailure.REJECTED, "Hidden") else account.read(from, until, page)
        }
        for (id in listOf("a-hidden", "b-open")) { connect(store, id); history.include(id) }
        assertFalse(history.refresh())
        assertEquals(mapOf("a-hidden" to "Hidden", "b-open" to null), history.observe().first().associate { it.profileId to it.error })
        assertEquals(listOf("b-open"), store.list<LastFmPlays>(LASTFM_PLAYS).map { it.profileId })
        // Disconnecting takes the account's error along.
        history.remove("a-hidden")
        assertEquals(listOf(null), history.observe().first().map { it.error })
    }

    @Test
    fun removingAndIncludingAnAccountDuringAnImportStartsOver() = withStore { store ->
        val account = Account((0L..6).map { LastFmPlay(start + it * 300, "Mira Vale", "Song $it") })
        lateinit var history: LastFmHistory
        var interfere = true
        history = LastFmHistory(store, { (start + 10_000) * 1_000 }) { profile, from, until, page ->
            if (interfere && account.requests == 2) { interfere = false; history.remove(profile); history.include(profile) }
            account.read(from, until, page)
        }
        history.include("fixture")
        history.refresh()
        assertEquals(emptyList(), store.list<LastFmPlays>(LASTFM_PLAYS))
        history.refresh()
        assertEquals(7, store.list<LastFmPlays>(LASTFM_PLAYS).sumOf { it.plays.size })
    }

    @Test
    fun includedPlaysJoinTheHistoryButAreNeverScrobbledOrBackedUp() = withStore { store ->
        val library = MusicLibrary(store)
        val history = ListeningHistory(store, library)
        val own = library.importTrack(TrackMetadata("Glass Harbour", "Mira Vale", durationMs = 240_000), TrackSource("own", SourceKind.LOCAL, "/own.flac"))
        history.import(listOf(recorded(own, start)))
        val account = Account(listOf(LastFmPlay(start, "Mira Vale", "Glass Harbour"), LastFmPlay(start + 600, "Mira Vale", "Glass Harbour"), LastFmPlay(start + 1_200, "Juno Okafor", "Marigold")))
        val service = LastFmHistory(store, { (start + 10_000) * 1_000 }) { _, from, until, page -> account.read(from, until, page) }
        service.include("fixture")
        service.refresh()
        assertEquals(listOf(start + 1_200, start + 600, start), history.all().map { it.startedAt / 1_000 })
        assertEquals(2, history.statistics().getValue(own.id).playCount)
        assertEquals(1, history.recorded().size)
        assertEquals(1, store.list<Listen>("listens").size)
        // A song added later takes its plays over at once.
        val added = library.importTrack(TrackMetadata("Marigold", "Juno Okafor", durationMs = 200_000), TrackSource("added", SourceKind.LOCAL, "/added.flac"))
        assertEquals(1, history.statistics().getValue(added.id).playCount)
        // A play recorded elsewhere and synced later replaces the same one from Last.fm, and a favorite changes nothing.
        history.import(listOf(recorded(added, start + 1_200)))
        library.setFavorite(own.id, true)
        assertEquals(listOf(false, true, false), history.all().map { it.fromLastFm })
        history.clear()
        history.import(listOf(recorded(own, start, id = "again")))
        assertEquals(3, history.all().size)
        val recap = assertNotNull(listeningRecap(history.all(), library.tracks(), 2026, (start + 10_000) * 1_000, deviceCalendar()))
        assertEquals(3 to 2, recap.report.playCount to recap.lastFmPlays)
        val http = HttpClient(MockEngine { error("Nothing may be sent") })
        val scrobbling = Scrobbling(store, library, http, object : CredentialVault {
            override suspend fun read(key: String): String? = null
            override suspend fun save(key: String, secret: String) = Unit
            override suspend fun delete(key: String) = Unit
        })
        scrobbling.enqueueEligible()
        assertEquals(listOf("again"), scrobbling.submissions().map { it.playbackId })
        scrobbling.clearHistory(history)
        assertEquals(emptyList(), history.all())
        assertEquals(emptyList(), service.observe().first())
        http.close()
    }
}
