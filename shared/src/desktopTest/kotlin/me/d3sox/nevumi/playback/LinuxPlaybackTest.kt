package me.d3sox.nevumi.playback

import me.d3sox.nevumi.testing.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertNotNull
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.math.PI
import kotlin.math.sin

class LinuxPlaybackTest {
    @Test
    fun theDefaultAudioOutputUsesTheSystemDeviceAndAdvancesPlayback() = runBlocking {
        MpvPlaybackEngine().use { engine ->
            engine.setVolume(0.0)
            val source = testAssets.resolve("fixture.flac")
            engine.load(PlayableTrack("system-output", source.toString()))
            val loaded = withTimeout(5_000) { engine.status.first { it.error != null || it.playing && it.positionMs > 100 } }
            assertNull(loaded.error, "Default playback must use a real automatic output: ${loaded.error}")
            assertTrue(loaded.playing)
        }
    }

    @Test
    fun localFilesWithSpacesAccentsAndUriCharactersProduceAudibleSamples() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-local-audio")
        try {
            val fixture = testAssets.resolve("fixture.flac")
            val song = Files.copy(fixture, directory.resolve("ROSALÍA - A pale #1 100%.flac"))
            for ((index, location) in listOf(song.toString(), song.toUri().toString()).withIndex()) {
                val output = directory.resolve("output-$index.wav")
                MpvPlaybackEngine("pcm", pcmOutputFile = output.toString()).use { engine ->
                    engine.load(PlayableTrack("local", location))
                    val terminal = withTimeout(5_000) { engine.status.first { it.ended || it.error != null } }
                    assertNull(terminal.error, "Playing $location failed: ${terminal.error}")
                }
                val bytes = Files.readAllBytes(output)
                assertTrue(bytes.size > 10_000, "Playback must output decoded samples, not an empty WAV")
                assertTrue(bytes.drop(44).any { it != 0.toByte() }, "Playback must be audible")
            }
        } finally { directory.toFile().deleteRecursively() }
    }

    @Test
    fun pausingTheBufferedEndOfARepeatingSongKeepsItsPositionAndRemainingPlayCount() = runBlocking {
        MpvPlaybackEngine("null").use { engine ->
            val source = northernLight.toString()
            engine.setRepeat(RepeatMode.ONE, 2)
            engine.load(PlayableTrack("loop-tail", source), positionMs = 2_600)
            val first = withTimeout(2_000) { engine.status.first { it.playing && it.positionMs >= 2_550 } }
            assertEquals(2, first.repeatPlays)
            engine.pause()
            delay(150)
            val paused = engine.status.value
            assertTrue(!paused.playing && !paused.ended)
            assertTrue(paused.positionMs >= 2_550)
            assertEquals(2, paused.repeatPlays)
            assertEquals(first.playbackId, paused.playbackId)
            engine.play()
            // The status that starts the repeat carries its new playback and the lower count together. Waiting for a moment
            // within its first 250 ms instead missed it on slow runners, since a status flow only keeps the latest value.
            val repeated = try { withTimeout(4_000) { engine.status.first { it.playbackId != null && it.playbackId != first.playbackId } } }
            catch (error: Exception) { throw AssertionError("Resumed repeat: ${engine.status.value}; paused: $paused", error) }
            assertEquals(1, repeated.repeatPlays, "Resumed repeat: $repeated")
            assertTrue(repeated.positionMs < 1_000, "Resumed repeat: $repeated")
            withTimeout(4_000) { engine.status.first { it.ended } }
            Unit
        }
    }

    @Test
    fun seekingBackWhileTheRepeatIsBufferedStillPlaysTheRepeat() = runBlocking {
        MpvPlaybackEngine("null").use { engine ->
            engine.setRepeat(RepeatMode.ONE, 2)
            engine.load(PlayableTrack("loop-tail", northernLight.toString()), positionMs = 2_600)
            val first = withTimeout(2_000) { engine.status.first { it.playing && it.positionMs >= 2_550 } }
            engine.seek(2_600)
            val repeated = withTimeout(4_000) { engine.status.first { it.ended || it.playbackId != first.playbackId } }
            assertTrue(!repeated.ended && repeated.positionMs < 1_000, "Repeat after a seek: $repeated")
            assertEquals(1, repeated.repeatPlays)
        }
    }

    @Test
    fun theBufferedTailOfASongRemainsPlayingAndCanBePausedBeforeItActuallyEnds() = runBlocking {
        val engine = MpvPlaybackEngine("null")
        try {
            val source = northernLight.toString()
            engine.load(PlayableTrack("tail", source), positionMs = 2_600)
            withTimeout(2_000) { engine.status.first { it.playing && !it.ended && it.positionMs >= 2_550 } }
            engine.pause()
            withTimeout(1_000) { engine.status.first { !it.playing } }
            kotlinx.coroutines.delay(100)
            assertEquals(false, engine.status.value.ended, "Paused buffered tail: ${engine.status.value}")
            engine.play()
            withTimeout(2_000) { engine.status.first { it.ended } }
            assertEquals(3_000, engine.status.value.positionMs)
        } finally { engine.close() }
    }

    @Test
    fun aPlaybackIdentitySurvivesPauseSeekAndQueueEditsButChangesForRepeatsAndTheNextEntry() = runBlocking {
        MpvPlaybackEngine(audioOutput = "null").use { engine ->
            val audio = northernLight.toString()
            val tracks = listOf(PlayableTrack("song", audio, entryId = "first"), PlayableTrack("song", audio, entryId = "next"))
            engine.loadQueue(tracks)
            val first = withTimeout(3_000) { engine.status.first { it.playing } }
            assertNotNull(first.playbackId)
            engine.pause()
            withTimeout(2_000) { engine.status.first { !it.playing } }
            engine.seek(500)
            withTimeout(2_000) { engine.status.first { !it.playing && it.positionMs >= 450 } }
            engine.updateQueue(tracks.map { it.copy(title = "Updated title") })
            assertEquals(first.playbackId, engine.status.value.playbackId)
            engine.setRepeat(RepeatMode.ONE, playCount = 2)
            engine.play()
            withTimeout(2_000) { engine.status.first { it.playing } }
            assertEquals(first.playbackId, engine.status.value.playbackId)
            engine.seek(2_000)
            withTimeout(2_000) { engine.status.first { it.playing && it.positionMs >= 1_950 } }
            val repeated = withTimeout(4_000) { engine.status.first { it.playing && it.positionMs in 50..1_900 } }
            assertNotNull(repeated.playbackId)
            assertNotEquals(first.playbackId, repeated.playbackId)
            assertEquals("first" to 1, repeated.entryId to repeated.repeatPlays)
            engine.seek(2_700)
            val next = withTimeout(4_000) { engine.status.first { it.entryId == "next" && it.playing } }
            assertNotNull(next.playbackId)
            assertNotEquals(repeated.playbackId, next.playbackId)
            assertEquals(RepeatMode.OFF to null, next.repeatMode to next.repeatPlays)
        }
    }

    @Test
    fun aSongAddedJustAsTheLastOneEndsPlaysOn() = runBlocking {
        MpvPlaybackEngine(audioOutput = "null").use { engine ->
            val tracks = listOf("last", "added").map { PlayableTrack("song", northernLight.toString(), entryId = it) }
            engine.loadQueue(tracks.take(1))
            withTimeout(3_000) { engine.status.first { it.playing } }
            // mpv reaches the end at once, but the status reports it only with its next update.
            engine.seek(3_000)
            engine.updateQueue(tracks)
            withTimeout(3_000) { engine.status.first { it.entryId == "added" && it.playing } }
            Unit
        }
    }

    @Test
    fun repeatingTheWholeQueueReturnsToItsFirstOccurrenceAndCanBeTurnedOff() = runBlocking {
        MpvPlaybackEngine(audioOutput = "null").use { engine ->
            val audio = northernLight.toString()
            engine.setRepeat(RepeatMode.ALL)
            engine.loadQueue(listOf(PlayableTrack("song", audio, entryId = "first"),
                PlayableTrack("song", audio, entryId = "last")), startIndex = 1, positionMs = 2_000)
            withTimeout(3_000) { engine.status.first { it.entryId == "last" && it.playing } }
            val repeated = withTimeout(4_000) { engine.status.first { it.entryId == "first" && it.playing } }
            assertEquals("song", repeated.trackId)
            engine.setRepeat(RepeatMode.OFF)
            engine.seek(2_700)
            withTimeout(4_000) { engine.status.first { it.entryId == "last" && it.playing } }
            engine.seek(2_700)
            val ended = withTimeout(4_000) { engine.status.first { it.ended } }
            assertEquals("last" to false, ended.entryId to ended.playing)
        }
    }

    @Test
    fun repeatingOneSongKeepsTheSameOccurrenceAndTurningRepeatOffAdvancesTheQueue() = runBlocking {
        MpvPlaybackEngine(audioOutput = "null").use { engine ->
            val audio = northernLight.toString()
            engine.setRepeat(RepeatMode.ONE)
            engine.loadQueue(listOf(PlayableTrack("song", audio, entryId = "first"),
                PlayableTrack("song", audio, entryId = "next")), positionMs = 2_000)
            val first = try { withTimeout(3_000) { engine.status.first { it.entryId == "first" && it.positionMs >= 1_950 && it.playing } } }
            catch (error: Exception) { throw AssertionError("Repeat load: ${engine.status.value}", error) }
            val repeated = withTimeout(4_000) { engine.status.first { it.playing && it.positionMs in 50..1_900 } }
            assertEquals("first", repeated.entryId)
            assertNotNull(repeated.playbackId)
            assertNotEquals(first.playbackId, repeated.playbackId)
            engine.pause()
            withTimeout(2_000) { engine.status.first { !it.playing } }
            engine.seek(1_000)
            withTimeout(2_000) { engine.status.first { !it.playing && it.positionMs >= 950 } }
            engine.seek(0)
            withTimeout(2_000) { engine.status.first { !it.playing && it.positionMs < 50 } }
            assertEquals(repeated.playbackId, engine.status.value.playbackId)
            engine.setRepeat(RepeatMode.OFF)
            engine.seek(2_700)
            engine.play()
            val next = withTimeout(4_000) { engine.status.first { it.entryId == "next" && it.playing } }
            assertEquals("song", next.trackId)
        }
    }

    @Test
    fun aFailedAudioLoadReportsAnErrorAndANewLoadCanRecover() = runBlocking {
        val directory = Files.createTempDirectory("missing-audio")
        try {
            MpvPlaybackEngine(audioOutput = "null").use { engine ->
                engine.load(PlayableTrack("unreadable", directory.resolve("missing.flac").toString(), entryId = "unreadable-entry"))
                val failed = withTimeout(3_000) { engine.status.first { it.error != null } }
                assertEquals("unreadable" to "unreadable-entry", failed.trackId to failed.entryId)
                assertEquals(false, failed.playing)
                val audio = northernLight.toString()
                engine.load(PlayableTrack("readable", audio, entryId = "readable-entry"))
                val recovered = withTimeout(3_000) { engine.status.first { it.playing && it.positionMs > 50 } }
                assertEquals("readable", recovered.trackId)
                assertEquals(null, recovered.error)
            }
        } finally { directory.toFile().deleteRecursively() }
    }

    @Test
    fun seekingDuringAnInitialPausedLoadUsesTheRequestedPlayheadAfterDecoding() = runBlocking {
        MpvPlaybackEngine(audioOutput = "null").use { engine ->
            val audio = northernLight.toString()
            engine.load(PlayableTrack("song", audio), play = false)
            engine.seek(1_500)
            val loaded = withTimeout(3_000) { engine.status.first { it.durationMs == 3_000L } }
            assertEquals(1_500L, loaded.positionMs)
            assertEquals(false, loaded.playing)
        }
    }

    @Test
    fun playingImmediatelyAfterLoadingAPausedTrackStartsItWhenDecodingFinishes() = runBlocking {
        MpvPlaybackEngine(audioOutput = "null").use { engine ->
            val audio = northernLight.toString()
            engine.load(PlayableTrack("song", audio), play = false)
            engine.play()
            val loaded = withTimeout(3_000) { engine.status.first { it.durationMs == 3_000L } }
            assertEquals(true, loaded.playing)
        }
    }

    @Test
    fun pausingImmediatelyAfterStartingALoadPreventsPlaybackWhenDecodingFinishes() = runBlocking {
        MpvPlaybackEngine(audioOutput = "null").use { engine ->
            val audio = northernLight.toString()
            engine.load(PlayableTrack("song", audio))
            engine.pause()
            val loaded = withTimeout(3_000) { engine.status.first { it.durationMs == 3_000L } }
            assertEquals(false, loaded.playing)
        }
    }

    @Test
    fun editingTheQueuePreservesPausedAudioAndPlaysTheInsertedNextEntry() = runBlocking {
        MpvPlaybackEngine(audioOutput = "null").use { engine ->
            val audio = northernLight.toString()
            val first = PlayableTrack("song", audio, entryId = "first")
            val last = PlayableTrack("song", audio, entryId = "last")
            engine.loadQueue(listOf(first, last), positionMs = 2_000, play = false)
            withTimeout(3_000) { engine.status.first { it.durationMs == 3_000L } }
            engine.updateQueue(listOf(first, PlayableTrack("song", audio, entryId = "inserted"), last))
            delay(150)
            assertEquals("first" to false, engine.status.value.entryId to engine.status.value.playing)
            kotlin.test.assertTrue(engine.status.value.positionMs in 1_900..2_100)
            engine.play()
            val next = withTimeout(4_000) { engine.status.first { it.entryId == "inserted" && it.playing } }
            assertEquals("song", next.trackId)
        }
    }

    @Test
    fun advancingToAStalledStreamReportsBufferingInsteadOfPlaying() = runBlocking {
        // Ten seconds of a mono 16-bit sine; the server sends one and stalls, so mpv is still opening the stream.
        val rate = 44_100
        val file = Files.createTempFile("nevumi-stalled", ".wav")
        val audio = Files.readAllBytes(writeWav(file, rate * 10, rate) { sin(2 * PI * 440 * it / rate) * 0.25 })
        Files.delete(file)
        val sent = 44 + rate * 2
        val release = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
            executor = Executors.newCachedThreadPool()
            createContext("/song.wav") { exchange ->
                exchange.responseHeaders.add("Content-Type", "audio/wav")
                exchange.sendResponseHeaders(200, audio.size.toLong())
                exchange.responseBody.use { body ->
                    body.write(audio, 0, sent)
                    body.flush()
                    release.await(20, TimeUnit.SECONDS)
                    body.write(audio, sent, audio.size - sent)
                }
            }
            start()
        }
        try {
            MpvPlaybackEngine("null").use { engine ->
                val local = testAssets.resolve("fixture.flac").toString()
                engine.loadQueue(listOf(PlayableTrack("local", local, entryId = "local"),
                    PlayableTrack("stream", "http://127.0.0.1:${server.address.port}/song.wav", entryId = "stream")), positionMs = 2_700)
                withTimeout(5_000) { engine.status.first { it.entryId == "stream" } }
                delay(500)
                val opening = engine.status.value
                assertEquals(listOf("stream", true, false, null), listOf(opening.entryId, opening.playWhenReady, opening.playing, opening.error),
                    "A stream that is still opening must not report playing: $opening")
                release.countDown()
                withTimeout(10_000) { engine.status.first { it.entryId == "stream" && it.playing && it.positionMs > 100 } }
                Unit
            }
        } finally {
            release.countDown()
            server.stop(0)
            (server.executor as java.util.concurrent.ExecutorService).shutdownNow()
        }
    }
}
