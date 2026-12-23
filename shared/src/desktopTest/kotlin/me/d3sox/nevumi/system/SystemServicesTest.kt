package me.d3sox.nevumi.system

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.d3sox.nevumi.library.FileSystemEditAccess
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.library.LocalFiles
import me.d3sox.nevumi.library.WatchingLocalFiles
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.playback.PlayableTrack
import me.d3sox.nevumi.security.desktopCredentialVault
import me.d3sox.nevumi.storage.openMusicStore
import org.junit.Assume.assumeTrue
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/** Windows and macOS services. Linux reaches its own over D-Bus, which other tests cover. */
class SystemServicesTest {
    @BeforeTest fun requireNativeServices() = assumeTrue(DesktopSystem.current != DesktopSystem.LINUX)

    @Test fun credentialsSurviveANewVaultAndCanBeDeleted() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-vault").toFile()
        val key = "nevumi-tests:${Uuid.random()}"
        // As long as the key and certificate that paired devices store.
        val secret = "pässword \"quoted\" \\ " + "x".repeat(1_500)
        try {
            assertNull(desktopCredentialVault(directory).read(key))
            desktopCredentialVault(directory).save(key, "first")
            desktopCredentialVault(directory).save(key, secret)
            assertEquals(secret, desktopCredentialVault(directory).read(key))
            val plain = secret.toByteArray().toString(Charsets.ISO_8859_1)
            assertTrue(directory.walkTopDown().filter { it.isFile }.none { plain in it.readText(Charsets.ISO_8859_1) })
        } finally {
            desktopCredentialVault(directory).delete(key)
            assertNull(desktopCredentialVault(directory).read(key))
            directory.deleteRecursively()
        }
    }

    @Test fun mediaControlsAcceptSongsWithAndWithoutArtworkAndReopen() {
        repeat(2) {
            SystemNative.openMediaControls { _, _ -> }
            val artwork = Path.of(System.getProperty("nevumi.testRoot"), "packaging", "nevumi.png").toString()
            for (path in listOf(artwork, null)) SystemNative.updateMediaControls(NativeMedia("ROSALÍA", "Künstler", "Album 音楽", path, 180_000, 1_000, 1.0,
                SystemNative.PLAYING, canGoPrevious = true, canGoNext = false))
            SystemNative.updateMediaControls(null)
            SystemNative.closeMediaControls()
        }
    }

    @Test fun theSystemReportsItsNetworkAndAccentColor() {
        assertTrue(SystemNative.network() in 0..3)
        assertTrue(SystemNative.accentColor() in 0..0xFFFFFF)
        if (DesktopSystem.current == DesktopSystem.MACOS) SystemNative.screenReader()
    }

    @Test fun thePlayingSongsFileCanBeReplacedRenamedAndDeleted() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-open-file")
        try {
            // Long enough that mpv has not read all of it.
            val song = directory.resolve("夜 ROSALÍA #1.wav").toFile()
            val format = AudioFormat(48_000f, 16, 2, true, false)
            AudioInputStream(ByteArrayInputStream(ByteArray(60 * 48_000 * 4)), format, 60L * 48_000).use { AudioSystem.write(it, AudioFileFormat.Type.WAVE, song) }
            MpvPlaybackEngine("null").use { engine ->
                engine.load(PlayableTrack("song", song.path))
                withTimeout(10_000) { engine.status.first { it.playing && it.positionMs > 200 } }
                val staged = directory.resolve("staged").toFile().apply { writeText("edited") }
                FileSystemEditAccess.replace(song.path, staged)
                assertEquals("edited", song.readText())
                assertEquals(listOf(song.name), directory.toFile().list()?.toList())
                FileSystemEditAccess.rename(song.path, "renamed.wav")
                FileSystemEditAccess.delete(directory.resolve("renamed.wav").toString())
                assertEquals(emptyList(), directory.toFile().list()?.toList())
                assertTrue(engine.status.value.playing, "Playback must go on")
            }
        } finally { directory.toFile().deleteRecursively() }
    }

    @Test fun musicAddedMovedAndDeletedInNestedFoldersIsNoticed() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-watch").toRealPath()
        val store = openMusicStore(directory.resolve("library.db").toString())
        try {
            val music = Files.createDirectories(directory.resolve("music/Artist/Album"))
            val root = directory.resolve("music")
            val fixture = Path.of(System.getProperty("nevumi.testRoot"), "androidApp", "src", "androidTest", "assets", "fixture.flac")
            Files.copy(fixture, music.resolve("first.flac"))
            val library = MusicLibrary(store)
            LocalFiles(library).scan(root.toString(), force = false) { }
            val watching = WatchingLocalFiles(library)
            val changes = CopyOnWriteArrayList<String>()
            suspend fun expectChange(folder: Path, change: () -> Unit) {
                changes.clear()
                change()
                withTimeout(15_000) { while (changes.none { Path.of(it) == folder }) kotlinx.coroutines.delay(50) }
            }
            val collector = launch { watching.changes.collect { changes += it } }
            // The watch starts with the collector; the first change that is noticed proves that it runs.
            withTimeout(20_000) { while (changes.isEmpty()) { Files.copy(fixture, music.resolve("${Uuid.random()}.flac")); kotlinx.coroutines.delay(500) } }
            kotlinx.coroutines.delay(1_500)
            expectChange(music) { Files.copy(fixture, music.resolve("ROSALÍA.flac")) }
            expectChange(root) { Files.createDirectory(root.resolve("New artist")) }
            expectChange(music) { Files.delete(music.resolve("first.flac")) }
            LocalFiles(library).scan(root.toString(), force = false) { }
            // Windows refuses this while something watches the folders inside.
            expectChange(root) { Files.move(root.resolve("Artist"), directory.resolve("Moved")) }
            expectChange(root) { root.toFile().deleteRecursively() }
            // The folder is watched again when it returns, such as from a backup or a drive that was plugged in again.
            expectChange(root) { Files.createDirectory(root); Files.copy(fixture, root.resolve("returned.flac")) }
            collector.cancel()
        } finally { store.close(); directory.toFile().deleteRecursively() }
    }
}
