package me.d3sox.nevumi.playback

import kotlinx.coroutines.runBlocking
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.library.TrackSource
import me.d3sox.nevumi.storage.openMusicStore
import java.nio.file.Files
import kotlin.test.*

class SongSoundsTest {
    @Test fun theSoundOfAReplacedFileIsNoLongerFoundAndHeardAgain() = runBlocking<Unit> {
        val directory = Files.createTempDirectory("song-sounds")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val profile = SoundListener(16_000).apply { add(FloatArray(16_000 * 30)) }.finish()
        val sounds = SongSounds(store, object : AudioWaveforms {
            override suspend fun load(source: TrackSource, durationMs: Long) = emptyList<Float>()
            override suspend fun sound(source: TrackSource, durationMs: Long) = profile
        })
        try {
            val file = TrackSource("download:song", SourceKind.DOWNLOAD, "/song", indexedSize = 3)
            val replaced = file.copy(indexedSize = 8)
            sounds.prepare(file, 180_000)
            assertNotNull(sounds.profiles()[file.heardAs])
            assertNull(sounds.profiles()[replaced.heardAs])
            assertFalse(sounds.prepared(replaced))
            sounds.prepare(replaced, 180_000)
            assertNotNull(sounds.profiles()[replaced.heardAs])
        } finally { store.close(); directory.toFile().deleteRecursively() }
    }
}
