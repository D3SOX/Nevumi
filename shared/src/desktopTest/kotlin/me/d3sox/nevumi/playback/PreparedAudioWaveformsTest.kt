package me.d3sox.nevumi.playback

import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.library.TrackSource
import me.d3sox.nevumi.storage.openMusicStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class PreparedAudioWaveformsTest {
    @Test fun preparingALibraryDecodesSeveralSongsAtOnceWithinItsLimit() = runBlocking {
        val directory = Files.createTempDirectory("waveform-parallel-preparation")
        val active = AtomicInteger()
        val maximum = AtomicInteger()
        val sources = (0 until 12).map { TrackSource("song:$it", SourceKind.LOCAL, "/song-$it.flac") to 240_000L }
        val reader = CachedAudioWaveforms(directory.toString()) { _, _, _ ->
            maximum.accumulateAndGet(active.incrementAndGet(), ::maxOf)
            try { Thread.sleep(80); AudioAnalysis(List(128) { .5f }) } finally { active.decrementAndGet() }
        }
        val prepared = PreparedAudioWaveforms(reader, idleDelayMs = 0, parallelism = 3)
        try {
            prepared.prepare(sources, allowed = false); prepared.prepareAll()
            withTimeout(5_000) { prepared.preparation.first { it.prepared == sources.size && !it.running } }
            assertTrue(maximum.get() in 2..3, "Simultaneous decoders: ${maximum.get()}")
        } finally { prepared.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun aSongWhoseRhythmCannotBeFoundStillGetsItsWaveform() = runBlocking {
        val directory = Files.createTempDirectory("waveform-without-rhythm")
        val source = TrackSource("song", SourceKind.LOCAL, "/song.flac")
        val reader = CachedAudioWaveforms(directory.toString()) { _, _, rhythm ->
            check(!rhythm) { "The analysis failed" }
            AudioAnalysis(List(128) { .5f })
        }
        val prepared = PreparedAudioWaveforms(reader, idleDelayMs = 20)
        try {
            prepared.prepare(listOf(source to 1_000L), allowed = true, rhythms = true)
            withTimeout(2_000) { while (prepared.cached(source) == null) delay(10) }
            assertEquals(128, prepared.load(source, 1_000).size)
        } finally { prepared.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun foregroundWaveformsPreemptASynchronousBackgroundDecoder() = runBlocking {
        val directory = Files.createTempDirectory("waveform-blocking-decoder")
        val started = CompletableDeferred<Unit>()
        val background = TrackSource("background", SourceKind.LOCAL, "/long-song.flac")
        val current = TrackSource("current", SourceKind.LOCAL, "/current.mp3")
        val reader = CachedAudioWaveforms(directory.toString()) { location, _, _ ->
            if (location == background.location) {
                started.complete(Unit)
                // Native codecs perform synchronous work, checking cancellation between buffers.
                repeat(30) { currentCoroutineContext().ensureActive(); Thread.sleep(20) }
            }
            AudioAnalysis(List(128) { .5f })
        }
        val prepared = PreparedAudioWaveforms(reader, idleDelayMs = 20)
        try {
            prepared.prepare(listOf(background to 600_000L), allowed = true)
            withTimeout(1_000) { started.await() }
            assertEquals(128, withTimeout(150) { prepared.load(current, 240_000) }.size)
        } finally { prepared.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun openingACachedTrackDoesNotInterruptPreparationOfAnotherSong() = runBlocking {
        val directory = Files.createTempDirectory("waveform-cache-priority")
        val current = TrackSource("cached", SourceKind.LOCAL, "/cached.wav")
        val next = TrackSource("next", SourceKind.LOCAL, "/next.wav")
        val started = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        var nextDecodes = 0
        val reader = CachedAudioWaveforms(directory.toString()) { location, _, _ ->
            if (location == next.location) {
                nextDecodes++; started.complete(Unit); delay(200); finished.complete(Unit)
            }
            AudioAnalysis(List(128) { .5f })
        }
        reader.load(current, 1_000)
        val prepared = PreparedAudioWaveforms(reader, idleDelayMs = 20)
        try {
            prepared.prepare(listOf(next to 1_000L), allowed = true)
            withTimeout(1_000) { started.await() }
            assertEquals(128, withTimeout(100) { prepared.load(current, 1_000) }.size)
            withTimeout(1_000) { finished.await() }
            assertEquals(1, nextDecodes, "Prepared songs must open immediately without discarding unrelated preparation")
        } finally { prepared.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun openingTheTrackBeingPreparedUsesThatDecodeInsteadOfRestartingIt() = runBlocking {
        val directory = Files.createTempDirectory("waveform-already-preparing")
        val source = TrackSource("current", SourceKind.LOCAL, "/current.wav")
        val started = CompletableDeferred<Unit>()
        var decodes = 0
        val reader = CachedAudioWaveforms(directory.toString()) { _, _, _ ->
            decodes++
            started.complete(Unit)
            delay(200)
            AudioAnalysis(List(128) { .5f })
        }
        val prepared = PreparedAudioWaveforms(reader, idleDelayMs = 20)
        try {
            prepared.prepare(listOf(source to 1_000L), allowed = true)
            withTimeout(1_000) { started.await() }
            assertEquals(128, withTimeout(500) { prepared.load(source, 1_000) }.size)
            assertEquals(1, decodes, "Opening Now Playing must not discard work on this same song")
        } finally { prepared.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun indexedAndDecodedDurationsReuseThePreparedWaveformButChangedFilesAreRegenerated() = runBlocking {
        val directory = Files.createTempDirectory("waveform-duration-cache")
        var decodes = 0
        val source = TrackSource("song", SourceKind.LOCAL, "/song.mp3", modifiedAt = 100L, indexedSize = 500L)
        try {
            val reader = CachedAudioWaveforms(directory.toString()) { _, _, _ -> decodes++; AudioAnalysis(List(128) { .5f }) }
            assertEquals(128, reader.load(source, 123_456).size)
            val reopened = CachedAudioWaveforms(directory.toString()) { _, _, _ -> decodes++; AudioAnalysis(List(128) { .5f }) }
            assertEquals(128, reopened.load(source, 123_457).size)
            assertEquals(1, decodes, "Playback duration rounding must not invalidate a prepared waveform")
            assertEquals(128, reopened.load(source.copy(modifiedAt = 200L), 123_457).size)
            assertEquals(2, decodes, "Actual file changes must invalidate the cache")
        } finally { directory.toFile().deleteRecursively() }
    }

    @Test fun foregroundWaveformsPreemptIdleWorkAndIdleWorkIsCachedForTheNextRequest() = runBlocking {
        val directory = Files.createTempDirectory("prepared-waveforms")
        val started = CompletableDeferred<Unit>()
        val interrupted = CompletableDeferred<Unit>()
        val backgroundFinished = CompletableDeferred<Unit>()
        var blockBackground = true
        val background = TrackSource("background", SourceKind.LOCAL, "/background.wav")
        val current = TrackSource("current", SourceKind.LOCAL, "/current.wav")
        val cache = CachedAudioWaveforms(directory.toString()) { source, _, _ ->
            if (source == background.location && blockBackground) {
                started.complete(Unit)
                try { awaitCancellation() } finally { interrupted.complete(Unit) }
            }
            if (source == background.location) backgroundFinished.complete(Unit)
            AudioAnalysis(List(128) { .5f })
        }
        val prepared = PreparedAudioWaveforms(cache, idleDelayMs = 20)
        try {
            prepared.prepare(listOf(background to 1_000L), allowed = false)
            delay(60)
            assertFalse(started.isCompleted, "Preparation must wait while playback/indexing is busy")
            prepared.prepare(listOf(background to 1_000L), allowed = true)
            withTimeout(1_000) { started.await() }
            assertEquals(List(128) { .5f }, withTimeout(500) { prepared.load(current, 1_000) })
            assertTrue(interrupted.isCompleted, "Opening Now Playing must interrupt unrelated decoding")
            blockBackground = false
            withTimeout(1_000) { backgroundFinished.await() }
            val reopened = CachedAudioWaveforms(directory.toString()) { _, _, _ -> error("Idle-prepared waveform must already be on disk") }
            withTimeout(500) { while (reopened.load(background, 1_000).isEmpty()) delay(10) }
            prepared.close()
            assertEquals(List(128) { .5f }, reopened.load(background, 1_000))
        } finally { prepared.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun aRhythmFoundLaterReachesEveryReaderAndKeepsTheWaveform() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-rhythms")
        try {
            val source = TrackSource("local:song", SourceKind.LOCAL, "song.flac")
            val requests = mutableListOf<Boolean>()
            val rhythm = SongRhythm(MusicalKey(9, minor = true), BeatGrid(500.0, 0.0, 120_000.0))
            fun reader() = CachedAudioWaveforms(directory.toString()) { _, _, withRhythm ->
                requests += withRhythm
                AudioAnalysis(List(128) { .5f }, rhythm = rhythm.takeIf { withRhythm })
            }
            // The waveform view and the queue read the same files as the player, each with its own memory.
            val view = reader()
            val player = reader()
            assertEquals(128, view.load(source, 120_000).size)
            assertNull(view.rhythm(source), "Looking for a rhythm must not decode the song")
            assertEquals(rhythm, player.rhythm(source, 120_000))
            assertEquals(rhythm, view.rhythm(source))
            assertEquals(128, player.cached(source)?.size)
            assertEquals(rhythm, reader().rhythm(source, 120_000))
            assertEquals(listOf(false, true), requests, "The song was decoded more often than needed")
            // An older version may have missed parts of the rhythm that the current one finds.
            val saved = Files.list(directory).use { files -> files.toList().single() }
            Files.writeString(saved, Files.readString(saved).replace(Regex(",\"rhythmVersion\":\\d+"), "").also { assertTrue("beats" in it) })
            assertNull(reader().rhythm(source))
            assertEquals(128, reader().cached(source)?.size, "The waveform is still good")
        } finally { directory.toFile().deleteRecursively() }
    }

    @Test fun analyzingSongsForANewFeatureKeepsTheirWaveformsPrepared() = runBlocking {
        val directory = Files.createTempDirectory("waveform-analysis")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val sources = List(3) { TrackSource("song$it", SourceKind.LOCAL, "/song$it.flac") }
        val files = CachedAudioWaveforms(directory.resolve("waveforms").toString()) { _, _, rhythm ->
            AudioAnalysis(List(128) { .5f }, rhythm = SongRhythm(MusicalKey(9, minor = true), BeatGrid(500.0, 0.0, 120_000.0)).takeIf { rhythm })
        }
        // The first two songs were prepared before their sound mattered.
        sources.take(2).forEach { files.load(it, 120_000) }
        val listen = CompletableDeferred<Unit>()
        val reader = object : AudioWaveforms by files {
            override suspend fun sound(source: TrackSource, durationMs: Long): SoundProfile? { listen.await(); return null }
        }
        val prepared = PreparedAudioWaveforms(reader, idleDelayMs = 0, parallelism = 1, sounds = SongSounds(store, reader))
        try {
            val songs = sources.map { it to 120_000L }
            prepared.prepare(songs, allowed = false)
            val before = withTimeout(5_000) { prepared.preparation.first { it.total == 3 } }
            assertEquals(2 to 0, before.prepared to before.analyzed)
            prepared.prepare(songs, allowed = true)
            val analyzing = withTimeout(5_000) { prepared.preparation.first { it.analyzing } }
            assertEquals(3 to 0, analyzing.prepared to analyzing.analyzed)
            listen.complete(Unit)
            withTimeout(5_000) { prepared.preparation.first { it.analyzed == 3 && !it.running } }
            // Turning on Automix needs the beat of every song, but no new waveform.
            prepared.prepare(songs, allowed = false, rhythms = true)
            assertEquals(3, withTimeout(5_000) { prepared.preparation.first { it.analyzed == 0 } }.prepared)
            prepared.prepare(songs, allowed = true, rhythms = true)
            withTimeout(5_000) { prepared.preparation.first { it.analyzed == 3 && !it.running } }
            sources.forEach { assertNotNull(files.rhythm(it)) }
        } finally { prepared.close(); store.close(); directory.toFile().deleteRecursively() }
    }

    @Test fun songsAddedByDownloadsArePreparedWithoutRestartingALongSong() = runBlocking {
        val long = TrackSource("long", SourceKind.LOCAL, "/two-hour-mix.m4a")
        val finish = CompletableDeferred<Unit>()
        var longDecodes = 0
        val prepared = PreparedAudioWaveforms(object : AudioWaveforms {
            override suspend fun load(source: TrackSource, durationMs: Long): List<Float> {
                if (source == long) { longDecodes++; finish.await() }
                return List(128) { .5f }
            }
            override suspend fun cached(source: TrackSource) = if (source.id.startsWith("cached")) List(128) { .5f } else null
        }, idleDelayMs = 0, parallelism = 2)
        try {
            var songs = listOf(long to 7_200_000L)
            prepared.prepare(songs, allowed = false)
            prepared.prepareAll()
            withTimeout(5_000) { while (longDecodes == 0) delay(5) }
            for (index in 1..5) {
                songs = songs + (TrackSource("download$index", SourceKind.DOWNLOAD, "/download$index.mp3") to 1_000L)
                // Automatic preparation is only allowed in the moments between two downloads.
                prepared.prepare(songs, allowed = index % 2 == 0)
                withTimeout(5_000) { prepared.preparation.first { it.total == index + 1 && it.prepared == index } }
            }
            // A song that was prepared before counts right away, although no worker has anything to do for it.
            prepared.prepare(songs + (TrackSource("cached", SourceKind.LOCAL, "/cached.mp3") to 1_000L), allowed = true)
            withTimeout(5_000) { prepared.preparation.first { it.total == 7 && it.prepared == 6 && it.running } }
            finish.complete(Unit)
            withTimeout(5_000) { prepared.preparation.first { it.prepared == 7 && it.analyzed == 7 && !it.running } }
            assertEquals(1, longDecodes, "Each finished download started the long song over")
        } finally { prepared.close() }
    }

    @Test fun aSongAddedDuringALongAnalysisGetsItsWaveformRightAway() = runBlocking {
        val long = TrackSource("long", SourceKind.LOCAL, "/two-hour-mix.m4a")
        val added = TrackSource("added", SourceKind.DOWNLOAD, "/added.mp3")
        val analyze = CompletableDeferred<Unit>()
        val decode = CompletableDeferred<Unit>()
        val analyses = mutableListOf<String>()
        val prepared = PreparedAudioWaveforms(object : AudioWaveforms {
            override suspend fun load(source: TrackSource, durationMs: Long): List<Float> {
                if (source == added) decode.await()
                return List(128) { .5f }
            }
            override suspend fun rhythm(source: TrackSource, durationMs: Long?): SongRhythm? {
                if (durationMs == null) return null
                synchronized(analyses) { analyses += source.id }
                if (source == long) analyze.await()
                return SongRhythm(MusicalKey(9, minor = true), BeatGrid(500.0, 0.0, 120_000.0))
            }
        }, idleDelayMs = 0, parallelism = 2)
        try {
            prepared.prepare(listOf(long to 7_200_000L), allowed = true, rhythms = true)
            withTimeout(5_000) { prepared.preparation.first { it.analyzing } }
            prepared.prepare(listOf(long, added).map { it to 1_000L }, allowed = true, rhythms = true)
            withTimeout(5_000) { prepared.preparation.first { it.total == 2 && it.prepared == 1 && it.running && !it.analyzing } }
            decode.complete(Unit)
            withTimeout(5_000) { prepared.preparation.first { it.prepared == 2 && it.analyzed == 1 && it.analyzing } }
            analyze.complete(Unit)
            withTimeout(5_000) { prepared.preparation.first { it.analyzed == 2 && !it.running } }
            assertEquals(listOf("long", "added"), analyses, "The new song must not start the long analysis over")
        } finally { prepared.close() }
    }

    @Test fun aSongWhoseDiskCheckOverlapsItsDecodeIsStillCounted() = runBlocking {
        val long = TrackSource("long", SourceKind.LOCAL, "/two-hour-mix.m4a")
        val added = TrackSource("added", SourceKind.DOWNLOAD, "/added.mp3")
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val checked = CompletableDeferred<Unit>()
        val decoded = CompletableDeferred<Unit>()
        val checks = AtomicInteger()
        val prepared = PreparedAudioWaveforms(object : AudioWaveforms {
            override suspend fun load(source: TrackSource, durationMs: Long): List<Float> {
                if (source == long) { started.complete(Unit); finish.await() }
                if (source == added) decoded.await()
                return List(128) { .5f }
            }
            // Only the first look at the added song is slow, and it ends once the waveform is saved.
            override suspend fun cached(source: TrackSource): List<Float>? {
                if (source != added || checks.getAndIncrement() > 0) return null
                checked.await()
                return List(128) { .5f }
            }
        }, idleDelayMs = 0, parallelism = 3)
        try {
            val songs = listOf(long, added, TrackSource("last", SourceKind.DOWNLOAD, "/last.mp3")).map { it to 1_000L }
            prepared.prepare(songs.take(1), allowed = true)
            withTimeout(5_000) { started.await() }
            for (count in 2..3) {
                prepared.prepare(songs.take(count), allowed = true)
                // Another worker must not go ahead with the list during the slow look.
                assertNull(withTimeoutOrNull(200) { prepared.preparation.first { it.total == count } })
            }
            checked.complete(Unit)
            delay(50)
            decoded.complete(Unit); finish.complete(Unit)
            withTimeout(5_000) { prepared.preparation.first { it.prepared == 3 && it.analyzed == 3 && !it.running } }
            assertEquals(1, checks.get(), "Every worker checked the disk for the same song")
        } finally { prepared.close() }
    }

    @Test fun aSongThatFailedOnceIsTriedAgain() = runBlocking {
        val source = TrackSource("song", SourceKind.LOCAL, "/song.flac")
        var waveforms = 0
        var rhythms = 0
        val prepared = PreparedAudioWaveforms(object : AudioWaveforms {
            override suspend fun load(source: TrackSource, durationMs: Long) = if (waveforms++ == 0) emptyList() else List(128) { .5f }
            override suspend fun rhythm(source: TrackSource, durationMs: Long?): SongRhythm? {
                if (durationMs == null) return null
                rhythms++
                check(rhythms != 2) { "The storage was full" }
                return SongRhythm(MusicalKey(9, minor = true), BeatGrid(500.0, 0.0, 120_000.0)).takeIf { rhythms > 2 }
            }
        }, idleDelayMs = 0, parallelism = 1)
        suspend fun until(done: (WaveformPreparation) -> Boolean) = withTimeout(5_000) { prepared.preparation.first { !it.running && done(it) } }
        try {
            prepared.prepare(listOf(source to 1_000L), allowed = true)
            until { it.failed == 1 }
            // Automix needs the song's beat, which takes a waveform.
            prepared.prepare(listOf(source to 1_000L), allowed = true, rhythms = true)
            until { it.prepared == 1 && it.failed == 0 && it.analyzed == 1 }
            assertEquals(1, rhythms)
            // Both an analysis without a result and one that throws are tried again.
            for (attempts in 2..3) {
                prepared.prepareAll()
                withTimeout(5_000) { while (rhythms < attempts) delay(10) }
                until { it.analyzed == 1 }
            }
            // Only the next request can reach the new song, and it leaves the finished one before it alone.
            prepared.prepare(listOf(source, source.copy(id = "new")).map { it to 1_000L }, allowed = false, rhythms = true)
            prepared.prepareAll()
            until { it.analyzed == 2 }
            assertEquals(4, rhythms, "The finished analysis was repeated")
            assertEquals(3, waveforms, "The finished waveform was prepared again")
        } finally { prepared.close() }
    }
}
