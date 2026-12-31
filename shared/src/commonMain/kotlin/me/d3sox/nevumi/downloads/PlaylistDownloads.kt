package me.d3sox.nevumi.downloads

import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.playlists.Playlists
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.library.TrackSource
import me.d3sox.nevumi.library.FileAudioAccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class PlaylistDownloads(private val playlists: Playlists, private val library: MusicLibrary,
    private val downloads: AudioDownloads, private val serverId: String,
    private val sourceAccessible: (String) -> Boolean = FileAudioAccess::available) {
    /** The songs of automatically downloaded playlists that are not on the device yet: the server's song IDs by track ID. */
    suspend fun missing(excluded: Set<String> = emptySet()): Map<String, String> = withContext(Dispatchers.IO) {
        val missing = linkedMapOf<String, String>()
        val tracks = library.tracks().associateBy { it.id }
        for (trackId in playlists.all().filter { it.autoDownload }.flatMap { it.trackIds }.distinct()) {
            if (trackId in excluded) continue
            val track = tracks[trackId] ?: continue
            if (track.sources.any { it.kind != SourceKind.SERVER && it.available && accessible(it) }) continue
            if (downloads.waitingForSpace(downloads.state(trackId))) continue
            val remote = track.sources.firstOrNull { it.isOnServer(serverId) } ?: continue
            missing[trackId] = remote.location
        }
        missing
    }

    // Android's media scan records local music's file path; checking it is far cheaper than opening each content URI through
    // the media provider, which made a pass over large playlists take minutes.
    private fun accessible(source: TrackSource) = source.filePath?.let(FileAudioAccess::available) == true || sourceAccessible(source.location)
}
