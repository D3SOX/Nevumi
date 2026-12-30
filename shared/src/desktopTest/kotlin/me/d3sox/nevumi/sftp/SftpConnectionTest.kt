package me.d3sox.nevumi.sftp

import me.d3sox.nevumi.testing.*
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.library.LocalFiles
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.playlists.Playlists
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import me.d3sox.nevumi.navidrome.NavidromeClient
import me.d3sox.nevumi.navidrome.ServerCredentials
import me.d3sox.nevumi.navidrome.NavidromeChanges
import me.d3sox.nevumi.security.CredentialVault
import me.d3sox.nevumi.storage.openMusicStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import me.d3sox.nevumi.navidrome.NavidromeRequestException
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

class SftpConnectionTest {
    @Test
    fun retryingAnUploadRejectsADamagedStagedCopyWithoutPublishingIt() = withLibrary {
        val music = sftpMusic
        val album = music.resolve("Fixture Artist/Fixture Album")
        val permissions = Files.getPosixFilePermissions(album)
        val relative = "Fixture Artist/Fixture Album/upload-damaged.flac"
        val destination = music.resolve(relative)
        val http = HttpClient(OkHttp).closing()
        val client = fixtureNavidrome(http, FIXTURE_SFTP_NAVIDROME_URL)
        val vault = MemoryVault()
        try {
            val local = Files.copy(testAssets.resolve("fixture.flac"), directory.resolve("local.flac"))
            val track = LocalFiles(library).scan(local.toString()).single()
            val connection = SftpConnection(store, library, { client }, vault, directory.resolve("backups").toString())
            connection.connect(sftpProfile(), 1, sftpAuthentication())
            Files.setPosixFilePermissions(album, permissions - java.nio.file.attribute.PosixFilePermission.OWNER_WRITE)
            assertFailsWith<SftpFailure> { connection.upload(track.id, relative) }
            Files.setPosixFilePermissions(album, permissions)
            val pending = connection.pendingUploads().single()
            Files.write(Path.of(pending.stagedPath), byteArrayOf(1, 2, 3, 4))
            val failure = assertFailsWith<IllegalStateException> { connection.upload(track.id, relative) }
            assertEquals("The staged upload is unavailable or damaged. Discard it and upload the song again.", failure.message)
            assertFalse(Files.exists(destination))
            assertEquals(listOf(pending), connection.pendingUploads())
        } finally {
            Files.setPosixFilePermissions(album, permissions)
            Files.deleteIfExists(destination)
            client.rescan()
        }
    }

    @Test
    fun retryingAnInterruptedTransferReclaimsOnlyItsOwnPartialServerFile() = withLibrary {
        val music = sftpMusic
        val album = music.resolve("Fixture Artist/Fixture Album")
        val permissions = Files.getPosixFilePermissions(album)
        val relative = "Fixture Artist/Fixture Album/upload-partial.flac"
        val destination = music.resolve(relative)
        val http = HttpClient(OkHttp).closing()
        val client = fixtureNavidrome(http, FIXTURE_SFTP_NAVIDROME_URL)
        val vault = MemoryVault()
        var partial: Path? = null
        val unrelated = album.resolve(".nevumi-00000000-0000-0000-0000-000000000001.part")
        try {
            val local = Files.copy(testAssets.resolve("fixture.flac"), directory.resolve("local.flac"))
            val track = LocalFiles(library).scan(local.toString()).single()
            val connection = SftpConnection(store, library, { client }, vault, directory.resolve("backups").toString())
            connection.connect(sftpProfile(), 1, sftpAuthentication())
            Files.setPosixFilePermissions(album, permissions - java.nio.file.attribute.PosixFilePermission.OWNER_WRITE)
            assertFailsWith<SftpFailure> { connection.upload(track.id, relative) }
            Files.setPosixFilePermissions(album, permissions)
            val pending = connection.pendingUploads().single()
            partial = album.resolve(".nevumi-${pending.id}.part")
            Files.write(partial, byteArrayOf(1, 2, 3, 4))
            Files.write(unrelated, byteArrayOf(9, 8, 7))
            val result = connection.upload(track.id, relative)
            assertEquals(track.id, result.id)
            assertEquals(-1L, Files.mismatch(local, destination))
            assertFalse(Files.exists(partial))
            kotlin.test.assertContentEquals(byteArrayOf(9, 8, 7), Files.readAllBytes(unrelated))
            assertTrue(connection.pendingUploads().isEmpty())
        } finally {
            Files.setPosixFilePermissions(album, permissions)
            Files.deleteIfExists(destination)
            partial?.let { Files.deleteIfExists(it) }
            Files.deleteIfExists(unrelated)
            client.rescan()
        }
    }

    @Test
    fun anUnfinishedUploadCanBeDiscardedAfterDisconnectWithoutDeletingThePublishedMusicFile() = withLibrary {
        val music = sftpMusic
        val relative = "Fixture Artist/Fixture Album/upload-discard.flac"
        val destination = music.resolve(relative)
        var failScan = false
        val http = scanFailingHttp { failScan }.closing()
        val client = fixtureNavidrome(http, FIXTURE_SFTP_NAVIDROME_URL)
        val vault = MemoryVault()
        try {
            val original = Files.copy(testAssets.resolve("fixture.flac"), directory.resolve("local.flac"))
            val track = LocalFiles(library).scan(original.toString()).single()
            val connection = SftpConnection(store, library, { client }, vault, directory.resolve("backups").toString())
            connection.connect(sftpProfile(), 1, sftpAuthentication())
            failScan = true
            assertFailsWith<NavidromeRequestException> { connection.upload(track.id, relative) }
            val pending = connection.pendingUploads().single()
            connection.disconnect()
            connection.discardUpload(pending.id)
            assertTrue(connection.pendingUploads().isEmpty())
            assertEquals(false, Files.exists(Path.of(pending.stagedPath)))
            assertEquals(-1L, Files.mismatch(original, destination))
        } finally {
            failScan = false
            Files.deleteIfExists(destination)
            client.rescan()
        }
    }

    @Test
    fun anUploadStaysOutOfAnSftpDirectoryConnectedAfterItWasStarted() = withLibrary {
        val first = SftpConfiguration("server", 1, "Music", SftpProfile("first.example.test", 22, "listener", "/music", "SHA256:first"))
        val second = first.copy(connection = first.connection.copy(host = "second.example.test"))
        store.put("sftp:profile:${second.id}", "sftp-profiles", second)
        store.put("sftp:current", "sftp-settings", second.id)
        val connection = SftpConnection(store, library, { null }, MemoryVault(), directory.resolve("backups").toString())
        val failure = assertFailsWith<IllegalStateException> { connection.upload("song", "song.mp3", first.id) }
        assertEquals("Reconnect to the original SFTP directory before retrying this upload", failure.message)
    }

    @Test
    fun anEmptyNavidromeMusicLibraryIsAvailableForSftpSetup() = withLibrary {
        val http = HttpClient(MockEngine { request ->
            val body = when {
                request.url.encodedPath.endsWith("/auth/login") -> """{"token":"fixture-session"}"""
                request.url.encodedPath.endsWith("/api/song") -> "[]"
                else -> """{"subsonic-response":{"status":"ok","musicFolders":{"musicFolder":[{"id":1,"name":"Empty music library"}]}}}"""
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }).closing()
        val vault = object : CredentialVault {
            override suspend fun save(key: String, secret: String) = Unit
            override suspend fun read(key: String): String? = null
            override suspend fun delete(key: String) = Unit
        }
        val client = NavidromeClient(http, "https://music.example.test", ServerCredentials("fixture", "fixture-password"))
        val connection = SftpConnection(store, library, { client }, vault, directory.resolve("backups").toString())
        assertEquals(listOf(ServerMusicDirectory(1, "Empty music library")), connection.libraries())
    }

    @Test
    fun aPendingUploadFollowsTheChosenCanonicalSongWhenCopiesAreLinked() = withLibrary {
        val music = sftpMusic
        val relative = "Fixture Artist/Fixture Album/upload-linked-retry.flac"
        val uploaded = music.resolve(relative)
        var failScan = false
        val http = scanFailingHttp { failScan }.closing()
        val client = fixtureNavidrome(http, FIXTURE_SFTP_NAVIDROME_URL)
        val vault = MemoryVault()
        try {
            val local = Files.createDirectory(directory.resolve("local"))
            val original = Files.copy(testAssets.resolve("fixture.flac"), local.resolve("upload.flac"))
            val audio = AudioFileIO.read(original.toFile())
            audio.tag.deleteField(FieldKey.MUSICBRAINZ_TRACK_ID)
            audio.tag.deleteField(FieldKey.MUSICBRAINZ_RELEASEID)
            audio.tag.setField(FieldKey.TITLE, "Restarted upload")
            audio.commit()
            val track = LocalFiles(library).scan(local.toString()).single()
            val connection = SftpConnection(store, library, { client }, vault, directory.resolve("backups").toString())
            connection.connect(sftpProfile(), 1, sftpAuthentication())
            failScan = true
            assertFailsWith<NavidromeRequestException> { connection.upload(track.id, relative) }
            val pending = connection.pendingUploads().single()
            assertEquals(track.id, pending.trackId)
            assertEquals(relative, pending.relativePath)
            assertEquals(-1L, Files.mismatch(original, uploaded))
            val survivor = LocalFiles(library).scan(Files.copy(testAssets.resolve("fixture.flac"),
                directory.resolve("survivor.flac")).toString()).single()
            library.linkTracks(survivor.id, track.id)
            val remapped = connection.pendingUploads().single()
            assertEquals(survivor.id, remapped.trackId)
            Files.delete(original)
            reopen()
            failScan = false
            val recovered = SftpConnection(store, library, { client }, vault, directory.resolve("backups").toString())
            assertEquals(listOf(remapped), recovered.pendingUploads())
            val result = recovered.upload(remapped.trackId, remapped.relativePath)
            assertEquals(survivor.id, result.id)
            assertEquals(relative, result.sources.single { it.kind == SourceKind.SERVER }.filePath)
            assertEquals(4, library.tracks().size)
            assertEquals(1, client.musicFiles().count { it.path == relative })
            assertTrue(recovered.pendingUploads().isEmpty())
        } finally {
            failScan = false
            Files.deleteIfExists(uploaded)
            client.rescan()
        }
    }

    @Test
    fun uploadingALocalSongWithoutMusicBrainzIdsKeepsItsFavoriteQueuePlaylistAndCanonicalIdentity() = withLibrary {
        val music = sftpMusic
        val relative = "Fixture Artist/Fixture Album/uploaded-local.mp3"
        val uploaded = music.resolve(relative)
        val http = HttpClient(OkHttp).closing()
        val client = fixtureNavidrome(http, FIXTURE_SFTP_NAVIDROME_URL)
        val vault = MemoryVault()
        try {
            val local = Files.createDirectory(directory.resolve("local"))
            val original = Files.copy(testAssets.resolve("fixture.mp3"), local.resolve("upload.mp3"))
            val audio = AudioFileIO.read(original.toFile())
            audio.tag.deleteField(FieldKey.MUSICBRAINZ_TRACK_ID)
            audio.tag.deleteField(FieldKey.MUSICBRAINZ_RELEASEID)
            audio.tag.setField(FieldKey.TITLE, "Uploaded local song")
            audio.commit()
            val track = LocalFiles(library).scan(local.toString()).single()
            assertEquals("", track.metadata.recordingId)
            library.setFavorite(track.id, true)
            library.setRating(track.id, 4)
            val queue = PlaybackQueue(store)
            queue.replace(listOf(track.id, track.id))
            val playlists = Playlists(store)
            val playlist = playlists.create("My local song", listOf(track.id))
            val connection = SftpConnection(store, library, { client }, vault, directory.resolve("backups").toString())
            connection.connect(sftpProfile(), 1, sftpAuthentication())
            val result = connection.upload(track.id, relative)
            assertEquals(track.id, result.id)
            assertEquals(setOf(SourceKind.LOCAL, SourceKind.SERVER), result.sources.map { it.kind }.toSet())
            assertEquals(-1L, Files.mismatch(original, uploaded))
            assertEquals(true, result.favorite)
            assertEquals(4, result.rating)
            assertEquals(4, library.tracks().size)
            assertEquals(listOf(track.id, track.id), queue.snapshot().entries.map { it.trackId })
            assertEquals(listOf(track.id), playlists.get(playlist.id)!!.trackIds)
            NavidromeChanges(store, library) { client }.use { it.synchronize() }
            val serverSong = client.songs(includeFilePaths = true).single { it.filePath == relative }
            assertEquals(true, serverSong.favorite)
            assertEquals(4, serverSong.rating)
        } finally {
            Files.deleteIfExists(uploaded)
            client.rescan()
        }
    }

    @Test
    fun aDirectoryWithDifferentMusicCannotBeSavedAsTheNavidromeFileConnection() = withLibrary {
        val http = HttpClient(OkHttp).closing()
        val client = fixtureNavidrome(http, FIXTURE_SFTP_NAVIDROME_URL)
        val vault = MemoryVault()
        val music = Files.createDirectory(directory.resolve("wrong-music"))
        for (file in client.musicFiles()) {
            val target = music.resolve(file.path)
            Files.createDirectories(target.parent)
            Files.writeString(target, "Different music with the same filename")
        }
        val connection = SftpConnection(store, library, { client }, vault, directory.resolve("backups").toString())
        val profile = sftpProfile(music)
        assertFailsWith<IllegalStateException> {
            connection.connect(profile, 1, sftpAuthentication())
        }
        assertEquals(null, connection.configuration())
        assertTrue(vault.secrets.isEmpty())
    }

    @Test
    fun configuredServerEditsAndTheirUndoSurviveRestartAndRequireTheOriginalConnection() = withLibrary {
        val music = sftpMusic
        val file = music.resolve("Fixture Artist/Fixture Album/01 Northern Light.flac")
        val original = testAssets.resolve("fixture.flac")
        val http = HttpClient(OkHttp).closing()
        val client = fixtureNavidrome(http, FIXTURE_SFTP_NAVIDROME_URL)
        val vault = MemoryVault()
        try {
            client.rescan()
            val track = NavidromeChanges(store, library) { client }.refreshLibrary(client)
                .first { it.first.metadata.title == "Northern Light" }.first
            val profile = sftpProfile()
            val authentication = sftpAuthentication()
            val connection = SftpConnection(store, library, { client }, vault, directory.resolve("backups").toString())
            connection.connect(profile, 1, authentication)
            assertEquals("Northern Light", connection.readTags(track.id).title)
            val edit = connection.editTags(track.id, track.metadata.copy(title = "Configured server edit"))
            assertEquals("Configured server edit", client.songs().first { it.id == track.sources.single().location }.metadata.title)
            reopen()
            val reopened = SftpConnection(store, library, { client }, vault, directory.resolve("backups").toString())
            assertEquals(edit.id, reopened.history().single().id)
            reopened.disconnect()
            assertFailsWith<IllegalStateException> { reopened.undo(edit.id) }
            assertEquals("Configured server edit", client.songs().first { it.id == track.sources.single().location }.metadata.title)
            reopened.connect(profile, 1, authentication)
            reopened.undo(edit.id)
            assertEquals(-1L, Files.mismatch(original, file))
            assertEquals(true, reopened.history().single().undone)
        } finally {
            Files.copy(original, file, StandardCopyOption.REPLACE_EXISTING)
            client.rescan()
        }
    }

    @Test
    fun aVerifiedConnectionKeepsItsConfigurationAndVaultCredentialsAcrossRestart() = runBlocking {
        val root = testRoot
        val fixture = root.resolve(".test-environment/sftp-fixture")
        val directory = Files.createTempDirectory("nevumi-sftp-connection")
        val database = directory.resolve("library.db").toString()
        var store = openMusicStore(database)
        val http = HttpClient(OkHttp)
        val client = fixtureNavidrome(http, FIXTURE_SFTP_NAVIDROME_URL)
        val vault = MemoryVault()
        try {
            val profile = sftpProfile()
            val key = Files.readString(fixture.resolve("client"))
            val connection = SftpConnection(store, MusicLibrary(store), { client }, vault, directory.resolve("backups").toString())
            connection.connect(profile, 1, SftpAuthentication(privateKey = key))
            assertEquals(profile, connection.configuration()!!.connection)
            assertEquals(client.serverId, connection.configuration()!!.serverId)
            assertTrue(vault.secrets.values.any { it.contains("BEGIN OPENSSH PRIVATE KEY") })
            store.close(); store = openMusicStore(database)
            val reopened = SftpConnection(store, MusicLibrary(store), { client }, vault, directory.resolve("backups").toString())
            assertEquals(profile, reopened.configuration()!!.connection)
            assertEquals(listOf(ServerMusicDirectory(1, "Music Library")), reopened.libraries())
            for (file in directory.toFile().listFiles().orEmpty().filter { it.name.startsWith("library.db") })
                assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains("BEGIN OPENSSH PRIVATE KEY"))
            reopened.disconnect()
            assertEquals(null, reopened.configuration())
            assertTrue(vault.secrets.isEmpty())
        } finally { http.close(); store.close(); directory.toFile().deleteRecursively() }
    }
}
