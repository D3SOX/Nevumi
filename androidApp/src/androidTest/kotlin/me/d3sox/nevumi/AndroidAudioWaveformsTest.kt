package me.d3sox.nevumi

import androidx.test.platform.app.InstrumentationRegistry
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.library.TrackSource
import me.d3sox.nevumi.playback.AndroidAudioWaveforms
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID
import me.d3sox.nevumi.playback.PreparedAudioWaveforms
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first

class AndroidAudioWaveformsTest {
    @Test fun mediaStoreMp3WaveformsPreemptBackgroundWorkAndStayCachedWhenReturningToTheSong() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val longFile = instrumentation.fixtureFile("waveform-long.flac")
        val uri = instrumentation.addDeviceSong("waveform-four-minutes.mp3", "Music/NevumiWaveformTests", "nevumi-waveform-${UUID.randomUUID()}.mp3")
        val prepared = PreparedAudioWaveforms(AndroidAudioWaveforms(context), idleDelayMs = 20)
        try {
            prepared.prepare(listOf(TrackSource("background:${longFile.name}", SourceKind.LOCAL, longFile.toURI().toString()) to 600_000L), true)
            withTimeout(2_000) { prepared.preparation.first { it.running } }
            delay(50)
            val source = TrackSource("foreground:$uri", SourceKind.LOCAL, uri.toString())
            val waveform = withTimeout(15_000) { prepared.load(source, 240_000) }
            assertEquals(128, waveform.size)
            assertEquals("The opened song must not wait for the background song", 0, prepared.preparation.value.prepared)
            // Without the song, only the cache can return its waveform.
            context.contentResolver.delete(uri, null, null)
            assertEquals(waveform, prepared.load(source, 240_000))
        } finally {
            prepared.close(); longFile.delete()
            // Android can deny access to a song that is already deleted.
            try { context.contentResolver.delete(uri, null, null) } catch (_: SecurityException) { }
        }
    }

    @Test fun longTracksProduceAWaveformWithoutWaitingForTheWholeSongToPlay() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val file = instrumentation.fixtureFile("waveform-long.flac")
        try {
            val source = TrackSource("long:${file.name}", SourceKind.LOCAL, file.toURI().toString(),
                modifiedAt = file.lastModified(), indexedSize = file.length())
            // Allow shared-emulator scheduling delays while still catching per-buffer waits.
            val peaks = withTimeout(10_000) { AndroidAudioWaveforms(context).load(source, 600_000) }
            assertEquals(128, peaks.size)
            assertTrue(file.delete())
            assertEquals("Only the cache can return a deleted song's waveform", peaks, AndroidAudioWaveforms(context).load(source, 600_000))
        } finally { file.delete() }
    }

    @Test fun theSoundOfASongIsHeardInItsMiddle() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        for ((name, durationMs) in listOf("waveform-four-minutes.mp3" to 240_000L, "waveform-long.flac" to 600_000L)) {
            val file = instrumentation.fixtureFile(name)
            try {
                val source = TrackSource("sound:${file.name}", SourceKind.LOCAL, file.toURI().toString())
                assertNotNull(name, withTimeout(10_000) { AndroidAudioWaveforms(context).sound(source, durationMs) })
            } finally { file.delete() }
        }
        val short = instrumentation.fixtureFile("waveform.mp3")
        try {
            assertNull("Less than a second says nothing about a song", AndroidAudioWaveforms(context).sound(TrackSource("short", SourceKind.LOCAL, short.toURI().toString()), 800))
        } finally { short.delete() }
    }

    @Test fun commonFormatsPreserveTheAudibleQuietAndLoudSections() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val reader = AndroidAudioWaveforms(context)
        for (format in listOf("wav", "flac", "mp3")) {
            val file = instrumentation.fixtureFile("waveform.$format")
            try {
                val peaks = reader.load(TrackSource("local:${file.name}", SourceKind.LOCAL, file.toURI().toString(),
                    modifiedAt = file.lastModified(), indexedSize = file.length()), 800)
                assertEquals("$format must show real audio peaks", 128, peaks.size)
                val quiet = peaks.subList(8, 48).average()
                val loud = peaks.subList(80, 120).average()
                assertTrue("$format must preserve the loudness difference: $quiet / $loud", loud > quiet * 4)
                assertTrue(peaks.all { it.isFinite() && it in 0f..1f })
                assertEquals(peaks, reader.load(TrackSource("local:${file.name}", SourceKind.LOCAL, file.toURI().toString(),
                    modifiedAt = file.lastModified(), indexedSize = file.length()), 800))
            } finally { file.delete() }
        }
    }

    @Test fun soundEdgesSkipLeadingSilenceAndANearSilentTailForDecodedAndRawAudio() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        // One second of silence, two seconds of music, one second 50 dB down, then one second of silence.
        val flac = instrumentation.fixtureFile("sound-edges.flac")
        val wav = File(context.cacheDir, "edges-${UUID.randomUUID()}.wav")
        try {
            wav.writeWav(48_000, 5) { frame, _ ->
                val amplitude = when (frame / 48_000) { 1, 2 -> .5; 3 -> .5 * .003; else -> 0.0 }
                kotlin.math.sin(2 * Math.PI * 440 * frame / 48_000) * amplitude * 32_767
            }
            for (file in listOf(flac, wav)) {
                val source = TrackSource("local:${file.name}", SourceKind.LOCAL, file.toURI().toString(),
                    modifiedAt = file.lastModified(), indexedSize = file.length())
                assertNull("Edges must never start a decoder", AndroidAudioWaveforms(context).soundEdges(source))
                assertEquals(128, AndroidAudioWaveforms(context).load(source, 5_000).size)
                val edges = requireNotNull(AndroidAudioWaveforms(context).soundEdges(source)) { "${file.name} edges must be cached" }
                assertEquals("${file.name} sound starts after its leading silence: $edges", 1_000.0, edges.startMs.toDouble(), 100.0)
                assertEquals("${file.name} sound ends before its near-silent tail: $edges", 3_000.0, edges.endMs.toDouble(), 100.0)
            }
        } finally { flac.delete(); wav.delete() }
    }
}
