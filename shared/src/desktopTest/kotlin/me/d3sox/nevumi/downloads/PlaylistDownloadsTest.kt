package me.d3sox.nevumi.downloads

import me.d3sox.nevumi.testing.*
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.navidrome.*
import me.d3sox.nevumi.playlists.Playlists
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

class PlaylistDownloadsTest {
    @Test
    fun anAutomaticDownloadSelectsTheConnectedServersCopyOfAMixedTrack() = withLibrary {
        val http = HttpClient(OkHttp).closing()
        val client = fixtureNavidrome(http)
        val songs = client.songs().associateBy { it.metadata.title }
        val current = songs.getValue("Northern Light")
        val colliding = songs.getValue("Long Way Home")
        val previous = NavidromeClient(http, "https://previous.example", ServerCredentials("test", "test"))
        val track = library.importTrack(current.metadata,
            TrackSource("server:${previous.serverId}:${colliding.id}", SourceKind.SERVER, colliding.id))
        library.importTrack(current.metadata,
            TrackSource("server:${client.serverId}:${current.id}", SourceKind.SERVER, current.id), linkTo = track.id)
        val playlists = Playlists(store)
        val playlist = playlists.create("Keep the connected copy", listOf(track.id))
        playlists.setAutoDownload(playlist.id, true)
        val downloads = AudioDownloads(store, library, client, directory.resolve("audio").toString())
        DownloadQueue(store, downloads, client).download(PlaylistDownloads(playlists, library, downloads, client.serverId).missing())
        val complete = downloads.state(track.id)!!
        assertEquals(54_509L, Files.size(Path.of(complete.path!!)))
        assertEquals("fLaC", Files.newInputStream(Path.of(complete.path)).use { it.readNBytes(4).decodeToString() })
    }

    @Test
    fun aMissingLocalCopyIsReplacedFromTheServerForAnAutomaticallyDownloadedPlaylist() = withLibrary {
        val http = HttpClient(OkHttp).closing()
        val client = fixtureNavidrome(http)
        val song = client.songs().single { it.metadata.title == "Northern Light" }
        val localFile = directory.resolve("local.flac")
        Files.copy(northernLight, localFile)
        val track = library.importTrack(song.metadata, TrackSource("local", SourceKind.LOCAL, localFile.toString()))
        library.importTrack(song.metadata, TrackSource("server:${client.serverId}:${song.id}", SourceKind.SERVER, song.id), linkTo = track.id)
        val playlists = Playlists(store)
        val playlist = playlists.create("Keep offline", listOf(track.id))
        playlists.setAutoDownload(playlist.id, true)
        Files.delete(localFile)
        val downloads = AudioDownloads(store, library, client, directory.resolve("audio").toString())
        DownloadQueue(store, downloads, client).download(PlaylistDownloads(playlists, library, downloads, client.serverId).missing())
        val replacement = downloads.state(track.id)
        assertEquals(DownloadStatus.COMPLETE, replacement?.status)
        assertEquals(song.sizeBytes, replacement?.path?.let { Files.size(Path.of(it)) })
    }

    @Test
    fun playlistChangesDownloadAdditionsAndReleaseOnlyThatPlaylistsRemovedTracks() = withLibrary {
        val http = HttpClient(OkHttp).closing()
        val client = fixtureNavidrome(http)
        val songs = client.songs().associateBy { it.metadata.title }
        val tracks = songs.mapValues { (_, song) ->
            library.importTrack(song.metadata, TrackSource("server:${client.serverId}:${song.id}", SourceKind.SERVER, song.id))
        }
        val manual = tracks.getValue("Northern Light")
        val removed = tracks.getValue("Night Walk")
        val added = tracks.getValue("Long Way Home")
        val downloads = AudioDownloads(store, library, client, directory.resolve("audio").toString())
        downloads.download(manual.id, songs.getValue("Northern Light"))
        store.put("pins:${manual.id}", "pins", TrackPins(manual.id, setOf("manual")))
        val playlists = Playlists(store)
        val playlist = playlists.create("Evening", listOf(manual.id, removed.id))
        playlists.setAutoDownload(playlist.id, true)
        val automatic = PlaylistDownloads(playlists, library, downloads, client.serverId)
        suspend fun synchronize() {
            downloads.replacePlaylistPins(playlists.all())
            DownloadQueue(store, downloads, client).download(automatic.missing())
        }
        synchronize()
        playlists.replaceTracks(playlist.id, listOf(added.id))
        synchronize()
        downloads.enforceCacheBudget(0)

        assertEquals(setOf("Northern Light", "Long Way Home"), library.tracks().filter {
            SourceResolver.resolve(it.sources, online = false) != null
        }.map { it.metadata.title }.toSet())
    }

    @Test
    fun anAutomaticallyDownloadedMixedPlaylistRemainsAvailableOfflineAfterRestart() = withLibrary {
        val http = HttpClient(OkHttp).closing()
        val client = fixtureNavidrome(http)
        val songs = client.songs()
        val local = library.importTrack(TrackMetadata("Northern Light"), TrackSource("local-flac",
            SourceKind.LOCAL, northernLight.toString()))
        val remote = songs.filter { it.metadata.title != "Northern Light" }.map { song ->
            library.importTrack(song.metadata, TrackSource("server:${client.serverId}:${song.id}", SourceKind.SERVER, song.id))
        }
        val playlists = Playlists(store)
        val playlist = playlists.create("Evening", remote.map { it.id } + local.id)
        playlists.setAutoDownload(playlist.id, true)
        val downloads = AudioDownloads(store, library, client, directory.resolve("audio").toString())
        DownloadQueue(store, downloads, client).download(PlaylistDownloads(playlists, library, downloads, client.serverId).missing())
        reopen()
        assertEquals(setOf("Night Walk", "Long Way Home", "Northern Light"), library.tracks()
            .filter { SourceResolver.resolve(it.sources, online = false) != null }.map { it.metadata.title }.toSet())
    }
}
