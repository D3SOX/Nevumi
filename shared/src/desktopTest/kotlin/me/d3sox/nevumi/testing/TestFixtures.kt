package me.d3sox.nevumi.testing

import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.downloads.OfflineMusic
import me.d3sox.nevumi.history.Scrobbling
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.navidrome.NavidromeChanges
import me.d3sox.nevumi.navidrome.NavidromeClient
import me.d3sox.nevumi.navidrome.ServerCredentials
import me.d3sox.nevumi.security.CredentialVault
import me.d3sox.nevumi.storage.openMusicStore
import me.d3sox.nevumi.youtube.YouTubeAudio
import me.d3sox.nevumi.youtube.YouTubeBrowsePage
import me.d3sox.nevumi.youtube.YouTubeCollection
import me.d3sox.nevumi.youtube.YouTubeCollectionKind
import me.d3sox.nevumi.youtube.YouTubeContinuation
import me.d3sox.nevumi.youtube.YouTubeLink
import me.d3sox.nevumi.youtube.YouTubePage
import me.d3sox.nevumi.youtube.YouTubeSearchKind
import me.d3sox.nevumi.youtube.YouTubeSource
import java.awt.Color
import java.awt.GradientPaint
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem

/** Startup shows the saved library, recovers files, loads the queue and reads the library again, which can take long on a busy CI runner. */
internal suspend fun MusicController.awaitStartup() { withTimeout(15_000) { state.first { it.started && !it.loading } } }

/** The folder, database and library of one test. What a test marks with [closing] closes before them, the newest first. */
internal open class TestLibrary : AutoCloseable {
    val directory: Path = Files.createTempDirectory("nevumi-test")
    var store = openMusicStore(directory.resolve("library.db").toString())
        private set
    var library = MusicLibrary(store)
        private set
    private val closers = ArrayDeque<suspend () -> Unit>()

    /** Opens the database again, as a restart of the app does. */
    fun reopen() {
        store.close()
        store = openMusicStore(directory.resolve("library.db").toString())
        library = MusicLibrary(store)
    }

    fun <T : AutoCloseable> T.closing() = also { closers.addFirst { close() } }
    fun MusicController.closing() = also { closers.addFirst { closeAndJoin() } }
    fun OfflineMusic.closing() = also { closers.addFirst { closeAndJoin() } }
    fun NavidromeChanges.closing() = also { closers.addFirst { closeAndJoin() } }
    fun Scrobbling.closing() = also { closers.addFirst { closeAndJoin() } }

    override fun close() {
        try { runBlocking { closers.forEach { it() } } }
        finally { store.close(); directory.toFile().deleteRecursively() }
    }
}

internal class SuspendingTestLibrary(scope: CoroutineScope) : TestLibrary(), CoroutineScope by scope

internal fun withLibrary(test: suspend SuspendingTestLibrary.() -> Unit) = runBlocking { SuspendingTestLibrary(this).use { it.test() } }

/** [withLibrary] for tests that show UI, which must not run inside a coroutine. */
internal fun withUiLibrary(test: TestLibrary.() -> Unit) = TestLibrary().use(test)

internal class MemoryVault(vararg entries: Pair<String, String>) : CredentialVault {
    val secrets = ConcurrentHashMap(entries.toMap())
    override suspend fun save(key: String, secret: String) { secrets[key] = secret }
    override suspend fun read(key: String): String? = secrets[key]
    override suspend fun delete(key: String) { secrets.remove(key) }
}

internal val testRoot: Path = Path.of(System.getProperty("nevumi.testRoot"))
/** The songs that the servers of scripts/ci-tests.sh offer. The Gradle task testMusic copies them for runs without servers. */
internal val fixtureMusic: Path = testRoot.resolve(".test-environment/music")
internal val fixtureAlbum: Path = fixtureMusic.resolve("Fixture Artist/Fixture Album")
internal val northernLight: Path = fixtureAlbum.resolve("01 Northern Light.flac")
internal val testAssets: Path = testRoot.resolve("androidApp/src/androidTest/assets")

/** Classes that use these need the server of scripts/test-navidrome.py, so shared/build.gradle.kts skips them on Windows and macOS. */
internal const val FIXTURE_NAVIDROME_URL = "http://127.0.0.1:14533"
/** The server whose songs tests change through SFTP. */
internal const val FIXTURE_SFTP_NAVIDROME_URL = "http://127.0.0.1:14536"
internal val fixtureCredentials = ServerCredentials("fixture", "fixture-password")
internal fun fixtureNavidrome(http: HttpClient, url: String = FIXTURE_NAVIDROME_URL) = NavidromeClient(http, url, fixtureCredentials)

/** Writes 16-bit audio. [sample] returns -1.0 to 1.0 and counts the values of all [channels] in turn. */
internal fun writeWav(file: Path, frames: Int, rate: Int = 8_000, channels: Int = 1, sample: (Int) -> Double = { 0.0 }): Path {
    val pcm = ByteBuffer.allocate(frames * channels * 2)
    repeat(frames * channels) { pcm.putShort((sample(it) * Short.MAX_VALUE).toInt().toShort()) }
    AudioInputStream(ByteArrayInputStream(pcm.array()), AudioFormat(rate.toFloat(), 16, channels, true, true), frames.toLong())
        .use { AudioSystem.write(it, AudioFileFormat.Type.WAVE, file.toFile()) }
    return file
}

/** A square cover that fades from the top left to the bottom right, or has one exact colour. */
internal fun coverPng(from: Int = 0, to: Int = from, size: Int = 32): ByteArray {
    val image = BufferedImage(size, size, BufferedImage.TYPE_INT_RGB)
    image.createGraphics().apply {
        paint = GradientPaint(0f, 0f, Color(from), size.toFloat(), size.toFloat(), Color(to)); fillRect(0, 0, size, size); dispose()
    }
    return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
}

/** A YouTube that finds nothing; tests answer only what they are about. */
internal open class EmptyYouTube : YouTubeSource {
    override suspend fun search(query: String, kind: YouTubeSearchKind, continuation: YouTubeContinuation?) = YouTubePage(emptyList(), null)
    override suspend fun browse(link: YouTubeLink) = YouTubeBrowsePage("")
    override suspend fun page(videoId: String, kind: YouTubeCollectionKind): YouTubeCollection? = null
    override suspend fun browseMore(continuation: YouTubeContinuation) = YouTubePage(emptyList(), null)
    override suspend fun audio(videoId: String, fresh: Boolean) = YouTubeAudio("https://media.test/$videoId", "audio/mp4", 1)
    override fun playbackLocation(videoId: String) = "http://127.0.0.1:9/$videoId"
    override suspend fun artwork(url: String) = ByteArray(0)
}
