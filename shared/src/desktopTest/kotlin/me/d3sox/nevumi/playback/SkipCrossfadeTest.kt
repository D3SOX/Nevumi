package me.d3sox.nevumi.playback

import me.d3sox.nevumi.testing.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.test.*

class SkipCrossfadeTest {
    /** Plays at once unless a song [opens] slowly, and remembers the levels it faded through. */
    private class FakeDecoder(private val opens: (String) -> Boolean) : PlaybackEngine {
        override val status = MutableStateFlow(PlaybackStatus())
        val fades = CopyOnWriteArrayList<Double>()
        @Volatile var level = 1.0
        @Volatile private var wanted = false
        val heard get() = if (status.value.playing) level * status.value.volume else 0.0
        override fun loadQueue(tracks: List<PlayableTrack>, startIndex: Int, positionMs: Long, play: Boolean) {
            val track = tracks[startIndex]
            wanted = play
            status.update { it.copy(trackId = track.id, entryId = track.entryId, durationMs = 600_000, positionMs = positionMs, playing = false) }
            open()
        }
        fun open() = status.update { it.copy(playing = wanted && opens(it.entryId.orEmpty())) }
        override fun updateQueue(tracks: List<PlayableTrack>) = Unit
        override fun play() { wanted = true; open() }
        override fun pause() { wanted = false; open() }
        override fun seek(positionMs: Long) = Unit
        override fun setVolume(volume: Double) { status.update { it.copy(volume = volume) } }
        override fun setFade(level: Double) { this.level = level; fades += level }
        override fun setSpeed(speed: Double) = Unit
        override fun setPitch(pitch: Double) = Unit
        override suspend fun setAudioEffects(effects: AudioEffects) = Unit
        override fun setRepeat(mode: RepeatMode, playCount: Int?) { status.update { it.copy(repeatMode = mode, repeatPlays = playCount) } }
        override fun close() = Unit
    }

    private val tracks = (1..4).map { PlayableTrack("song-$it", "song-$it.flac", entryId = "entry-$it") }

    private fun withFakes(opens: (String) -> Boolean = { true }, test: suspend (CrossfadePlaybackEngine, List<FakeDecoder>) -> Unit) = runBlocking {
        val decoders = CopyOnWriteArrayList<FakeDecoder>()
        val engine = CrossfadePlaybackEngine { FakeDecoder(opens).also { decoders += it } }
        try {
            engine.setCrossfadeOnSkip(true)
            engine.setCrossfadeDuration(4_000)
            engine.loadQueue(tracks)
            withTimeout(2_000) { engine.status.first { it.playing && it.entryId == "entry-1" } }
            test(engine, decoders)
        } finally { engine.close() }
    }

    private fun List<FakeDecoder>.playing(entry: String) = firstOrNull { it.status.value.entryId == entry && it.status.value.playing }
    private suspend fun until(condition: () -> Boolean) = withTimeout(4_000) { while (!condition()) delay(5) }

    @Test fun skippingFadesBothSongsWithRealDecodersAndReportsOnlyTheChosenOne() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-skip-crossfade")
        val players = CopyOnWriteArrayList<MpvPlaybackEngine>()
        val engine = CrossfadePlaybackEngine { MpvPlaybackEngine("null").also { players += it } }
        try {
            val songs = (0..2).map { index ->
                PlayableTrack("song-$index", writeWav(directory.resolve("song-$index.wav"), 8_000 * 30).toString())
            }
            engine.setCrossfadeOnSkip(true)
            engine.setCrossfadeDuration(4_000)
            engine.setVolume(0.4)
            engine.setRepeat(RepeatMode.ONE, 2)
            engine.loadQueue(songs)
            withTimeout(5_000) { engine.status.first { it.playing && it.positionMs >= 300 } }
            // Not the next song, so nothing was prepared for it.
            engine.loadQueue(songs, startIndex = 2, positionMs = 5_000)
            assertEquals("song-2", engine.status.value.entryId)
            until { players.count { it.status.value.playing } == 2 }
            // mpv can report the start of the file for a moment before it seeks.
            val during = withTimeout(2_000) { engine.status.first { it.playing && it.positionMs > 0 } }
            // The listening history and long songs that resume take a reported fading song for one that played to its end.
            assertNull(during.fadingOut)
            assertTrue(during.entryId == "song-2" && during.positionMs in 5_000..6_000, "$during")
            until { players.count { it.status.value.playing } == 1 }
            val alone = engine.status.value
            assertTrue(alone.playing && alone.entryId == "song-2" && alone.positionMs in 6_000..8_500, "$alone")
            assertEquals(RepeatMode.ONE to 2, alone.repeatMode to alone.repeatPlays)
            until { players.single { it.status.value.playing }.status.value.volume == 0.4 }
        } finally { engine.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun skippingAgainDuringAFadeKeepsTheLouderSongAtItsLevel() = withFakes { engine, decoders ->
        val first = decoders.single { it.status.value.entryId == "entry-1" }
        engine.loadQueue(tracks, 2)
        until { first.level < 0.95 }
        engine.loadQueue(tracks, 3)
        until { decoders.playing("entry-4") != null }
        until { !first.status.value.playing }
        assertEquals(2, decoders.size)
        assertTrue(first.fades.dropWhile { it == 1.0 }.zipWithNext().dropLast(1).all { (before, after) -> after <= before + 1e-9 },
            "The skipped song got louder again: ${first.fades}")
        assertEquals(1.0, decoders.playing("entry-4")?.heard)
    }

    @Test fun aSongThatLoadsSlowlyDoesNotKeepTheSkippedOnePlaying() {
        var opened = false
        withFakes({ it != "entry-3" || opened }) { engine, decoders ->
            val first = decoders.single { it.status.value.entryId == "entry-1" }
            engine.loadQueue(tracks, 2)
            delay(300)
            assertEquals(1.0, first.heard, "The skipped song plays on while the chosen one loads")
            until { !first.status.value.playing }
            opened = true
            decoders.single { it.status.value.entryId == "entry-3" }.open()
            until { abs((decoders.playing("entry-3")?.heard ?: 0.0) - 1.0) < 1e-9 }
        }
    }

    @Test fun skippingCutsWhileTheSettingOrCrossfadeAndAutomixAreOff() = withFakes { engine, decoders ->
        val first = decoders.single { it.status.value.entryId == "entry-1" }
        engine.setCrossfadeOnSkip(false)
        engine.loadQueue(tracks, 2)
        until { first.status.value.entryId == "entry-3" }
        engine.setCrossfadeOnSkip(true)
        engine.setCrossfadeDuration(0)
        engine.loadQueue(tracks, 3)
        until { first.status.value.entryId == "entry-4" }
        assertTrue(first.fades.all { it == 1.0 })
        // Automix alone fades too.
        engine.setAutomix(true)
        engine.loadQueue(tracks, 0)
        until { decoders.any { it !== first && it.heard == 1.0 && it.status.value.entryId == "entry-1" } }
        assertTrue(first.fades.any { it in 0.1..0.9 }, "${first.fades}")
    }
}
