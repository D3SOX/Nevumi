package me.d3sox.nevumi.playback

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.artwork.ArtworkLibrary
import me.d3sox.nevumi.library.LocalFiles
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.library.TrackMetadata
import me.d3sox.nevumi.library.TrackSource
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.testing.*
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val PLAYER = "org.mpris.MediaPlayer2.Player"

/** The app as desktop media controls see it, on its own bus. */
private class MediaSessionFixture : TestLibrary() {
    private val bus = TestBus(directory).closing()

    suspend fun tracks() = LocalFiles(library).scan(fixtureMusic.toString())

    suspend fun start(engine: PlaybackEngine = MpvPlaybackEngine("null"), artwork: ArtworkLibrary? = null,
        raise: (() -> Unit)? = null, quit: (() -> Unit)? = null): MusicController {
        val controller = MusicController(library, PlaybackQueue(store), engine, artwork = artwork).closing()
        LinuxMediaSession(controller, bus.address, raise, quit).closing()
        controller.awaitStartup()
        return controller
    }

    /** A file that receives the signals of the player. */
    suspend fun signals(): Path {
        val output = directory.resolve("signals.log")
        val monitor = ProcessBuilder("gdbus", "monitor", "--address", bus.address, "--dest", "org.mpris.MediaPlayer2.nevumi",
            "--object-path", "/org/mpris/MediaPlayer2").redirectErrorStream(true).redirectOutput(output.toFile()).start()
        AutoCloseable { monitor.destroyForcibly() }.closing()
        output.waitFor("is owned by")
        return output
    }

    suspend fun Path.waitFor(text: String) = withTimeout(3_000) { while (!Files.readString(this@waitFor).contains(text)) delay(20) }

    fun call(method: String, vararg arguments: String) =
        bus.call("org.mpris.MediaPlayer2.nevumi", "/org/mpris/MediaPlayer2", method, *arguments)
    fun player(method: String, vararg arguments: String) = call("$PLAYER.$method", *arguments)
    fun property(name: String) = call("org.freedesktop.DBus.Properties.Get", PLAYER, name)
    fun setProperty(name: String, value: String) = call("org.freedesktop.DBus.Properties.Set", PLAYER, name, value)
}

private fun withMediaSession(test: suspend MediaSessionFixture.() -> Unit) = runBlocking { MediaSessionFixture().use { it.test() } }

class LinuxMediaSessionTest {
    @Test
    fun kdeReceivesReadableCoverUrlsAndArtworkUpdates() = withMediaSession {
        val track = library.importTrack(TrackMetadata("Cover song", durationMs = 3_000), TrackSource("local", SourceKind.LOCAL,
            testAssets.resolve("fixture.flac").toString()))
        val covers = ArtworkLibrary(directory.resolve("covers with space #").toString())
        val controller = start(artwork = covers)
        controller.playTrack(track.id).join(); controller.pause().join()
        for (color in listOf(0xff0000, 0x0000ff)) {
            covers.save(track.id, coverPng(color, size = 16))
            val path = requireNotNull(covers.path(track.id))
            withTimeout(3_000) { controller.state.first { it.artwork[track.id] == path } }
            val url = Path.of(path).toUri().toASCIIString()
            val metadata = property("Metadata")
            assertTrue(metadata.contains("'mpris:artUrl': <'$url'>"), metadata)
            assertTrue(Files.isReadable(Path.of(URI(url))))
        }
        covers.remove(track.id)
        withTimeout(3_000) { controller.state.first { track.id !in it.artwork } }
        assertTrue(!property("Metadata").contains("mpris:artUrl"))
    }

    @Test
    fun desktopRepeatControlsWrapQueueNavigationAndKeepPlaybackPaused() = withMediaSession {
        val tracks = tracks()
        val controller = start()
        val flac = tracks.first { it.metadata.title == "Northern Light" }
        val order = tracks.filterNot { it.id == flac.id }.map { it.id } + flac.id
        controller.playTrack(flac.id, order, contextIndex = 2).join()
        withTimeout(3_000) { controller.state.first { it.playback.playing } }
        controller.pause().join()
        assertTrue(property("LoopStatus").contains("None"))
        setProperty("LoopStatus", "<'Playlist'>")
        withTimeout(3_000) { controller.state.first { it.queue.repeatMode == RepeatMode.ALL } }
        assertTrue(property("LoopStatus").contains("Playlist"))
        assertTrue(property("CanGoNext").contains("true"))
        player("Next")
        withTimeout(3_000) { controller.state.first { it.queue.currentIndex == 0 && it.playback.trackId == order.first() } }
        assertEquals(false, controller.state.value.playback.playWhenReady)
        assertTrue(property("CanGoPrevious").contains("true"))
        player("Previous")
        withTimeout(3_000) { controller.state.first { it.queue.currentIndex == 2 && it.playback.trackId == flac.id } }
        assertEquals(false, controller.state.value.playback.playWhenReady)
        setProperty("LoopStatus", "<'Track'>")
        withTimeout(3_000) { controller.state.first { it.queue.repeatMode == RepeatMode.ONE } }
        assertTrue(property("LoopStatus").contains("Track"))
        setProperty("LoopStatus", "<'None'>")
        withTimeout(3_000) { controller.state.first { it.queue.repeatMode == RepeatMode.OFF } }
    }

    @Test
    fun desktopShuffleControlsRestoreTheOriginalQueueWithoutMovingPausedPlayback() = withMediaSession {
        val tracks = tracks()
        val controller = start()
        controller.playTrack(tracks.first { it.metadata.title == "Northern Light" }.id,
            tracks.map { it.id }, contextIndex = tracks.indexOfFirst { it.metadata.title == "Northern Light" }).join()
        withTimeout(3_000) { controller.state.first { it.playback.playing } }
        controller.pause().join(); controller.seek(1_000).join()
        withTimeout(3_000) { controller.state.first { it.playback.positionMs == 1_000L } }
        val original = controller.state.value.queue
        assertTrue(property("Shuffle").contains("false"))
        setProperty("Shuffle", "<true>")
        withTimeout(3_000) { controller.state.first { it.queue.unshuffledEntryIds != null } }
        assertTrue(property("Shuffle").contains("true"))
        setProperty("Shuffle", "<false>")
        withTimeout(3_000) { controller.state.first { it.queue.unshuffledEntryIds == null } }
        assertEquals(original.entries, controller.state.value.queue.entries)
        assertEquals(original.currentEntryId to 1_000L,
            controller.state.value.playback.entryId to controller.state.value.playback.positionMs)
        assertEquals(false, controller.state.value.playback.playWhenReady)
    }

    @Test
    fun bufferingPlaybackReportsPlayingToDesktopControls() = withMediaSession {
        val track = library.importTrack(TrackMetadata("Buffering song"),
            TrackSource("buffering", SourceKind.LOCAL, testAssets.resolve("fixture.flac").toString()))
        val decoder = MpvPlaybackEngine("null")
        // Audio never starts, as while a stream is still opening.
        val scope = CoroutineScope(Dispatchers.Default)
        AutoCloseable { scope.cancel() }.closing()
        val opening = decoder.status.map { it.copy(playing = false) }.stateIn(scope, SharingStarted.Eagerly, PlaybackStatus())
        val controller = start(object : PlaybackEngine by decoder { override val status = opening })
        controller.playTrack(track.id, listOf(track.id)).join()
        withTimeout(3_000) { controller.state.first { it.playback.playWhenReady && it.playback.trackId == track.id } }
        withTimeout(3_000) { while (!property("PlaybackStatus").contains("Playing")) delay(50) }
        assertEquals(false, controller.state.value.playback.playing)
    }

    @Test
    fun anUnreadableSongReportsStoppedToDesktopControlsAndPlayRetriesAfterRepair() = withMediaSession {
        val audio = directory.resolve("repair.flac")
        Files.writeString(audio, "This is not FLAC audio")
        val track = library.importTrack(TrackMetadata("Repair song"), TrackSource("repair", SourceKind.LOCAL, audio.toString()))
        val controller = start()
        controller.playTrack(track.id, listOf(track.id)).join()
        withTimeout(3_000) { controller.state.first { it.playback.error != null } }
        val failed = property("PlaybackStatus")
        assertTrue(failed.contains("Stopped"), failed)
        Files.copy(northernLight, audio, StandardCopyOption.REPLACE_EXISTING)
        player("Play")
        withTimeout(3_000) { controller.state.first { it.playback.playing } }
        assertTrue(property("PlaybackStatus").contains("Playing"))
    }

    @Test
    fun desktopControlsSeekTheCurrentOccurrenceAndStopBeforeRestartingAtTheBeginning() = withMediaSession {
        val tracks = tracks().associateBy { it.metadata.title }
        val controller = start()
        val first = tracks.getValue("Northern Light").id
        val next = tracks.getValue("Night Walk").id
        controller.playTrack(first, listOf(first, next)).join()
        withTimeout(3_000) { controller.state.first { it.playback.playing && it.playback.durationMs == 3_000L } }
        player("Pause")
        withTimeout(3_000) { controller.state.first { !it.playback.playing } }
        player("Pause")
        val metadata = property("Metadata")
        val path = Regex("objectpath '([^']+)'").find(metadata)!!.groupValues[1]
        player("SetPosition", path, "0")
        withTimeout(3_000) { controller.state.first { it.playback.positionMs == 0L } }
        player("Seek", "1000000")
        withTimeout(3_000) { controller.state.first { it.playback.positionMs in 990..1010 } }
        val position = property("Position")
        assertTrue(position.contains("int64 1000000"), position)
        player("SetPosition", "/org/mpris/MediaPlayer2/track/stale", "2000000")
        // A wrongly accepted seek runs before this action does.
        controller.setQueueRepeat(RepeatMode.OFF).join()
        assertEquals(1_000, controller.state.value.playback.positionMs)
        player("SetPosition", path, "2000000")
        withTimeout(3_000) { controller.state.first { it.playback.positionMs in 1990..2010 } }
        player("SetPosition", path, "4000000")
        controller.setQueueRepeat(RepeatMode.OFF).join()
        assertEquals(2_000, controller.state.value.playback.positionMs)
        player("Next")
        withTimeout(3_000) { controller.state.first { it.playback.trackId == next && it.playback.durationMs > 0 } }
        player("Previous")
        withTimeout(3_000) { controller.state.first { it.playback.trackId == first && it.playback.durationMs > 0 } }
        player("SetPosition", path, "1500000")
        withTimeout(3_000) { controller.state.first { it.playback.positionMs == 1_500L } }
        player("Stop")
        withTimeout(3_000) { controller.state.first { it.playback.positionMs == 0L && !it.playback.playing } }
        assertTrue(property("PlaybackStatus").contains("Stopped"))
        player("Play")
        val playing = withTimeout(3_000) { controller.state.first { it.playback.playing } }
        assertTrue(playing.playback.positionMs < 500)
        player("Play")
        player("PlayPause")
        withTimeout(3_000) { controller.state.first { !it.playback.playing } }
        player("Next")
        withTimeout(3_000) { controller.state.first { it.playback.trackId == next && it.playback.durationMs > 0 } }
        val lastMetadata = property("Metadata")
        val lastPath = Regex("objectpath '([^']+)'").find(lastMetadata)!!.groupValues[1]
        player("SetPosition", lastPath, "2700000")
        withTimeout(3_000) { controller.state.first { it.playback.positionMs == 2_700L } }
        player("Play")
        withTimeout(3_000) { controller.state.first { it.playback.ended } }
        val finished = property("PlaybackStatus")
        assertTrue(finished.contains("Stopped"), finished)
    }

    @Test
    fun desktopMediaControlsDiscoverThePlayerAndReceiveSongPlaybackAndSeekChanges() = withMediaSession {
        val tracks = tracks()
        val controller = start()
        val root = call("org.freedesktop.DBus.Properties.GetAll", "org.mpris.MediaPlayer2")
        assertTrue(root.contains("'Identity': <'Nevumi'>"), root)
        assertTrue(root.contains("'HasTrackList': <false>"), root)
        assertTrue(root.contains("'CanQuit': <false>"), root)
        val output = signals()
        val northern = tracks.first { it.metadata.title == "Northern Light" }.id
        controller.playTrack(northern, listOf(northern)).join()
        output.waitFor("Northern Light")
        output.waitFor("'CanSeek': <true>")
        player("Pause")
        output.waitFor("'PlaybackStatus': <'Paused'>")
        controller.seek(1_234).join()
        output.waitFor("Seeked (int64 1234000")
        assertEquals(false, Files.readString(output).contains("'Position':"))
        val properties = call("org.freedesktop.DBus.Properties.GetAll", "org.mpris.MediaPlayer2.Player")
        assertTrue(properties.contains("'CanGoNext': <false>"), properties)
        assertTrue(properties.contains("'CanGoPrevious': <true>"), properties)
        assertTrue(properties.contains("'CanSeek': <true>"), properties)
        assertTrue(properties.contains("'xesam:artist': <['Fixture Artist']>"), properties)
        assertTrue(properties.contains("'xesam:album': <'Fixture Album'>"), properties)
        assertTrue(properties.contains("'mpris:length': <int64 3000000>"), properties)
        assertTrue(properties.contains("objectpath '/org/mpris/MediaPlayer2/track/"), properties)
    }

    @Test
    fun desktopMediaControlsShowTheWindowAndQuitWhenTheAppAllowsIt() = withMediaSession {
        val requests = CopyOnWriteArrayList<String>()
        start(raise = { requests += "raise" }, quit = { requests += "quit" })
        val properties = call("org.freedesktop.DBus.Properties.GetAll", "org.mpris.MediaPlayer2")
        assertTrue(properties.contains("'CanQuit': <true>") && properties.contains("'CanRaise': <true>"), properties)
        call("org.mpris.MediaPlayer2.Raise")
        call("org.mpris.MediaPlayer2.Quit")
        assertEquals(listOf("raise", "quit"), requests)
    }

    @Test
    fun desktopSpeedControlsUseTheNativeRateAndAZeroRatePausesPlayback() = withMediaSession {
        val tracks = tracks()
        val engine = MpvPlaybackEngine("null")
        val controller = start(engine)
        controller.playTrack(tracks.first { it.metadata.title == "Northern Light" }.id).join()
        withTimeout(3_000) { controller.state.first { it.playback.playing } }
        val initial = call("org.freedesktop.DBus.Properties.GetAll", "org.mpris.MediaPlayer2.Player")
        assertTrue(initial.contains("'Rate': <1.0>"), initial)
        assertTrue(initial.contains("'MinimumRate': <0.5>"), initial)
        assertTrue(initial.contains("'MaximumRate': <2.0>"), initial)
        setProperty("Rate", "<1.5>")
        withTimeout(3_000) { engine.status.first { it.speed == 1.5 } }
        withTimeout(3_000) { controller.state.first { it.playback.speed == 1.5 } }
        val rate = property("Rate")
        assertTrue(rate.contains("1.5"), rate)
        setProperty("Rate", "<0.0>")
        val paused = withTimeout(3_000) { engine.status.first { !it.playing } }
        assertEquals(1.5, paused.speed)
    }

    @Test
    fun desktopVolumeControlsChangeTheNativePlayerGainAndClampNegativeVolumeToMute() = withMediaSession {
        val tracks = tracks()
        val engine = MpvPlaybackEngine("null")
        val controller = start(engine)
        controller.playTrack(tracks.first { it.metadata.title == "Northern Light" }.id).join()
        withTimeout(3_000) { controller.state.first { it.playback.playing } }
        setProperty("Volume", "<0.25>")
        val lowered = withTimeout(3_000) { engine.status.first { it.volume == 0.25 } }
        assertTrue(lowered.playing)
        withTimeout(3_000) { controller.state.first { it.playback.volume == 0.25 } }
        val volume = property("Volume")
        assertTrue(volume.contains("0.25"), volume)
        setProperty("Volume", "<-1.0>")
        withTimeout(3_000) { engine.status.first { it.volume == 0.0 } }
        assertEquals(0.0, engine.status.value.volume)
    }

    @Test
    fun desktopMediaControlsLearnThatARepeatedSongStartedAgain() = withMediaSession {
        val tracks = tracks()
        val controller = start()
        val output = signals()
        val northern = tracks.first { it.metadata.title == "Northern Light" }.id
        controller.playTrack(northern, listOf(northern)).join()
        setProperty("LoopStatus", "<'Track'>")
        val first = withTimeout(3_000) { controller.state.first { it.queue.repeatMode == RepeatMode.ONE && it.playback.playing } }
        withTimeout(6_000) { controller.state.first { it.playback.playing && it.playback.playbackId != first.playback.playbackId } }
        // The song restarts within its first second.
        withTimeout(3_000) { while (!Regex("""Seeked \(int64 \d{1,6},\)""").containsMatchIn(Files.readString(output))) delay(20) }
    }

    @Test
    fun aFailedUpdateDoesNotStopLaterDesktopMediaControlUpdates() = withMediaSession {
        val northern = tracks().first { it.metadata.title == "Northern Light" }.id
        val decoder = MpvPlaybackEngine("null")
        val reported = MutableStateFlow(PlaybackStatus())
        val controller = start(object : PlaybackEngine by decoder { override val status = reported })
        val output = signals()
        // A song without a queue entry has no MPRIS track ID, so building its metadata fails.
        reported.value = PlaybackStatus(northern, entryId = null, playing = true, durationMs = 3_000)
        withTimeout(3_000) { controller.state.first { it.playback.trackId == northern && it.playback.playing } }
        delay(200)
        reported.value = PlaybackStatus(northern, entryId = "entry", durationMs = 3_000)
        output.waitFor("'PlaybackStatus': <'Paused'>")
    }
}
