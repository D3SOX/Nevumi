package me.d3sox.nevumi.playlists

import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.library.Track
import kotlin.uuid.Uuid

private val recapId = Regex("recap-([0-9]+)(:[0-9a-f-]+)?")
/**
 * The year's recap playlist has a fixed ID, so there is one for each year however often, and on however many devices, it is saved.
 * Only while the music server still has to delete the one before does the next get an ID of its own, so the two cannot get mixed up.
 */
internal fun recapPlaylistId(year: Int, whileDeleting: Boolean = false) = "recap-$year" + if (whileDeleting) ":${Uuid.random()}" else ""
fun isRecapPlaylist(id: String) = recapId.matches(id)
/** The recap playlist of [year], the last one saved if a deleted one came back meanwhile. */
fun List<Playlist>.recapOf(year: Int): Playlist? = filter { recapId.matchEntire(it.id)?.groupValues?.get(1) == year.toString() }.maxByOrNull { it.createdAt }

/** Which of [trackIds] this playlist can hold, since one on a music server takes only the songs of that server. */
fun Playlist.acceptedTrackIds(trackIds: List<String>, tracks: List<Track>): List<String> {
    val prefix = "server:${(server ?: return trackIds).serverId}:"
    val accepted = tracks.filter { track -> track.sources.any { it.kind == SourceKind.SERVER && it.id.startsWith(prefix) } }.mapTo(HashSet()) { it.id }
    return trackIds.filter { it in accepted }
}
