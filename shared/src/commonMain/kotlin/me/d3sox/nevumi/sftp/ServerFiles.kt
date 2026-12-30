package me.d3sox.nevumi.sftp

import me.d3sox.nevumi.library.MusicFileEdits
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.youtube.fileNamePart
import kotlinx.serialization.Serializable
import okio.ByteString.Companion.encodeUtf8

@Serializable
data class SftpProfile(val host: String, val port: Int = 22, val username: String,
    val musicDirectory: String, val hostKeySha256: String)

@Serializable
class SftpAuthentication(val password: String? = null, val privateKey: String? = null,
    val passphrase: String? = null) {
    override fun toString() = "SftpAuthentication([redacted])"
}

@Serializable
data class SftpConfiguration(val serverId: String, val libraryId: Long, val libraryName: String, val connection: SftpProfile) {
    val id: String get() = "sftp:" + listOf(serverId, libraryId.toString(), connection.host, connection.port.toString(),
        connection.username, connection.musicDirectory, connection.hostKeySha256).joinToString("\u0000").encodeUtf8().sha256().hex()
}

data class ServerMusicDirectory(val id: Long, val name: String)

@Serializable
data class PendingServerUpload(val id: String, val configurationId: String, val trackId: String,
    val relativePath: String, val stagedPath: String, val sha256: String)

/**
 * A song that is being uploaded to the server's files, waits for that, or failed with [failure], which is blank for one that an
 * earlier run left unfinished. One without a [path] yet gets the default one. [configurationId] is the SFTP directory it was
 * started for, the only one it may go to.
 */
data class ServerUpload(val id: String, val trackId: String, val title: String, val configurationId: String, val path: String? = null,
    val running: Boolean = false, val failure: String? = null) {
    val waiting: Boolean get() = !running && failure == null
}

/** Where an upload goes in the server's music directory: into [folder], the listener's [me.d3sox.nevumi.settings.MusicSettings.uploadFolder]. */
internal fun serverUploadPath(folder: String, artist: String, album: String, fileName: String) =
    (listOf(folder, fileNamePart(artist), fileNamePart(album)).filter { it.isNotEmpty() } + fileName).joinToString("/")

/** Whether [path] stays inside the server's music directory. */
internal fun isServerPath(path: String) = path.none { it in "\\\u0000\r\n" } && path.split('/').none { it.isBlank() || it == "." || it == ".." }

/** Navidrome skips hidden folders, so songs uploaded to one would never show up. An empty folder is the music directory itself. */
internal fun isUploadFolder(folder: String) = folder.isEmpty() || isServerPath(folder) && folder.split('/').none { it.startsWith('.') }

internal suspend fun remapServerUploads(store: me.d3sox.nevumi.storage.MusicStore, mapping: Map<String, String>) {
    if (mapping.isEmpty()) return
    for (upload in store.list<PendingServerUpload>("server-uploads")) mapping[upload.trackId]?.let { to ->
        store.put("server-upload:${upload.id}", "server-uploads", upload.copy(trackId = to))
    }
}

interface ServerFiles : MusicFileEdits {
    suspend fun configuration(): SftpConfiguration?
    suspend fun libraries(): List<ServerMusicDirectory>
    suspend fun connect(profile: SftpProfile, libraryId: Long, authentication: SftpAuthentication)
    suspend fun disconnect()
    /** Uploads a local song, or continues its unfinished upload to the same path. Fails when [configurationId] is no longer the connected directory. */
    suspend fun upload(trackId: String, relativePath: String, configurationId: String? = null): Track
    suspend fun pendingUploads(): List<PendingServerUpload>
    suspend fun discardUpload(id: String)
    /** Prepares the network path to the server ahead of the first file operation, where that takes long. */
    suspend fun warmUp() {}
    /** Reads the tags of [trackId] ahead of a likely edit, so the tag editor opens without waiting for the server. */
    suspend fun prepareEdit(trackId: String) {}
}
