package me.d3sox.nevumi.playlists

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
