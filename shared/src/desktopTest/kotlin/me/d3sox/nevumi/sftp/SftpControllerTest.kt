package me.d3sox.nevumi.sftp

import me.d3sox.nevumi.testing.*
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.LocalFiles
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.navidrome.NavidromeConnection
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.security.CredentialVault
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.storage.openMusicStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class SftpControllerTest {
    @Test
    fun aLockedCredentialStoreDoesNotPreventRestoringLocalPlaybackOrSavedServerSettings() = withLibrary {
        val http = HttpClient(OkHttp).closing()
        val secrets = mutableMapOf<String, String>()
        var locked = false
        val vault = object : CredentialVault {
            override suspend fun save(key: String, secret: String) { secrets[key] = secret }
            override suspend fun read(key: String): String? {
                check(!locked) { "Fixture credential store locked" }
                return secrets[key]
            }
            override suspend fun delete(key: String) { secrets.remove(key) }
        }
        var controller: MusicController? = null
        try {
            val original = Files.copy(testAssets.resolve("fixture.flac"), directory.resolve("local.flac"))
            val local = LocalFiles(library).scan(original.toString()).single()
            val navidrome = NavidromeConnection(store, http, vault)
            navidrome.connect(FIXTURE_SFTP_NAVIDROME_URL, fixtureCredentials)
            val server = navidrome.profile()
            val files = SftpConnection(store, library, navidrome::client, vault, directory.resolve("server-edits").toString())
            files.connect(sftpProfile(), 1, sftpAuthentication())
            val configuration = files.configuration()
            val queue = PlaybackQueue(store)
            queue.replace(listOf(local.id))
            val preferences = MusicPreferences(store)
            preferences.update { it.copy(speed = 1.25, pitch = 0.9) }
            locked = true
            val player = MusicController(library, queue, MpvPlaybackEngine("null"), navidrome, preferences = preferences, serverFiles = files)
            controller = player
            withTimeout(5_000) { while (player.state.value.error == null) delay(20) }
            assertEquals(server, player.state.value.server)
            assertNotNull(player.state.value.sftp)
            assertEquals(configuration, player.state.value.sftp)
            assertEquals(1.25, player.state.value.preferences.speed)
            withTimeout(5_000) { while (player.state.value.playback.trackId != local.id) delay(20) }
            assertEquals(false, player.engine.status.value.playing)
        } finally {
            controller?.closeAndJoin()
            locked = false
        }
    }
    @Test
    fun changingUndoStorageLimitsAlsoExpiresServerFileBackups() = runBlocking {
        val music = sftpMusic
        val directory = Files.createTempDirectory("nevumi-sftp-backup-retention")
        val store = openMusicStore(directory.resolve("library.db").toString())
        val http = HttpClient(OkHttp)
        val vault = MemoryVault()
        var controller: MusicController? = null
        try {
            val library = MusicLibrary(store)
            val navidrome = NavidromeConnection(store, http, vault)
            navidrome.connect(FIXTURE_SFTP_NAVIDROME_URL, fixtureCredentials)
            val files = SftpConnection(store, library, navidrome::client, vault, directory.resolve("server-edits").toString())
            files.connect(sftpProfile(), 1, sftpAuthentication())
            val serverTrack = library.tracks().first { it.sources.any { source -> source.kind == me.d3sox.nevumi.library.SourceKind.SERVER } }
            val originalServerFile = music.resolve(serverTrack.sources.single().filePath!!)
            val originalBytes = Files.readAllBytes(originalServerFile)
            val edit = files.editTags(serverTrack.id, serverTrack.metadata.copy(title = "Undo retention test"))
            try {
                val preferences = MusicPreferences(store)
                val player = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), navidrome,
                    preferences = preferences, serverFiles = files)
                controller = player
                withTimeout(5_000) { while (player.state.value.fileEdits.isEmpty()) delay(20) }
                player.updatePreferences { it.copy(undoBackupBytes = 0) }.join()
                assertEquals(null, player.state.value.error)
                assertEquals(emptyList(), files.history())
                assertEquals(false, Files.exists(Path.of(edit.backupPath)))
            } finally {
                Files.write(originalServerFile, originalBytes)
                navidrome.client()!!.rescan()
            }
            Unit
        } finally {
            controller?.closeAndJoin()
            http.close(); store.close(); directory.toFile().deleteRecursively()
        }
    }
}
