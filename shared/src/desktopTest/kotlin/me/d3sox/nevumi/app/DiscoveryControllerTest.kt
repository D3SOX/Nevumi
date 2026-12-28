package me.d3sox.nevumi.app

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.d3sox.nevumi.artwork.ArtworkLibrary
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.navidrome.NavidromeConnection
import me.d3sox.nevumi.navidrome.ServerCredentials
import me.d3sox.nevumi.navidrome.ServerDiscovery
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.discovery_nothing_similar
import me.d3sox.nevumi.resources.discovery_playing_similar_songs
import me.d3sox.nevumi.security.CredentialVault
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.storage.openMusicStore
import me.d3sox.nevumi.youtube.*
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.*

class DiscoveryControllerTest {
    private fun ok(body: String) = """{"subsonic-response":{"status":"ok"$body}}"""
    private fun songs(vararg ids: String) = ids.joinToString(",", "[", "]") { """{"id":"$it","title":"Song $it","artist":"Someone"}""" }

    @Test fun similarSongsPlayOnlyWhatTheLibraryHasAndArtistsAreMatchedToTheLibrary() = runBlocking {
        val directory = Files.createTempDirectory("discovery-controller")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val responses = mutableMapOf<String, String>()
        val http = HttpClient(MockEngine { request ->
            respond(responses[request.url.encodedPath.substringAfterLast('/').removeSuffix(".view")] ?: ok(""))
        })
        val vault = object : CredentialVault {
            private var password: String? = null
            override suspend fun save(key: String, secret: String) { password = secret }
            override suspend fun read(key: String) = password
            override suspend fun delete(key: String) { password = null }
        }
        val connection = NavidromeConnection(store, http, vault)
        connection.connect("https://music.example.test", ServerCredentials("fixture", "test"))
        val serverId = connection.client()!!.serverId
        val library = MusicLibrary(store)
        val audio = Path.of(System.getProperty("nevumi.testRoot"), "androidApp/src/androidTest/assets/fixture.flac").toString()
        // Each song plays from a local file, so the test never streams, and is also on the server.
        suspend fun song(title: String, artist: String, songId: String?): Track {
            val local = library.importTrack(TrackMetadata(title, artist), TrackSource("local:$title", SourceKind.LOCAL, audio))
            return songId?.let { library.importTrack(TrackMetadata(title, artist), TrackSource("server:$serverId:$it", SourceKind.SERVER, it), linkTo = local.id) } ?: local
        }
        val seed = song("Seed", "Main Artist", "s1")
        val second = song("Second", "Library Friend", "s2")
        val third = song("Third", "Main Artist", "s3")
        song("Local only", "Main Artist", null)
        responses["getSimilarSongs"] = ok(""","similarSongs":{"song":${songs("s2", "missing", "s1", "s3", "s2")}}""")
        responses["getSimilarSongs2"] = ok(""","similarSongs2":{"song":${songs("s2", "missing", "s3", "s2")}}""")
        responses["search3"] = ok(""","searchResult3":{"artist":[{"id":"ar-1","name":"Main Artist"}]}""")
        responses["getArtistInfo2"] = ok(""","artistInfo2":{"biography":"Biography","lastFmUrl":"https://www.last.fm/music/Main",
            "similarArtist":[{"id":"ar-2","name":"library friend"},{"name":"Stranger"},{"name":"Main Artist"}]}""")
        responses["getTopSongs"] = ok(""","topSongs":{"song":${songs("missing", "s3", "s1")}}""")
        val queue = PlaybackQueue(store)
        val player = MusicController(library, queue, MpvPlaybackEngine("null"), connection,
            discovery = ServerDiscovery(store, connection::client))
        try {
            withTimeout(3_000) { player.state.first { it.libraryReady && it.server != null } }

            val artist = player.discoveryController.artistInfo("Main Artist")!!
            assertEquals("Biography", artist.biography)
            assertEquals("https://www.last.fm/music/Main", artist.lastFmUrl)
            assertEquals(listOf(LibraryArtist("Library Friend", LibraryTab.ARTISTS)), artist.similarInLibrary)
            assertEquals(listOf("Stranger"), artist.similarElsewhere)
            assertEquals(listOf(third.id, seed.id), artist.topSongs.map { it.id })

            val notice = async(start = CoroutineStart.UNDISPATCHED) { player.notices.first() }
            player.discoveryController.playSimilarToArtist("Main Artist").join()
            assertEquals(listOf(second.id, third.id), queue.snapshot().entries.map { it.trackId })
            assertEquals(Res.string.discovery_playing_similar_songs, notice.await().message)
            assertEquals(listOf<Any>(2), notice.await().arguments)
            player.pause().join()

            // What the library knows itself comes first, and the server's suggestions fill it up.
            player.songRadioController.open(seed.id).join()
            val radio = player.songRadioController.radios.value.getValue(seed.id)
            assertEquals("Seed", radio.seed?.title)
            assertEquals("Seed", radio.tracks(player.state.value.tracks).first().metadata.title)
            assertEquals(setOf("Seed", "Second", "Third", "Local only"), radio.tracks(player.state.value.tracks).map { it.metadata.title }.toSet())
            assertEquals(listOf(second.id, third.id), queue.snapshot().entries.map { it.trackId }, "Opening a radio plays nothing")

            responses["getSimilarSongs2"] = ok(""","similarSongs2":{"song":${songs("missing")}}""")
            val nothing = async(start = CoroutineStart.UNDISPATCHED) { player.notices.first() }
            player.discoveryController.playSimilarToArtist("Main Artist").join()
            assertEquals(Res.string.discovery_nothing_similar, nothing.await().message)
            assertEquals(listOf(second.id, third.id), queue.snapshot().entries.map { it.trackId }, "Nothing similar leaves the queue alone")
            assertNull(player.state.value.error)
        } finally { player.closeAndJoin(); http.close(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun withoutAServerDiscoveryFindsNothing() = runBlocking {
        val directory = Files.createTempDirectory("discovery-offline")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val library = MusicLibrary(store)
        val track = library.importTrack(TrackMetadata("Song", "Artist"), TrackSource("local:song", SourceKind.LOCAL, "/missing.flac"))
        val player = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"))
        try {
            withTimeout(3_000) { player.state.first { it.libraryReady } }
            assertNull(player.discoveryController.artistInfo("Artist"))
            player.songRadioController.open(track.id).join()
            assertEquals(emptyList(), player.songRadioController.radios.value.getValue(track.id).songs)
        } finally { player.closeAndJoin(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun aRadioFromYouTubePlaysTheLibrarysOwnCopiesAndKeepsADownloadedSong() = runBlocking {
        val directory = Files.createTempDirectory("discovery-youtube")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val library = MusicLibrary(store)
        val seed = library.importTrack(TrackMetadata("Seed (feat. Guest)", "Main Artist"), TrackSource("local:seed", SourceKind.LOCAL, "/seed.flac"))
        val owned = library.importTrack(TrackMetadata("Owned", "Friend"), TrackSource("local:owned", SourceKind.LOCAL, "/owned.flac"))
        val related = library.importTrack(TrackMetadata("Related", "Main Artist"), TrackSource("local:related", SourceKind.LOCAL, "/related.flac"))
        library.importTrack(TrackMetadata("New", "Someone else"), TrackSource("local:other", SourceKind.LOCAL, "/other.flac"))
        val preferences = MusicPreferences(store)
        preferences.update { it.copy(youTube = true) }
        val searching = Channel<Unit>()
        var holdSearch = false
        var searchTimedOut = false
        val cover = CompletableDeferred<ByteArray>()
        val asked = mutableListOf<String>()
        val source = object : YouTubeSource {
            override suspend fun search(query: String, kind: YouTubeSearchKind, continuation: YouTubeContinuation?): YouTubePage {
                if (holdSearch) {
                    searching.send(Unit)
                    try { searching.receive() } catch (timeout: TimeoutCancellationException) { searchTimedOut = true; throw timeout }
                }
                return YouTubePage(listOf(YouTubeTrack("wrongartist", "Seed", "Cover Band", song = true), YouTubeTrack("wrongtitle1", "Seed Tree Hill", "Main Artist", song = true),
                    YouTubeTrack("seedseedsee", "Seed", "Main Artist", song = true)), null)
            }
            override suspend fun radio(videoId: String): List<YouTubeTrack> {
                asked += videoId
                return if (videoId.startsWith("wrong")) emptyList() else listOf(
                    YouTubeTrack(videoId, "Seed", "Main Artist", song = true), YouTubeTrack("ownedownedo", "Owned", "Friend & Guest", song = true),
                    YouTubeTrack("staystaysta", "Stay", "The Hollies", song = true), YouTubeTrack("staystayst2", "Stay", "The Kid LAROI", song = true),
                    if (videoId == "staystayst2") YouTubeTrack("paintedpain", "Painted", "Painter", artworkUrl = "https://covers.test/painted", song = true)
                    else YouTubeTrack("newnewnewne", "New", "Stranger", song = true))
            }
            override suspend fun browse(link: YouTubeLink) = YouTubeBrowsePage("")
            override suspend fun page(videoId: String, kind: YouTubeCollectionKind): YouTubeCollection? = null
            override suspend fun browseMore(continuation: YouTubeContinuation) = YouTubePage(emptyList(), null)
            override suspend fun audio(videoId: String, fresh: Boolean) = YouTubeAudio("https://media.test/$videoId", "audio/mp4", 1, 128)
            override fun playbackLocation(videoId: String) = "http://127.0.0.1:9/$videoId"
            override suspend fun artwork(url: String) = cover.await()
        }
        val artwork = ArtworkLibrary(directory.resolve("artwork").toString())
        val player = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), preferences = preferences, youTube = source, artwork = artwork)
        try {
            // YouTube is only asked once the listener lets radios do so.
            player.songRadioController.open(seed.id).join()
            assertEquals(listOf(seed.id, related.id), player.songRadioController.radios.value.getValue(seed.id).songs)
            player.updatePreferences { it.copy(youTubeRadio = true) }.join()
            player.state.first { it.preferences.youTubeRadio }

            player.songRadioController.open(seed.id).join()
            val radio = player.songRadioController.radios.value.getValue(seed.id)
            assertFalse(radio.loading)
            val songs = radio.tracks(player.state.value.tracks)
            assertEquals(listOf(seed.id, related.id, owned.id), songs.take(3).map { it.id })
            assertEquals("Stranger", songs.last().metadata.artist)
            assertFalse(songs.last().inLibrary)
            assertEquals(listOf("The Hollies", "The Kid LAROI"), songs.filter { it.metadata.title == "Stay" }.map { it.metadata.artist })

            // Saving the streamed song replaces its track, which the radio follows.
            val saved = library.importTrack(TrackMetadata("New", "Stranger"), TrackSource("local:new", SourceKind.LOCAL, "/new.flac"))
            player.linkTracks(saved.id, songs.last().id).join()
            assertEquals(listOf(seed.id, related.id, owned.id, saved.id), radio.tracks(library.tracks()).filter { it.metadata.title != "Stay" }.map { it.id })

            // A YouTube result opens a radio without being in the library, named after its song.
            player.songRadioController.open("youtube:seedseedsee").join()
            assertEquals("Seed", player.songRadioController.radios.value.getValue("youtube:seedseedsee").seed?.title)

            // The song a radio starts from can be a streamed one too, and stays when it is saved.
            val stay = songs.first { it.metadata.artist == "The Hollies" }
            player.songRadioController.open(stay.id).join()
            val savedStay = library.importTrack(TrackMetadata("Stay", "The Hollies"), TrackSource("local:stay", SourceKind.LOCAL, "/stay.flac"))
            player.linkTracks(savedStay.id, stay.id).join()
            assertEquals(savedStay.id, player.songRadioController.radios.value.getValue(stay.id).tracks(library.tracks()).first().id)

            // A song saved while its cover still loads gets the cover.
            val kid = songs.first { it.metadata.artist == "The Kid LAROI" }
            val loading = player.songRadioController.open(kid.id)
            withTimeout(3_000) { player.songRadioController.radios.first { "youtube:paintedpain" in it[kid.id]?.songs.orEmpty() } }
            val painted = library.trackForSource("youtube:paintedpain")!!
            val savedPainted = library.importTrack(painted.metadata, TrackSource("local:painted", SourceKind.LOCAL, "/painted.flac"))
            player.linkTracks(savedPainted.id, painted.id).join()
            cover.complete(ByteArrayOutputStream().also { ImageIO.write(BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB), "png", it) }.toByteArray())
            loading.join()
            assertNotNull(artwork.path(savedPainted.id))
            assertNull(artwork.path(painted.id))

            // Turning YouTube off for radios stops one that is still looking for its song there.
            holdSearch = true
            asked.clear()
            val opening = player.songRadioController.open(owned.id)
            searching.receive()
            player.updatePreferences { it.copy(youTubeRadio = false) }.join()
            withTimeout(3_000) { opening.join() }
            assertFalse(searchTimedOut)
            assertEquals(emptyList(), asked)
        } finally { player.closeAndJoin(); store.close(); directory.toFile().deleteRecursively() }
    }
}
