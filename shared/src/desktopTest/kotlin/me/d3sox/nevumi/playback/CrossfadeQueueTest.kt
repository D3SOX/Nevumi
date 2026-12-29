package me.d3sox.nevumi.playback

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Path
import java.nio.file.Files
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.*

class CrossfadeQueueTest {
    private val audio = Path.of(System.getProperty("nevumi.testRoot"), ".test-environment", "music", "Fixture Artist",
        "Fixture Album", "01 Northern Light.flac").toString()

    @Test fun disablingGaplessKeepsTheCurrentPositionAndAdvancesRepeatedQueueEntries() = runBlocking {
        val engine = CrossfadePlaybackEngine { MpvPlaybackEngine("null") }
        try {
            val tracks = (1..3).map { PlayableTrack("same-song", audio, entryId = "entry-$it") }
            engine.loadQueue(tracks, positionMs = 2_400, play = false)
            val initial = withTimeout(3_000) { engine.status.first { it.positionMs >= 2_350 && it.entryId == "entry-1" && it.durationMs > 0 } }
            engine.setGaplessPlayback(false)
            kotlinx.coroutines.delay(200)
            assertEquals(initial.playbackId, engine.status.value.playbackId)
            assertEquals(initial.positionMs, engine.status.value.positionMs)
            engine.play()
            withTimeout(4_000) { engine.status.first { it.entryId == "entry-2" && it.playing } }
            engine.setGaplessPlayback(true)
            withTimeout(5_000) { engine.status.first { it.entryId == "entry-3" && it.playing } }
            Unit
        } finally { engine.close() }
    }

    @Test fun disablingGaplessAfterNativeAdvancementStillPlaysTheNextQueueEntry() = runBlocking {
        val engine = CrossfadePlaybackEngine { MpvPlaybackEngine("null") }
        try {
            val tracks = (1..3).map { PlayableTrack("same-song", audio, entryId = "entry-$it") }
            engine.loadQueue(tracks, positionMs = 2_400)
            withTimeout(4_000) { engine.status.first { it.entryId == "entry-2" && it.playing } }
            engine.pause()
            withTimeout(3_000) { engine.status.first { it.entryId == "entry-2" && !it.playing } }
            engine.seek(2_400)
            val paused = withTimeout(3_000) { engine.status.first { it.positionMs in 2_350..2_450 && !it.playing } }
            engine.setGaplessPlayback(false)
            engine.setAudioEffects(AudioEffects())
            assertEquals(paused.playbackId, engine.status.value.playbackId)
            assertEquals("entry-2", engine.status.value.entryId)
            assertEquals(paused.positionMs, engine.status.value.positionMs)
            engine.play()
            withTimeout(3_000) { engine.status.first { it.entryId == "entry-3" && it.playing } }
            Unit
        } finally { engine.close() }
    }

    @Test
    fun aLongCrossfadeWithAShortIncomingSongDoesNotLeaveAnEndedSongOverAnAudibleOutgoingTrack() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-short-crossfade")
        val engine = CrossfadePlaybackEngine { MpvPlaybackEngine("null") }
        try {
            val tracks = listOf(3, 1, 3).mapIndexed { index, seconds ->
                val frames = 8_000 * seconds
                val wave = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
                wave.put("RIFF".toByteArray()).putInt(36 + frames * 2).put("WAVEfmt ".toByteArray())
                    .putInt(16).putShort(1).putShort(1).putInt(8_000).putInt(16_000).putShort(2).putShort(16)
                    .put("data".toByteArray()).putInt(frames * 2)
                val file = directory.resolve("short-$index.wav")
                Files.write(file, wave.array())
                PlayableTrack("song-$index", file.toString())
            }
            engine.setCrossfadeDuration(12_000)
            engine.loadQueue(tracks)
            withTimeout(8_000) { engine.status.first { status ->
                assertFalse(status.ended && status.fadingOut?.playing == true,
                    "The incoming song ended while the outgoing song kept playing")
                status.entryId == tracks.last().entryId && status.ended
            } }
            Unit
        } finally { engine.close(); directory.toFile().deleteRecursively() }
    }

    /** Two silent three-second songs; the tests decide through injected edges where their sound is. */
    private fun threeSecondSongs(directory: java.nio.file.Path) = (0..1).map { index ->
        val frames = 8_000 * 3
        val wave = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        wave.put("RIFF".toByteArray()).putInt(36 + frames * 2).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(8_000).putInt(16_000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(frames * 2)
        val file = directory.resolve("song-$index.wav")
        Files.write(file, wave.array())
        PlayableTrack("song-$index", file.toString())
    }

    /** The first status in which [track] fades in. It runs unconfined to see every update, as a slow machine could miss a short fade otherwise. */
    private suspend fun switchTo(engine: PlaybackEngine, track: PlayableTrack) = withContext(Dispatchers.Unconfined) {
        withTimeout(5_000) { engine.status.first { it.entryId == track.entryId && it.fadingOut != null } }
    }

    @Test
    fun anIncomingSongWithALongLeadingSilenceGetsAFadeThatFitsItsSound() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-silent-intro")
        val tracks = threeSecondSongs(directory)
        // Only the last half second of the incoming song has sound, far less than the crossfade.
        val engine = CrossfadePlaybackEngine({ track -> if (track == tracks[1]) SoundEdges(2_500, 3_000) else null }) {
            MpvPlaybackEngine("null")
        }
        try {
            engine.setCrossfadeDuration(2_000)
            engine.loadQueue(tracks)
            val switched = switchTo(engine, tracks[1])
            assertTrue(switched.positionMs >= 2_400, "The incoming song must start at its sound: $switched")
            assertTrue(requireNotNull(switched.fadingOut).positionMs >= 2_600,
                "The fade must fit the incoming song's half second of sound: ${switched.fadingOut}")
            withTimeout(5_000) { engine.status.first { status ->
                assertFalse(status.ended && status.fadingOut?.playing == true,
                    "The incoming song ended while the outgoing song kept playing")
                status.entryId == tracks[1].entryId && status.ended
            } }
            Unit
        } finally { engine.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun aSlowSoundEdgeLookupDoesNotHoldUpPlayback() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-slow-edges")
        val tracks = threeSecondSongs(directory)
        /** How long the queue takes to play, and then to pause, with the given edge lookup. */
        suspend fun respond(lookup: suspend (PlayableTrack) -> SoundEdges?): Long {
            val engine = CrossfadePlaybackEngine(lookup) { MpvPlaybackEngine("null") }
            try {
                engine.setCrossfadeDuration(1_000)
                return kotlin.time.measureTime {
                    engine.loadQueue(tracks)
                    withTimeout(5_000) { engine.status.first { it.playing && it.positionMs > 0 } }
                    engine.pause()
                    withTimeout(5_000) { engine.status.first { !it.playing } }
                }.inWholeMilliseconds
            } finally { engine.close() }
        }
        try {
            val instant = respond { null }
            // A lookup that never answers is given up after a while, but playback must not wait for it.
            val hanging = respond { kotlinx.coroutines.awaitCancellation() }
            assertTrue(hanging < instant + 300, "Playback waited for the edge lookups: $hanging ms instead of $instant ms")
        } finally { directory.toFile().deleteRecursively() }
    }

    @Test
    fun anOutgoingSongWithLittleSoundGetsAFadeThatFitsItsSound() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-short-sound")
        val tracks = threeSecondSongs(directory)
        // Only half a second of the outgoing song has sound, far less than the crossfade or half its file.
        val engine = CrossfadePlaybackEngine({ track -> if (track == tracks[0]) SoundEdges(1_500, 2_000) else null }) {
            MpvPlaybackEngine("null")
        }
        try {
            engine.setCrossfadeDuration(2_000)
            engine.loadQueue(tracks)
            val switched = switchTo(engine, tracks[1])
            assertTrue(requireNotNull(switched.fadingOut).positionMs >= 1_650,
                "The fade must fit the outgoing song's half second of sound: ${switched.fadingOut}")
        } finally { engine.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun singleSongQueueRepeatAndFiniteSongRepeatContinueToWorkWithCrossfadeEnabled() = runBlocking {
        val nativePlayers = mutableListOf<MpvPlaybackEngine>()
        val engine = CrossfadePlaybackEngine { MpvPlaybackEngine("null").also { nativePlayers += it } }
        try {
            val song = PlayableTrack("song", audio, entryId = "first")
            val next = song.copy(entryId = "second")
            engine.setCrossfadeDuration(1_000)
            engine.setRepeat(RepeatMode.ALL)
            engine.load(song, 2_600)
            val first = try { withTimeout(3_000) { engine.status.first { it.playing && it.positionMs >= 2_550 } } }
            catch (failure: Throwable) { throw AssertionError("Initial repeat playback failed: ${engine.status.value}; native: ${nativePlayers.map { it.status.value }}", failure) }
            val repeated = withTimeout(3_000) { engine.status.first { it.playing && it.positionMs < 250 && it.playbackId != first.playbackId } }
            assertEquals(RepeatMode.ALL, repeated.repeatMode)
            assertNull(repeated.fadingOut)
            engine.setRepeat(RepeatMode.ONE, 2)
            engine.loadQueue(listOf(song, next), positionMs = 2_600)
            try { withTimeout(3_000) { engine.status.first { it.playing && it.repeatPlays == 2 && it.positionMs >= 2_550 } } }
            catch (failure: Throwable) { throw AssertionError("Starting finite repeat failed: ${engine.status.value.let { listOf(it.entryId, it.positionMs, it.playing, it.repeatMode, it.repeatPlays) }}; native: ${nativePlayers.map { it.status.value.let { s -> listOf(s.entryId, s.positionMs, s.playing, s.repeatMode, s.repeatPlays) } }}", failure) }
            val remaining = try { withTimeout(3_000) { engine.status.first { it.playing && it.repeatPlays == 1 && it.positionMs < 250 } } }
            catch (failure: Throwable) { throw AssertionError("Finite repeat failed: ${engine.status.value.let { listOf(it.entryId, it.positionMs, it.playing, it.repeatMode, it.repeatPlays) }}; native: ${nativePlayers.map { it.status.value.let { s -> listOf(s.entryId, s.positionMs, s.playing, s.repeatMode, s.repeatPlays) } }}", failure) }
            assertNull(remaining.fadingOut)
            val advanced = withTimeout(5_000) { engine.status.first { it.entryId == "second" && it.playing } }
            assertEquals(RepeatMode.OFF, advanced.repeatMode)
            assertNull(advanced.fadingOut)
        } finally { engine.close() }
    }

    @Test
    fun seekingAndSelectingAnotherEntryStopTheOutgoingTrackAndRestoreTheMasterVolume() = runBlocking {
        val players = mutableListOf<MpvPlaybackEngine>()
        val engine = CrossfadePlaybackEngine { MpvPlaybackEngine("null").also { players += it } }
        try {
            val tracks = (1..3).map { PlayableTrack("song-$it", audio, entryId = "entry-$it") }
            engine.setCrossfadeDuration(1_000)
            engine.setVolume(0.4)
            engine.loadQueue(tracks, positionMs = 1_900)
            withTimeout(3_000) { engine.status.first { it.entryId == "entry-2" && it.playing && it.positionMs >= 100 && it.fadingOut != null } }
            engine.seek(500)
            withTimeout(2_000) { engine.status.first { it.fadingOut == null && it.positionMs in 450..700 } }
            engine.loadQueue(tracks, startIndex = 2, positionMs = 1_000, play = false)
            val selected = withTimeout(2_000) { engine.status.first { it.entryId == "entry-3" && !it.playing && it.positionMs >= 950 } }
            assertNull(selected.fadingOut)
            assertEquals(0.4, selected.volume)
            withTimeout(2_000) {
                while (players.any { it.status.value.playing } || players.none { it.status.value.entryId == "entry-3" && it.status.value.volume == 0.4 }) {
                    kotlinx.coroutines.delay(25)
                }
            }
        } finally { engine.close() }
    }

    @Test fun loadingAnotherSongReportsItImmediatelyWithoutRevertingToThePreviousSong() = runBlocking {
        val engine = CrossfadePlaybackEngine { MpvPlaybackEngine("null") }
        try {
            val tracks = (1..2).map { PlayableTrack("same-song", audio, entryId = "entry-$it") }
            engine.loadQueue(tracks, 0, play = false)
            withTimeout(3_000) { engine.status.first { it.entryId == "entry-1" && it.durationMs > 0 } }
            engine.loadQueue(tracks, 1, positionMs = 1_000, play = false)
            assertEquals("entry-2", engine.status.value.entryId)
            val seen = mutableListOf<String?>()
            val loaded = withTimeout(3_000) { engine.status.onEach { seen += it.entryId }.first { it.entryId == "entry-2" && it.durationMs > 0 } }
            assertTrue(seen.none { it == "entry-1" }, "The previous song was reported again: $seen")
            assertTrue(loaded.positionMs in 900..1_200, "Position ${loaded.positionMs}")
        } finally { engine.close() }
    }

    @Test fun aFailedLoadStopsReportingTheRequestedSongAsLoading() = runBlocking {
        val engine = CrossfadePlaybackEngine {
            val decoder = MpvPlaybackEngine("null")
            object : PlaybackEngine by decoder {
                override fun loadQueue(tracks: List<PlayableTrack>, startIndex: Int, positionMs: Long, play: Boolean) {
                    // A real decoder takes a moment before it rejects a song; the requested song is reported meanwhile.
                    if (tracks[startIndex].entryId == "broken") { Thread.sleep(100); error("The decoder rejected this song") }
                    decoder.loadQueue(tracks, startIndex, positionMs, play)
                }
            }
        }
        try {
            val tracks = listOf(PlayableTrack("same-song", audio, entryId = "entry-1"), PlayableTrack("same-song", audio, entryId = "broken"))
            engine.loadQueue(tracks, 0, play = false)
            withTimeout(3_000) { engine.status.first { it.entryId == "entry-1" && it.durationMs > 0 } }
            engine.loadQueue(tracks, 1, play = false)
            assertEquals("broken", engine.status.value.entryId)
            val settled = withTimeout(3_000) { engine.status.first { it.entryId == "entry-1" } }
            assertTrue(settled.durationMs > 0, "The decoder's real state is reported again after the failed load")
        } finally { engine.close() }
    }

    @Test fun aDecoderThatNeverConfirmsRepeatDoesNotStopThePlayer() = runBlocking {
        val engine = CrossfadePlaybackEngine {
            val decoder = MpvPlaybackEngine("null")
            object : PlaybackEngine by decoder { override fun setRepeat(mode: RepeatMode, playCount: Int?) {} }
        }
        try {
            engine.setRepeat(RepeatMode.ONE)
            // Completes only once the worker has outlived the repeat confirmation timeout.
            withTimeout(8_000) { engine.setAudioEffects(AudioEffects()) }
            engine.setRepeat(RepeatMode.OFF)
            engine.loadQueue(listOf(PlayableTrack("song", audio)), play = false)
            withTimeout(3_000) { engine.status.first { it.entryId == "song" && it.durationMs > 0 } }
            Unit
        } finally { engine.close() }
    }

    /** Silent songs of [seconds]; the tests say through injected rhythms where their beats are. */
    private fun silentSongs(directory: Path, count: Int, seconds: Int) = (0 until count).map { index ->
        val frames = 8_000 * seconds
        val wave = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        wave.put("RIFF".toByteArray()).putInt(36 + frames * 2).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(8_000).putInt(16_000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(frames * 2)
        val file = directory.resolve("silent-$index.wav")
        Files.write(file, wave.array())
        PlayableTrack("song-$index", file.toString())
    }

    /** 72 beats at 120 BPM, so a mix of 16 beats lasts from 28 to 36 seconds. */
    private val steadyBeat = SongRhythm(beats = BeatGrid(500.0, 0.0, 36_000.0, opensLoud = true, endsLoud = true))

    @Test fun automixMakesTheNextSongTheCurrentOneHalfwayThroughTheMix() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-automix")
        val engine = CrossfadePlaybackEngine(rhythms = { steadyBeat }) { MpvPlaybackEngine("null") }
        try {
            val tracks = silentSongs(directory, 2, 40)
            engine.setAutomix(true)
            engine.loadQueue(tracks, positionMs = 26_000)
            val seen = mutableListOf<PlaybackStatus>()
            val switched = withTimeout(12_000) { engine.status.onEach { seen += it }.first { it.entryId == "song-1" } }
            assertTrue(seen.none { it.fadingOut != null && it.entryId == "song-0" }, "The incoming song was shown before it took over")
            assertEquals(32_000.0, requireNotNull(switched.fadingOut).positionMs.toDouble(), 400.0)
            assertEquals(4_000.0, switched.positionMs.toDouble(), 400.0, "The songs must be four seconds into the mix: $switched")
            assertEquals(120.0, switched.bpm)
            val alone = withTimeout(8_000) { engine.status.first { it.entryId == "song-1" && it.fadingOut == null } }
            assertEquals(8_000.0, alone.positionMs.toDouble(), 500.0)
            assertTrue(alone.playing && alone.volume == 1.0 && alone.speed == 1.0)
        } finally { engine.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun seekingBackDuringAMixStaysWithTheSong() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-automix-seek")
        val players = CopyOnWriteArrayList<MpvPlaybackEngine>()
        val engine = CrossfadePlaybackEngine(rhythms = { steadyBeat }) { MpvPlaybackEngine("null").also { players += it } }
        try {
            engine.setAutomix(true)
            engine.loadQueue(silentSongs(directory, 2, 40), positionMs = 26_000)
            // The next song plays along by now, but the listener still sees and hears the first one.
            withTimeout(8_000) { while (players.count { it.status.value.playing } < 2) delay(25) }
            withTimeout(5_000) { engine.status.first { it.positionMs >= 29_000 } }
            assertEquals("song-0", engine.status.value.entryId)
            engine.seek(5_000)
            withTimeout(3_000) { engine.status.first { it.positionMs in 5_000..6_500 } }
            withTimeout(3_000) { while (players.count { it.status.value.playing } != 1) delay(25) }
            val back = engine.status.value
            assertTrue(back.playing && back.entryId == "song-0" && back.fadingOut == null, "Seeking back left the song: $back")
            // Pausing in a mix stops both songs.
            engine.seek(26_500)
            withTimeout(8_000) { while (players.count { it.status.value.playing } < 2) delay(25) }
            engine.pause()
            withTimeout(3_000) { while (players.any { it.status.value.playing }) delay(25) }
        } finally { engine.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun automixLeavesSongsWithoutABeatAndContinuousAlbumsToPlayWithoutABreak() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-automix-gapless")
        val players = CopyOnWriteArrayList<MpvPlaybackEngine>()
        suspend fun play(tracks: List<PlayableTrack>, fromMs: Long, rhythm: SongRhythm) {
            players.clear()
            val engine = CrossfadePlaybackEngine(rhythms = { rhythm }) { MpvPlaybackEngine("null").also { players += it } }
            try {
                engine.setAutomix(true)
                engine.loadQueue(tracks, positionMs = fromMs)
                val seen = mutableListOf<PlaybackStatus>()
                withTimeout(20_000) { engine.status.onEach { seen += it }.first { it.entryId == tracks.last().entryId && it.ended } }
                assertEquals(tracks.map { it.entryId }, seen.mapNotNull { it.entryId }.distinct())
                assertTrue(seen.none { it.fadingOut != null }, "The songs overlapped")
                assertEquals(1, players.size, "One decoder must play the songs to join them without a break")
            } finally { engine.close() }
        }
        try {
            play(silentSongs(directory, 3, 3), 0, SongRhythm())
            val album = listOf(silentSongs(directory, 1, 36)[0], silentSongs(directory.resolve("end").also(Files::createDirectories), 1, 2)[0]
                .copy(id = "end", entryId = "end", continuesAlbum = true))
            play(album, 32_000, steadyBeat)
        } finally { directory.toFile().deleteRecursively() }
    }

    /** A decoder whose song can break while it plays. */
    private class BreakableEngine(private val real: MpvPlaybackEngine = MpvPlaybackEngine("null")) : PlaybackEngine by real {
        private val scope = CoroutineScope(Dispatchers.Default)
        private val broken = MutableStateFlow(false)
        override val status = combine(real.status, broken) { status, broken -> if (broken) status.copy(error = "Broken", playing = false) else status }
            .stateIn(scope, SharingStarted.Eagerly, real.status.value)
        fun breakDown() { broken.value = true; real.pause() }
        override fun load(track: PlayableTrack, positionMs: Long, play: Boolean) { broken.value = false; real.load(track, positionMs, play) }
        override fun loadQueue(tracks: List<PlayableTrack>, startIndex: Int, positionMs: Long, play: Boolean) {
            broken.value = false
            real.loadQueue(tracks, startIndex, positionMs, play)
        }
        override fun close() { scope.cancel(); real.close() }
    }

    /** Runs [test] once two of three songs play together in a mix, before the second one takes over at 32 seconds. */
    private fun inAMix(test: suspend CrossfadePlaybackEngine.(tracks: List<PlayableTrack>, players: List<BreakableEngine>) -> Unit) = runBlocking {
        val directory = Files.createTempDirectory("nevumi-automix-mix")
        val players = CopyOnWriteArrayList<BreakableEngine>()
        val engine = CrossfadePlaybackEngine(rhythms = { steadyBeat }) { BreakableEngine().also { players += it } }
        try {
            val tracks = silentSongs(directory, 3, 40)
            engine.setAutomix(true)
            engine.loadQueue(tracks, positionMs = 26_000)
            withTimeout(8_000) { while (players.count { it.status.value.playing } < 2) delay(25) }
            engine.test(tracks, players)
        } finally { engine.close(); directory.toFile().deleteRecursively() }
    }

    private suspend fun CrossfadePlaybackEngine.awaitTakeover() = withTimeout(10_000) { status.first { it.entryId == "song-1" && it.fadingOut != null } }

    private suspend fun awaitOnePlaying(players: List<PlaybackEngine>) = withTimeout(4_000) { while (players.count { it.status.value.playing } != 1) delay(25) }

    @Test fun aMixPausesAndResumesAsOneAlsoAfterTheNextSongTookOver() = inAMix { _, players ->
        for (current in listOf("song-0", "song-1")) {
            if (current == "song-1") awaitTakeover()
            pause()
            withTimeout(3_000) { while (players.any { it.status.value.playing }) delay(25) }
            delay(150)
            val paused = players.map { it.status.value.positionMs }
            delay(300)
            assertEquals(paused, players.map { it.status.value.positionMs })
            assertEquals(current, status.value.entryId)
            play()
            withTimeout(3_000) { while (players.count { it.status.value.playing } < 2) delay(25) }
        }
        val alone = withTimeout(10_000) { status.first { it.entryId == "song-1" && it.fadingOut == null } }
        assertEquals(8_000.0, alone.positionMs.toDouble(), 700.0, "The songs lost each other while they were paused")
    }

    @Test fun skippingAndSeekingEndAMix() = inAMix { tracks, players ->
        awaitTakeover()
        seek(20_000)
        awaitOnePlaying(players)
        withTimeout(3_000) { status.first { it.entryId == "song-1" && it.positionMs in 20_000..22_000 && it.fadingOut == null } }
        loadQueue(tracks, startIndex = 0, positionMs = 26_000)
        withTimeout(8_000) { status.first { it.entryId == "song-0" && it.positionMs >= 28_500 } }
        assertEquals(2, players.count { it.status.value.playing })
        loadQueue(tracks, startIndex = 2)
        withTimeout(3_000) { status.first { it.entryId == "song-2" && it.playing && it.positionMs in 100..2_000 } }
        awaitOnePlaying(players)
        assertEquals(1.0, status.value.volume)
    }

    @Test fun aQueueThatChangesDuringAMixDropsTheSongThatNoLongerFollows() = inAMix { tracks, players ->
        updateQueue(listOf(tracks[0], tracks[2]))
        awaitOnePlaying(players)
        assertEquals("song-0", status.value.entryId)
        // Too late to mix the new one, so it follows without a break.
        withTimeout(15_000) { status.first { assertNotEquals("song-1", it.entryId); it.entryId == "song-2" && it.playing } }
    }

    @Test fun endingAfterTheCurrentSongStopsAMixThatHasNotTakenOver() = inAMix { _, players ->
        setEndAfterCurrent(true)
        awaitOnePlaying(players)
        withTimeout(15_000) { status.first { assertEquals("song-0", it.entryId); it.ended } }
        assertTrue(players.none { it.status.value.playing })
    }

    @Test fun turningAutomixOffOrChangingTheSpeedStopsTheMixAndKeepsTheQueue() {
        inAMix { _, players ->
            setAutomix(false)
            awaitOnePlaying(players)
            withTimeout(15_000) { status.first { it.entryId == "song-1" && it.playing && it.fadingOut == null } }
        }
        inAMix { _, players ->
            setSpeed(1.5)
            awaitOnePlaying(players)
            assertEquals("song-0", status.value.entryId)
            val next = withTimeout(12_000) { status.first { it.entryId == "song-1" && it.playing } }
            assertNull(next.fadingOut, "Another speed than pitch leaves the beat too blurred to mix")
        }
    }

    @Test fun aSongThatBreaksDuringAMixLeavesTheOtherOneAlone() {
        inAMix { _, players ->
            players.last().breakDown()
            delay(500)
            assertTrue(status.value.let { it.entryId == "song-0" && it.playing && it.error == null }, "${status.value}")
        }
        inAMix { _, players ->
            awaitTakeover()
            players.first().breakDown()
            withTimeout(3_000) { status.first { it.entryId == "song-1" && it.playing && it.fadingOut == null && it.error == null } }
        }
        // The queue answers the error of the current song, so the next one does not play on by itself.
        inAMix { _, players ->
            players.first().breakDown()
            withTimeout(3_000) { status.first { it.entryId == "song-0" && it.error != null } }
            withTimeout(3_000) { while (players.any { it.status.value.playing }) delay(25) }
        }
        // Nor does the previous one, once the next song is the current one.
        inAMix { _, players ->
            awaitTakeover()
            players.last().breakDown()
            withTimeout(3_000) { status.first { it.entryId == "song-1" && it.error != null } }
            withTimeout(3_000) { while (players.any { it.status.value.playing }) delay(25) }
        }
    }

    @Test fun seekingToTheEndOfASongPlaysTheNextOneWithAutomix() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-automix-end")
        val engine = CrossfadePlaybackEngine(rhythms = { steadyBeat }) { MpvPlaybackEngine("null") }
        try {
            engine.setAutomix(true)
            engine.loadQueue(silentSongs(directory, 2, 40), positionMs = 10_000)
            // Late enough for the mix to be planned.
            val playing = withTimeout(5_000) { engine.status.first { it.playing && it.bpm != null && it.positionMs > 10_500 } }
            engine.seek(playing.durationMs)
            withTimeout(5_000) { engine.status.first { it.entryId == "song-1" && it.playing && it.positionMs > 300 } }
            Unit
        } finally { engine.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun automixCrossfadesSongsItCannotMix() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-automix-crossfade")
        val engine = CrossfadePlaybackEngine(rhythms = { SongRhythm() }) { MpvPlaybackEngine("null") }
        try {
            engine.setAutomix(true)
            engine.setCrossfadeDuration(2_000)
            engine.loadQueue(silentSongs(directory, 2, 8), positionMs = 4_000)
            val fading = withTimeout(6_000) { engine.status.first { it.entryId == "song-1" && it.fadingOut != null } }
            assertEquals(6_000.0, requireNotNull(fading.fadingOut).positionMs.toDouble(), 400.0)
        } finally { engine.close(); directory.toFile().deleteRecursively() }
    }

    /** Reports a load only on [flush], as Android's decoder does once its main thread runs the command. */
    private class PostedEngine : PlaybackEngine {
        private val posted = ConcurrentLinkedQueue<() -> Unit>()
        val loads = CopyOnWriteArrayList<String>()
        val updates = CopyOnWriteArrayList<List<String>>()
        @Volatile var effectsFailure: Exception? = null
        @Volatile var loadFailure: Exception? = null
        override val status = MutableStateFlow(PlaybackStatus())
        fun flush() { while (true) (posted.poll() ?: return)() }
        override fun load(track: PlayableTrack, positionMs: Long, play: Boolean) = loadQueue(listOf(track), 0, positionMs, play)
        override fun loadQueue(tracks: List<PlayableTrack>, startIndex: Int, positionMs: Long, play: Boolean) {
            loadFailure?.let { throw it }
            val track = tracks[startIndex]
            loads += track.entryId
            posted += { status.update { it.copy(trackId = track.id, entryId = track.entryId, durationMs = 10_000, positionMs = positionMs,
                playing = play, ended = false) } }
        }
        override fun updateQueue(tracks: List<PlayableTrack>) { updates += tracks.map { it.entryId } }
        override fun play() {}
        override fun pause() {}
        override fun seek(positionMs: Long) {}
        override fun setVolume(volume: Double) {}
        override fun setSpeed(speed: Double) {}
        override fun setPitch(pitch: Double) {}
        override suspend fun setAudioEffects(effects: AudioEffects) { effectsFailure?.let { throw it } }
        override fun setRepeat(mode: RepeatMode, playCount: Int?) { status.update { it.copy(repeatMode = mode, repeatPlays = playCount) } }
        override fun close() {}
    }

    @Test fun aRejectedAudioEffectFailsOnlyThatChange() = runBlocking {
        val decoder = PostedEngine()
        val engine = CrossfadePlaybackEngine { decoder }
        try {
            decoder.effectsFailure = IllegalStateException("The decoder rejected the filter chain")
            assertFailsWith<IllegalStateException> { withTimeout(2_000) { engine.setAudioEffects(AudioEffects()) } }
            decoder.effectsFailure = null
            engine.loadQueue(listOf(PlayableTrack("song", audio)), play = false)
            // Completes only after the worker ran the load.
            withTimeout(2_000) { engine.setAudioEffects(AudioEffects()) }
            assertEquals(listOf("song"), decoder.loads)
        } finally { engine.close() }
    }

    @Test fun aQueueUpdateBeforeTheDecoderReportsALoadKeepsTheLoadedSong() = runBlocking {
        val decoder = PostedEngine()
        val engine = CrossfadePlaybackEngine { decoder }
        try {
            val first = (1..2).map { PlayableTrack("song", audio, entryId = "first-$it") }
            val second = (1..2).map { PlayableTrack("song", audio, entryId = "second-$it") }
            engine.loadQueue(first, play = false)
            engine.setAudioEffects(AudioEffects())
            decoder.flush()
            engine.loadQueue(second, play = false)
            engine.updateQueue(second)
            engine.setAudioEffects(AudioEffects())
            assertEquals(second.map { it.entryId }, decoder.updates.last())
            // Without gapless playback the decoder holds only the current song, which stays the newly loaded one.
            engine.setGaplessPlayback(false)
            engine.setAudioEffects(AudioEffects())
            decoder.flush()
            engine.loadQueue(second, 1, play = false)
            engine.updateQueue(second)
            engine.setAudioEffects(AudioEffects())
            assertEquals(listOf("second-2"), decoder.updates.last())
        } finally { engine.close() }
    }

    @Test fun anEndedSongStartsTheNextSongOnceWhileTheDecoderLoadsIt() = runBlocking {
        val decoders = CopyOnWriteArrayList<PostedEngine>()
        val engine = CrossfadePlaybackEngine { PostedEngine().also { decoders += it } }
        try {
            val tracks = (1..3).map { PlayableTrack("song", audio, entryId = "entry-$it") }
            engine.setCrossfadeDuration(1_000)
            engine.loadQueue(tracks)
            engine.setAudioEffects(AudioEffects())
            val decoder = decoders.first()
            decoder.flush()
            // The standby player never reports its song either, so the ended song falls back to loading the next one.
            decoder.status.update { it.copy(positionMs = 10_000, playing = false, ended = true) }
            withTimeout(2_000) { while (decoder.loads.size < 2) delay(10) }
            delay(300)
            assertEquals(listOf("entry-1", "entry-2"), decoder.loads)
        } finally { engine.close() }
    }

    @Test fun removingTheSongThatIsStillLoadingKeepsTheSongTheDecoderPlays() = runBlocking {
        val decoder = PostedEngine()
        val engine = CrossfadePlaybackEngine { decoder }
        try {
            val tracks = (1..3).map { PlayableTrack("song", audio, entryId = "entry-$it") }
            engine.setGaplessPlayback(false)
            engine.loadQueue(tracks)
            engine.setAudioEffects(AudioEffects())
            decoder.flush()
            decoder.status.update { it.copy(positionMs = 10_000, playing = false, ended = true) }
            withTimeout(2_000) { while (decoder.loads.size < 2) delay(10) }
            // The decoder has not reported the next song yet when the user removes it.
            engine.updateQueue(tracks - tracks[1])
            engine.setAudioEffects(AudioEffects())
            assertEquals(listOf("entry-1"), decoder.updates.last())
            // The song that still plays ends, so playback continues with the song after the removed one.
            withTimeout(2_000) { while (decoder.loads.size < 3) delay(10) }
            assertEquals(listOf("entry-1", "entry-2", "entry-3"), decoder.loads)
        } finally { engine.close() }
    }

    @Test fun aFailedLoadOfTheNextSongIsTriedAgain() = runBlocking {
        val decoders = CopyOnWriteArrayList<PostedEngine>()
        val engine = CrossfadePlaybackEngine { PostedEngine().also { decoders += it } }
        try {
            val tracks = (1..2).map { PlayableTrack("song", audio, entryId = "entry-$it") }
            engine.setCrossfadeDuration(1_000)
            engine.loadQueue(tracks)
            engine.setAudioEffects(AudioEffects())
            val decoder = decoders.first()
            decoder.flush()
            decoder.loadFailure = IllegalStateException("The decoder is unavailable")
            decoder.status.update { it.copy(positionMs = 10_000, playing = false, ended = true) }
            delay(300)
            decoder.loadFailure = null
            withTimeout(2_000) { while (decoder.loads.size < 2) delay(10) }
            assertEquals(listOf("entry-1", "entry-2"), decoder.loads)
        } finally { engine.close() }
    }
}
