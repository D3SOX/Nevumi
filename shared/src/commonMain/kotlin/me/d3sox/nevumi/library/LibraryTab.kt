package me.d3sox.nevumi.library

import kotlinx.serialization.Serializable
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.StringResource

@Serializable
enum class LibraryTab(val label: StringResource) {
    SONGS(Res.string.songs), ALBUMS(Res.string.albums), ARTISTS(Res.string.artists),
    ALBUM_ARTISTS(Res.string.library_tab_album_artists), GENRES(Res.string.genres), FOLDERS(Res.string.folders),
    FAVORITES(Res.string.favorites), RECENT(Res.string.recently_added), PLAYLISTS(Res.string.playlists),
    HISTORY(Res.string.history), STATISTICS(Res.string.library_tab_statistics),
    RECOMMENDATIONS(Res.string.library_tab_recommendations), HOME(Res.string.library_tab_home), SEARCH(Res.string.search)
}
