package me.d3sox.nevumi.playlists

import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.library.Track

/** The year's recap playlist has a fixed ID, so there is one for each year however often, and on however many devices, it is saved. */
fun recapPlaylistId(year: Int) = "recap-$year"
fun isRecapPlaylist(id: String) = id.startsWith("recap-")

/** Which of [trackIds] this playlist can hold, since one on a music server takes only the songs of that server. */
fun Playlist.acceptedTrackIds(trackIds: List<String>, tracks: List<Track>): List<String> {
    val prefix = "server:${(server ?: return trackIds).serverId}:"
    val accepted = tracks.filter { track -> track.sources.any { it.kind == SourceKind.SERVER && it.id.startsWith(prefix) } }.mapTo(HashSet()) { it.id }
    return trackIds.filter { it in accepted }
}
