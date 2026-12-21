package me.d3sox.nevumi.navidrome

import kotlinx.serialization.Serializable
import me.d3sox.nevumi.library.TrackMetadata

data class ServerPlaylist(val id: String, val name: String, val songIds: List<String>, val changed: String,
    val owner: String, val description: String = "", val coverArt: String? = null, val created: String = "",
    /** Navidrome locks tracks in smart and file-synced playlists; their owner can still edit metadata. */
    val readOnly: Boolean = false)

/** A user's play queue as Subsonic clients share it. [changedBy] names the client that saved it, if the server says. */
@Serializable
data class ServerPlayQueue(val songIds: List<String>, val currentId: String, val positionMs: Long, val changedBy: String = "")

class ServerCredentials(val username: String, internal val password: String) {
    override fun toString(): String = "ServerCredentials(username=$username, password=[redacted])"
}

data class ServerSong(
    val id: String,
    val metadata: TrackMetadata,
    val format: String = "",
    val sizeBytes: Long = 0,
    val coverArt: String? = null,
    val favorite: Boolean = false,
    val rating: Int = 0,
    val filePath: String? = null,
    val fileLibraryId: Long? = null,
)

data class NavidromeMusicFile(val songId: String, val path: String, val libraryId: Long, val libraryName: String)
data class NavidromeMusicDirectory(val id: Long, val name: String)
