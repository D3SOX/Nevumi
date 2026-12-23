package me.d3sox.nevumi.playlists

import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.library.Track
import kotlin.uuid.Uuid

/**
 * Marks a playlist as the recap of [year]. Otherwise it is like any other: each one created has an ID of its own, so what a music server
 * or a paired device has yet to do with a deleted one never reaches the next. The IDs sort by the time of creation.
 */
@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
internal fun newRecapPlaylistId(year: Int) = "recap-$year:${Uuid.generateV7()}"

/** The recap playlist of [year] that saving it again updates: the latest, should several devices have created one. */
fun List<Playlist>.recapOf(year: Int): Playlist? {
    // The copies that conflicting edits leave have longer IDs.
    val recap = Regex("recap-$year:[0-9a-f-]{36}")
    return filter { recap.matches(it.id) }.maxByOrNull { it.id }
}

/** Which of [trackIds] this playlist can hold, since one on a music server takes only the songs of that server. */
fun Playlist.acceptedTrackIds(trackIds: List<String>, tracks: List<Track>): List<String> {
    val prefix = "server:${(server ?: return trackIds).serverId}:"
    val accepted = tracks.filter { track -> track.sources.any { it.kind == SourceKind.SERVER && it.id.startsWith(prefix) } }.mapTo(HashSet()) { it.id }
    return trackIds.filter { it in accepted }
}
