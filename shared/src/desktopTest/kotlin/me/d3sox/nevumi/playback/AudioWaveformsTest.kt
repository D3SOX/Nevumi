package me.d3sox.nevumi.playback

import me.d3sox.nevumi.testing.*
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.library.TrackSource
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.math.sin
import kotlin.test.*

class AudioWaveformsTest {
    @Test fun shortTransientsDoNotFlattenTheWaveformOfQuietAndLoudMusic() = runBlocking {
        val directory = Files.createTempDirectory("waveform-dynamics").toFile()
        val file = directory.resolve("transients.wav")
        writeWav(file.toPath(), 6_400) { sample ->
            if (sample % 32 == 0) .95 else sin(sample * 2 * Math.PI * 440 / 8_000) * (if (sample < 3_200) .05 else .8)
        }
        try {
            val waveform = FfmpegAudioWaveforms(directory.resolve("cache").path)
                .load(TrackSource("transients", SourceKind.LOCAL, file.path), 800)
            val quiet = waveform.subList(8, 48).average()
            val loud = waveform.subList(80, 120).average()
            assertTrue(loud > quiet * 2.5, "Waveform must show musical dynamics even when brief peaks are equally loud: $quiet / $loud")
        } finally { directory.deleteRecursively() }
    }

    @Test
    fun supportedFormatsShowTheActualQuietAndLoudPartsOfTheAudio() = runBlocking {
        val directory = Files.createTempDirectory("audio-waveforms").toFile()
        val wav = directory.resolve("wave.wav")
        writeWav(wav.toPath(), 6_400) { sample ->
            val amplitude = if (sample < 3_200) .1 else .8
            sin(sample * 2 * Math.PI * 440 / 8_000) * amplitude
        }
        try {
            for ((format, codec) in listOf("flac" to "flac", "mp3" to "libmp3lame")) {
                val conversion = ProcessBuilder("ffmpeg", "-v", "error", "-i", wav.path, "-c:a", codec, directory.resolve("wave.$format").path)
                    .redirectErrorStream(true).start()
                val error = conversion.inputStream.bufferedReader().readText()
                assertEquals(0, conversion.waitFor(), error)
            }
            val reader = FfmpegAudioWaveforms(directory.resolve("cache").path)
            for (format in listOf("wav", "mp3", "flac")) {
                val file = directory.resolve("wave.$format")
                val peaks = reader.load(TrackSource("local:$format", SourceKind.LOCAL, file.path,
                    modifiedAt = file.lastModified(), indexedSize = file.length()), 800)
                assertEquals(128, peaks.size, "$format must have real audio peaks")
                val quiet = peaks.subList(8, 48).average()
                val loud = peaks.subList(80, 120).average()
                assertTrue(loud > quiet * 4, "$format must preserve the loudness difference, quiet=$quiet loud=$loud")
                assertTrue(peaks.all { it.isFinite() && it in 0f..1f })
            }
        } finally { directory.deleteRecursively() }
    }

    @Test fun soundEdgesSkipLeadingSilenceAndANearSilentTailAndSurviveTheCache() = runBlocking {
        val directory = Files.createTempDirectory("sound-edges").toFile()
        val wav = directory.resolve("edges.wav")
        // One second of silence, two seconds of music, one second of a tail 50 dB down, then one second of silence.
        val frames = 8_000 * 5
        writeWav(wav.toPath(), frames) { sample ->
            val amplitude = when (sample / 8_000) { 1, 2 -> .5; 3 -> .5 * .003; else -> 0.0 }
            sin(sample * 2 * Math.PI * 440 / 8_000) * amplitude
        }
        try {
            val conversion = ProcessBuilder("ffmpeg", "-v", "error", "-i", wav.path, directory.resolve("edges.flac").path)
                .redirectErrorStream(true).start()
            val error = conversion.inputStream.bufferedReader().readText()
            assertEquals(0, conversion.waitFor(), error)
            for (format in listOf("wav", "flac")) {
                val file = directory.resolve("edges.$format")
                val source = TrackSource("local:$format", SourceKind.LOCAL, file.path, modifiedAt = file.lastModified(), indexedSize = file.length())
                val cache = directory.resolve("cache").path
                assertNull(FfmpegAudioWaveforms(cache).soundEdges(source), "Edges must never start a decoder")
                assertEquals(128, FfmpegAudioWaveforms(cache).load(source, 5_000).size)
                val edges = assertNotNull(FfmpegAudioWaveforms(cache).soundEdges(source), "$format edges must be cached")
                assertEquals(1_000.0, edges.startMs.toDouble(), 50.0, "$format sound starts after its leading silence")
                assertEquals(3_000.0, edges.endMs.toDouble(), 50.0, "$format sound ends before its near-silent tail")
            }
            assertTrue(directory.resolve("cache").listFiles().orEmpty().none { it.name.endsWith(".rms.json") })
        } finally { directory.deleteRecursively() }
    }

    @Test fun mp3sAreMeasuredFromTheirSpectrumAsLoudAsADecoderHearsThem() = runBlocking {
        val directory = Files.createTempDirectory("mp3-loudness").toFile()
        fun mp3(name: String) = directory.resolve("$name.mp3")
        // A tone under beats of noise, which need short blocks. It starts after a second, gets louder and ends before the file.
        val beats = "between(t,1,58)*(.05+.4*gt(t,29))*(sin(2*PI*220*t)+(random(0)-.5)*lt(mod(t,.5),.05))"
        val encodings = mapOf("cbr" to "-b:a 320k", "joint" to "-b:a 128k -ar 44100", "vbr" to "-q:a 5 -ar 32000", "mono" to "-ac 1 -b:a 96k",
            "untagged" to "-b:a 192k -write_xing 0", "low" to "-ar 22050", "short" to "-t 2")
        try {
            val encoder = ProcessBuilder(listOf("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "aevalsrc='$beats|.5*$beats':s=48000:d=60") +
                encodings.flatMap { (name, options) -> options.split(" ") + mp3(name).path }).redirectErrorStream(true).start()
            val error = encoder.inputStream.bufferedReader().readText()
            assertEquals(0, encoder.waitFor(), error)
            // Only some frames of a song this long are read.
            val long = java.io.File(System.getProperty("nevumi.testRoot"), "androidApp/src/androidTest/assets/waveform-four-minutes.mp3")
            for ((file, durationMs) in (encodings.keys - "low" - "short").map { mp3(it) to 60_000L } + (long to 240_000L)) {
                val measured = assertNotNull(mp3Analysis(durationMs, rhythm = true, usualDelay = 0) { file.inputStream() }, "${file.name} must not need a decoder")
                // The reader takes the same shortcut for MP3s, so it gets what FFmpeg makes of them.
                val wav = directory.resolve("${file.name}.wav")
                val conversion = ProcessBuilder("ffmpeg", "-v", "error", "-i", file.path, wav.path).redirectErrorStream(true).start()
                val problem = conversion.inputStream.bufferedReader().readText()
                assertEquals(0, conversion.waitFor(), problem)
                val source = TrackSource(file.name, SourceKind.LOCAL, wav.path)
                val reader = FfmpegAudioWaveforms(directory.resolve("cache").path)
                val beats = reader.rhythm(source, durationMs)?.beats
                if (file != long) {
                    assertEquals(assertNotNull(beats).beatMs, assertNotNull(measured.rhythm?.beats, "${file.name} has a beat").beatMs, .02, "${file.name} tempo")
                    assertEquals(beats.introMs, measured.rhythm.beats.introMs, 3.0, "${file.name} beat")
                }
                val decoded = assertNotNull(reader.cached(source))
                // FFmpeg halves the energy of mono when it makes it stereo.
                val level = if (file == mp3("mono")) kotlin.math.sqrt(2f) else 1f
                val difference = decoded.indices.maxOf { kotlin.math.abs(decoded[it] * level - measured.peaks[it]) } / (decoded.max() * level)
                assertTrue(difference < .12, "${file.name} differs by $difference")
                val edges = assertNotNull(reader.soundEdges(source))
                assertEquals(edges.startMs.toDouble(), measured.edges!!.startMs.toDouble(), 100.0, "${file.name} start")
                assertEquals(edges.endMs.toDouble(), measured.edges!!.endMs.toDouble(), 100.0, "${file.name} end")
                val sound = assertNotNull(file.inputStream().use { mp3Sound(it, durationMs) }, "${file.name} must not need a decoder to be heard")
                val heard = assertNotNull(decodedSound(file, durationMs, if (file == mp3("joint") || file == long) 8_268 else if (file == mp3("vbr")) 8_000 else 7_500))
                val likeness = sound.rhythm.indices.sumOf { (sound.rhythm[it] * heard.rhythm[it]).toDouble() }
                assertTrue(likeness > .98, "${file.name} has another rhythm: $likeness")
            }
            assertNull(mp3("low").inputStream().use { mp3Loudness(it, 60_000) }, "MPEG-2 needs a decoder")
            assertNull(mp3("low").inputStream().use { mp3Sound(it, 60_000) }, "MPEG-2 needs a decoder")
            assertNull(mp3("short").inputStream().use { mp3Loudness(it, 2_000) }, "A short song has too few frames for its bars")
        } finally { directory.deleteRecursively() }
    }

    @Test fun quietRecordingsKeepTheirSoftPassagesAndSilentFilesHaveNoEdges() {
        val quiet = SoundEnvelope()
        // A recording around −30 dBFS whose soft ending is another 26 dB lower still counts as sound.
        repeat(40) { quiet.add(it.toLong(), (if (it < 20) .03 * .03 else .0015 * .0015) * 400, 400) }
        assertEquals(SoundEdges(0, 2_000), quiet.edges())
        val silent = SoundEnvelope()
        repeat(40) { silent.add(it.toLong(), 0.0, 400) }
        assertNull(silent.edges())
        assertNull(SoundEnvelope().edges())
    }

    /** What a decoder hears at the low sample [rate] that the fast reader gets out of an MP3, since profiles vary a little with it. */
    private fun decodedSound(file: java.io.File, durationMs: Long, rate: Int): SoundProfile? {
        val start = ((durationMs - SOUND_EXCERPT_MS) / 2).coerceAtLeast(0)
        // Decoding from the start and cutting afterwards, because FFmpeg starts with a moment of silence when it jumps into an MP3.
        val decoder = ProcessBuilder("ffmpeg", "-v", "error", "-i", file.path,
            "-af", "atrim=start=${start}ms:duration=${SOUND_EXCERPT_MS}ms", "-ac", "1", "-ar", rate.toString(), "-f", "f32le", "pipe:1").start()
        val pcm = java.nio.ByteBuffer.wrap(decoder.inputStream.readAllBytes()).order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        assertEquals(0, decoder.waitFor())
        return SoundListener(rate).apply { add(FloatArray(pcm.remaining()) { pcm.get() }) }.finish()
    }
}
