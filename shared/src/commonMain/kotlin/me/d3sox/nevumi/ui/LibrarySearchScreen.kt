package me.d3sox.nevumi.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.queue.QueueOrigin
import me.d3sox.nevumi.settings.LibraryPosition
import org.jetbrains.compose.resources.stringResource
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.settings
import me.d3sox.nevumi.resources.songs
import me.d3sox.nevumi.resources.sources_album_options
import me.d3sox.nevumi.resources.sources_artist_options
import me.d3sox.nevumi.resources.sources_clear_search
import me.d3sox.nevumi.resources.sources_close_search
import me.d3sox.nevumi.resources.sources_enter_search_term
import me.d3sox.nevumi.resources.sources_folder_options
import me.d3sox.nevumi.resources.sources_genre_options
import me.d3sox.nevumi.resources.sources_no_results_for
import me.d3sox.nevumi.resources.sources_open_album
import me.d3sox.nevumi.resources.sources_open_artist
import me.d3sox.nevumi.resources.sources_open_folder
import me.d3sox.nevumi.resources.sources_open_genre
import me.d3sox.nevumi.resources.sources_open_playlist
import me.d3sox.nevumi.resources.sources_playlist_options
import me.d3sox.nevumi.resources.sources_search_soundcloud_prompt
import me.d3sox.nevumi.resources.sources_search_youtube_prompt
import me.d3sox.nevumi.resources.sources_search_your_library
import me.d3sox.nevumi.resources.sources_see_all
import me.d3sox.nevumi.resources.sources_see_all_count
import me.d3sox.nevumi.resources.albums
import me.d3sox.nevumi.resources.artists
import me.d3sox.nevumi.resources.folders
import me.d3sox.nevumi.resources.genres
import me.d3sox.nevumi.resources.playlists

/** Accessibility text of a search result collection and of its options button, by [SearchType]. */
private fun SearchType.collectionDescriptions() = when (this) {
    SearchType.ALBUMS -> Res.string.sources_open_album to Res.string.sources_album_options
    SearchType.ARTISTS -> Res.string.sources_open_artist to Res.string.sources_artist_options
    SearchType.PLAYLISTS -> Res.string.sources_open_playlist to Res.string.sources_playlist_options
    SearchType.GENRES -> Res.string.sources_open_genre to Res.string.sources_genre_options
    else -> Res.string.sources_open_folder to Res.string.sources_folder_options
}

/** The counted noun of a search result section, as in "See all 143 songs". */
private fun SearchType.noun() = when (this) {
    SearchType.SONGS -> Res.plurals.songs
    SearchType.ALBUMS -> Res.plurals.albums
    SearchType.ARTISTS -> Res.plurals.artists
    SearchType.PLAYLISTS -> Res.plurals.playlists
    SearchType.GENRES -> Res.plurals.genres
    else -> Res.plurals.folders
}

@Composable
internal fun LibrarySearchScreen(state: AppState, controller: MusicController, bottomSpace: Dp, dismiss: (() -> Unit)?, onSettings: (() -> Unit)? = null,
    focusRequest: Int = 0, youTubePage: me.d3sox.nevumi.youtube.YouTubeCollection? = null, onYouTubePageShown: () -> Unit = {}) {
    var search by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue()) }
    val query = search.text
    val youTube = controller.youTubeAvailable && state.preferences.youTube
    var type by rememberSaveable { mutableStateOf(SearchType.ALL) }
    // The library category to return to after searching another source.
    var libraryType by rememberSaveable { mutableStateOf(SearchType.ALL) }
    // What was searched before a pasted link picked its source; null once the user picks one.
    var typeBeforeLink by rememberSaveable { mutableStateOf<SearchType?>(null) }
    var openedType by rememberSaveable { mutableStateOf<SearchType?>(null) }
    // Results of other sources stay while search is open, so switching sources or kinds does not search again.
    val youTubeSearches = rememberSaveable(saver = YouTubeSearches.Saver) { YouTubeSearches() }
    val soundCloudSearches = remember { RecentSearches(::SoundCloudSearch) }
    var openedId by rememberSaveable { mutableStateOf<String?>(null) }
    // Where See all opens its section's list, so the results on screen stay where they were.
    val seeAllPosition = remember { mutableStateOf<LibraryPosition?>(null) }
    val selection = remember { SongSelection() }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val sources = SearchSource.entries.filter {
        (it != SearchSource.SOUNDCLOUD || state.soundCloud != null) && (it != SearchSource.YOUTUBE || youTube)
    }
    val link = remember(query) { searchLink(query) }
    // A source gets only the address of its own link, without the words an app shared it with.
    fun queryFor(source: SearchSource) = link?.takeIf { it.source == source }?.url ?: query
    fun edit(value: TextFieldValue) {
        if (value.text != search.text) {
            openedId = null
            // Only a new link picks its source, so the user can still go back to the library or another source with it.
            val pasted = searchLink(value.text)?.takeIf { it.source in sources }
            if (pasted == null) {
                // Without its link, other text must not go to a source the user never picked.
                typeBeforeLink?.let { type = it }
                typeBeforeLink = null
            } else if (pasted != searchLink(search.text) && type != pasted.source.type) {
                typeBeforeLink = typeBeforeLink ?: type
                type = requireNotNull(pasted.source.type)
            }
        }
        search = value
    }
    fun stopTyping() { keyboard?.hide(); focusManager.clearFocus() }
    // Preparing the library for search takes long enough on phones to freeze opening search, so it happens off the main
    // thread; the search field is usable meanwhile and results appear once the index is ready.
    val folders = state.preferences.localFolderRules()
    val splitting = rememberArtistSplitting(state.preferences)
    val index = rememberDerived("search-index", emptyList(), listOf(state.tracks, state.playlists, folders, splitting), initial = { null }) {
        val visible = state.tracks.filter { track -> track.inLibrary && track.sources.any { it.available } &&
            (track.sources.any { it.kind != SourceKind.LOCAL && !it.kind.external } || folders.allows(track)) }
        LibrarySearchIndex(visible, state.playlists, splitting)
    }
    val results = remember(index, query) { index?.search(query) ?: LibrarySearchResults(emptyList(), emptyMap()) }
    val songIds = remember(results.songs) { results.songs.map { it.id } }
    val opened = results.collections[openedType].orEmpty().firstOrNull { it.id == openedId }
    // While the index is prepared again, such as after the window was recreated, the opened collection stays open.
    val openedPage = if (index == null) openedType?.let { pageType -> openedId?.let { pageType to it } } else opened?.let { requireNotNull(openedType) to it.id }
    val active = LocalNavigationActive.current
    LaunchedEffect(active) { if (!active) selection.clear() }
    // Restore the search field before its focus effect runs, including while the selection header replaces it.
    LaunchedEffect(focusRequest) { selection.clear() }
    // Back ends a selection first; the opened collection's page navigation below waits for it.
    if (active && selection.active) PlatformBackHandler(selection::clear)
    CompositionLocalProvider(LocalSongSelection provides selection, LocalLibraryOrigin provides QueueOrigin(LibraryTab.SONGS),
        LocalLibraryScrollKey provides "global-search:${type.name}") {
        YouTubePageHost(state, controller, bottomSpace, youTubePage, onYouTubePageShown) {
        Column(Modifier.fillMaxSize().imePadding().testTag("library-search-page")) {
            val searchLabel = stringResource(Res.string.sources_search_your_library)
            if (selection.active) SongSelectionHeader(selection, controller)
            else Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = if (openedPage == null && dismiss == null) 16.dp else 0.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                if (openedPage != null || dismiss != null) AppIconButton(AppIcon.BACK, stringResource(Res.string.sources_close_search)) { stopTyping(); if (openedPage != null) openedId = null else dismiss?.invoke() }
                TextField(search, { edit(it.joinLines()) }, placeholder = { Text(searchLabel) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { stopTyping() }),
                    trailingIcon = { if (query.isNotEmpty()) AppIconButton(AppIcon.CLOSE, stringResource(Res.string.sources_clear_search)) { edit(TextFieldValue()) } },
                    modifier = Modifier.weight(1f).focusRequester(focus).semantics { contentDescription = searchLabel })
                if (onSettings != null) AppIconButton(AppIcon.SETTINGS, stringResource(Res.string.settings)) { stopTyping(); onSettings() }
                // Each new request, such as Ctrl+F while search is open, puts the cursor back in the field.
                LaunchedEffect(focusRequest) { focus.requestFocus() }
            }
            // An opened collection slides over the results like a library page, so Back previews the way back to them.
            AnimatedNavigation(openedPage, null, canGoBack = active && openedPage != null && !selection.active, onBack = { openedId = null },
                Modifier.weight(1f).fillMaxWidth(), depth = { if (it == null) 0 else 1 }) { page ->
            val shown = page?.let { (pageType, id) -> results.collections[pageType].orEmpty().firstOrNull { it.id == id } }
            if (page != null) {
                if (shown != null) CompositionLocalProvider(LocalLibraryOrigin provides QueueOrigin(requireNotNull(page.first.tab), shown.id),
                    LocalLibraryScrollKey provides "search-detail:${page.first.name}:${shown.id}") {
                    SongList(shown.tracks, controller, playlistId = shown.id.takeIf { page.first == SearchType.PLAYLISTS }, contextName = shown.title,
                        header = { CollectionHero(shown, requireNotNull(page.first.tab), state, controller) })
                }
            } else Column(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val source = SearchSource.entries.firstOrNull { it.type == type } ?: SearchSource.LIBRARY
                // A source turned off while chosen gives the search back to the library.
                LaunchedEffect(source in sources) { if (source !in sources) { type = libraryType; typeBeforeLink = null } }
                SearchSourcePicker(sources, source) { picked ->
                    type = picked.type ?: libraryType; typeBeforeLink = null; selection.clear(); stopTyping()
                }
                if (source == SearchSource.LIBRARY) OverflowChipRow(SearchType.entries.filter { it.tab != null || it == SearchType.ALL }, type,
                    { stringResource(it.label) }, { "search-type:${it.name}" }) { category ->
                    type = category; libraryType = category; selection.clear(); stopTyping()
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (query.isBlank()) {
                    if (type == SearchType.SOUNDCLOUD) SearchPrompt(AppIcon.CLOUD, stringResource(Res.string.sources_search_soundcloud_prompt), Modifier.align(Alignment.Center))
                    else if (type == SearchType.YOUTUBE) SearchPrompt(AppIcon.YOUTUBE, stringResource(Res.string.sources_search_youtube_prompt), Modifier.align(Alignment.Center))
                    else SearchPrompt(AppIcon.MUSIC, stringResource(Res.string.sources_enter_search_term), Modifier.align(Alignment.Center))
                } else if (type == SearchType.SOUNDCLOUD) SoundCloudSearchResults(queryFor(SearchSource.SOUNDCLOUD), state, controller, soundCloudSearches)
                else if (type == SearchType.YOUTUBE) YouTubeSearchResults(queryFor(SearchSource.YOUTUBE), state, controller, youTubeSearches)
                else if (index == null) Unit
                else if (type == SearchType.SONGS) SongList(results.songs, controller, contextName = "Search", scrollRequest = seeAllPosition)
                else {
                    val categories = if (type == SearchType.ALL) SearchType.entries.filter { it != SearchType.ALL && it != SearchType.SOUNDCLOUD && it != SearchType.YOUTUBE } else listOf(type)
                    val count = if (type == SearchType.ALL) results.count else results.collections[type].orEmpty().size
                    CompositionLocalProvider(LocalTrackRowStrings provides trackRowStrings()) {
                    // Each chip starts at its top instead of reusing the scroll position of the list it was opened from.
                    val list = key(type) { rememberLazyListState() }
                    ApplyScrollRequest(list, seeAllPosition)
                    LazyColumn(Modifier.fillMaxSize().testTag("search-results"), list) {
                        if (count == 0) item { Text(stringResource(Res.string.sources_no_results_for, query.trim()), Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        categories.forEach { category ->
                            val collections = results.collections[category].orEmpty()
                            val total = if (category == SearchType.SONGS) results.songs.size else collections.size
                            val limit = if (type != SearchType.ALL) total else if (category == SearchType.SONGS) 20 else 10
                            val seeAll = {
                                // The section's list keeps the first of its results on screen in place; its own list starts with a heading unless it lists songs.
                                val keys = if (category == SearchType.SONGS) results.songs.map { "song:${it.id}" } else collections.map { "${category.name}:${it.id}" }
                                seeAllPosition.value = list.layoutInfo.visibleItemsInfo.firstNotNullOfOrNull { item ->
                                    keys.indexOf(item.key).takeIf { it >= 0 }?.let { LibraryPosition(it + if (category == SearchType.SONGS) 0 else 1, -item.offset) }
                                }
                                type = category; libraryType = category; stopTyping()
                            }
                            // The heading stays pinned while its section scrolls by, so its See all button is always within reach.
                            if (total > 0) stickyHeader(key = "heading:${category.name}") {
                                SearchSectionHeading("${stringResource(category.label)} · $total", seeAll.takeIf { total > limit })
                            }
                            if (category == SearchType.SONGS) itemsIndexed(results.songs.take(limit), key = { _, song -> "song:${song.id}" }) { index, song ->
                                TrackRow(song, controller, songIds, index, selectionMode = selection.active, selected = song.id in selection.selectedIds,
                                    onSelect = { selection.toggle(song.id, songIds, QueueOrigin(LibraryTab.SONGS)) }, contextName = "Search")
                            } else items(collections.take(limit), key = { "${category.name}:${it.id}" }) { collection ->
                                val tab = requireNotNull(category.tab)
                                val (openText, optionsText) = category.collectionDescriptions()
                                val openDescription = stringResource(openText, collection.title)
                                val entry = CollectionItem(collection.id, collection.title, collection.subtitle,
                                    collection.tracks.firstNotNullOfOrNull { state.artwork[it.id] }, tab.icon(), collection.tracks.size,
                                    trackIds = collection.tracks.map { it.id })
                                val open = { openedType = category; openedId = collection.id; stopTyping() }
                                CollectionActionHost(entry, tab, state, controller, open) { menu ->
                                ListItem(modifier = Modifier.combinedClickable(onClick = open, onLongClick = menu)
                                    .semantics { contentDescription = openDescription },
                                    headlineContent = { Text(collection.title) },
                                    supportingContent = { Text(listOf(collection.subtitle, countLabel(collection.tracks.size, Res.plurals.songs)).filter { it.isNotBlank() }.joinToString(" · ")) },
                                    leadingContent = { CollectionArtwork(entry.artwork, collection.title, tab.icon(), Modifier.size(48.dp)) },
                                    trailingContent = { if (state.preferences.showMoreButtons) AppIconButton(AppIcon.MORE, stringResource(optionsText, collection.title), onClick = menu) })
                                }
                            }
                            if (total > limit) item(key = "see-all:${category.name}") {
                                ListItem(modifier = Modifier.clickable(onClick = seeAll).testTag("search-see-all:${category.name}"),
                                    headlineContent = { Text(stringResource(Res.string.sources_see_all_count, countLabel(total, category.noun())), color = MaterialTheme.colorScheme.primary) },
                                    trailingContent = { Icon(AppIcon.FORWARD.vector, null, tint = MaterialTheme.colorScheme.primary) })
                            }
                        }
                        if (type == SearchType.ALL && state.soundCloud != null) item(key = "search-soundcloud") {
                            SearchSoundCloudRow(query) { type = SearchType.SOUNDCLOUD; stopTyping() }
                        }
                        if (type == SearchType.ALL && youTube) item(key = "search-youtube") {
                            SearchYouTubeRow(query) { type = SearchType.YOUTUBE; stopTyping() }
                        }
                    }
                    }
                }
            }
            }
            }
            Spacer(Modifier.height(bottomSpace))
        }
        }
    }
}

/** The pinned heading of a section of search results, with [seeAll] when the section shows only some of them. */
@Composable
internal fun SearchSectionHeading(title: String, seeAll: (() -> Unit)?, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).heightIn(min = 48.dp).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        if (seeAll != null) TextButton(onClick = seeAll) { Text(stringResource(Res.string.sources_see_all)) }
    }
}

@Composable
private fun SearchPrompt(icon: AppIcon, label: String, modifier: Modifier = Modifier) {
    Column(modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Box(Modifier.size(96.dp)) {
            Box(Modifier.size(80.dp).background(MaterialTheme.colorScheme.secondaryContainer, CircleShape),
                contentAlignment = Alignment.Center) {
                Icon(icon.vector, null, Modifier.size(36.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
            }
            Box(Modifier.align(Alignment.BottomEnd).size(48.dp).background(MaterialTheme.colorScheme.surface, CircleShape),
                contentAlignment = Alignment.Center) {
                Icon(AppIcon.SEARCH.vector, null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.primary)
            }
        }
        Text(label, style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}
