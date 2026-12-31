package me.d3sox.nevumi.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.LyricsState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.lyrics.Lyrics
import me.d3sox.nevumi.lyrics.LyricsQuery
import me.d3sox.nevumi.lyrics.LyricsSource
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun LyricsPanel(state: AppState, controller: MusicController, modifier: Modifier = Modifier) {
    val lyrics by controller.lyricsController.run { lyrics.collectWhileVisible(lyrics.value) }
    // A search only reaches the online services, so it is offered while they may be asked.
    val track = state.playback.trackId?.takeIf { state.preferences.fetchLyricsOnline }?.let { id -> state.tracks.firstOrNull { it.id == id } }
    // The dialog closes when the song changes, so a search written for one song is never kept for the next.
    var searching by remember(track?.id) { mutableStateOf(false) }
    Box(modifier.testTag("lyrics-panel")) {
        when (val current = lyrics) {
            LyricsState.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                val loading = stringResource(Res.string.lyrics_loading)
                CircularProgressIndicator(Modifier.semantics { contentDescription = loading })
            }
            LyricsState.None -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(AppIcon.LYRICS.vector, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(stringResource(Res.string.lyrics_none), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                if (!state.preferences.fetchLyricsOnline) Text(stringResource(Res.string.lyrics_none_online_hint),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton({ controller.lyricsController.refresh() }) { Text(stringResource(Res.string.retry)) }
                    if (track != null) TextButton({ searching = true }) { Text(stringResource(Res.string.lyrics_edit_search)) }
                }
            }
            is LyricsState.Available -> Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    if (current.lyrics.synced) SyncedLyrics(current.lyrics, controller)
                    else {
                        val scroll = rememberScrollState()
                        Text(current.lyrics.plain, Modifier.fillMaxSize().fadingEdges(scroll, 48.dp).verticalScroll(scroll).padding(24.dp),
                            style = MaterialTheme.typography.titleLarge.copy(lineHeight = 34.sp))
                    }
                }
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 24.dp), Arrangement.Center, Alignment.CenterVertically) {
                    Text(stringResource(current.lyrics.source.label()), style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                    // Lyrics from the song's own files or server can only be fixed there, so only an online match can be searched again.
                    if (track != null && current.lyrics.source in setOf(LyricsSource.LRCLIB, LyricsSource.NETEASE))
                        IconButton({ searching = true }) { Icon(AppIcon.EDIT.vector, stringResource(Res.string.lyrics_edit_search), Modifier.size(18.dp)) }
                }
            }
        }
    }
    if (searching && track != null) LyricsSearchDialog(controller.lyricsController.query(track), { searching = false }) {
        controller.lyricsController.search(track, it)
    }
}

/** Lets the listener correct the title, artist and album the online services are asked for, which may be missing or spelled differently there. */
@Composable
private fun LyricsSearchDialog(initial: LyricsQuery, dismiss: () -> Unit, search: (LyricsQuery) -> Unit) {
    var title by remember { mutableStateOf(initial.title) }
    var artist by remember { mutableStateOf(initial.artist) }
    var album by remember { mutableStateOf(initial.album) }
    KeyboardAlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(Res.string.lyrics_edit_search)) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(title, { title = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(Res.string.title)) }, singleLine = true)
            OutlinedTextField(artist, { artist = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(Res.string.artist)) }, singleLine = true)
            OutlinedTextField(album, { album = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(Res.string.album)) }, singleLine = true)
            Text(stringResource(Res.string.lyrics_edit_search_description), style = MaterialTheme.typography.bodySmall)
        }
    }, confirmButton = {
        // Both services need a title and an artist to find a song.
        TextButton(enabled = title.isNotBlank() && artist.isNotBlank(), onClick = { search(LyricsQuery(title, artist, album)); dismiss() }) {
            Text(stringResource(Res.string.search))
        }
    }, dismissButton = { TextButton(dismiss) { Text(stringResource(Res.string.cancel)) } })
}

@Composable
private fun SyncedLyrics(lyrics: Lyrics, controller: MusicController) {
    val lines = lyrics.lines
    val place = rememberLyricsPlace(lyrics, controller)
    val active = place.line
    // Opens at the current line instead of scrolling there from the first one.
    val list = remember(lyrics) { LazyListState(active.coerceAtLeast(0)) }
    var autoScrolling by remember { mutableStateOf(false) }
    var paused by remember { mutableStateOf(false) }
    // A scroll the panel didn't start is the listener reading ahead, so following the song waits until they've stopped for a moment.
    LaunchedEffect(list) {
        snapshotFlow { list.isScrollInProgress && !autoScrolling }.collectLatest { reading ->
            if (reading) paused = true else if (paused) { delay(3_000); paused = false }
        }
    }
    LaunchedEffect(list, active, paused) {
        if (paused) return@LaunchedEffect
        // Before the first line is sung, the lyrics rest at their start.
        val line = active.coerceAtLeast(0)
        autoScrolling = true
        try {
            val item = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == line }
            if (item != null) list.animateScrollBy(item.offset.toFloat(), tween(600, easing = FastOutSlowInEasing)) else list.animateScrollToItem(line)
        } finally { autoScrolling = false }
    }
    val seekLabel = stringResource(Res.string.lyrics_seek_line)
    val color = MaterialTheme.colorScheme.onSurface
    val start = TransformOrigin(if (LocalLayoutDirection.current == LayoutDirection.Ltr) 0f else 1f, .5f)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // The padding keeps the current line at a quarter of the height, even the last one.
        LazyColumn(Modifier.fillMaxSize().fadingEdges(list, 48.dp), list,
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = maxHeight / 4, bottom = maxHeight * 2 / 3)) {
            itemsIndexed(lines) { index, line ->
                val current = index == active
                val shade by animateFloatAsState(if (current) 1f else LYRICS_DIMMED, tween(300), label = "Lyrics line color")
                val scale = animateFloatAsState(if (current) 1f else .94f, tween(300), label = "Lyrics line size")
                Text(lyricText(line, place.word.takeIf { current }, color), Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                    .clickable(onClickLabel = seekLabel) { controller.seek(line.startMs) }
                    .padding(horizontal = 12.dp, vertical = 10.dp).testTag("lyrics-line-$index").semantics { selected = current }
                    .graphicsLayer {
                        scaleX = scale.value
                        scaleY = scale.value
                        transformOrigin = start
                    },
                    style = MaterialTheme.typography.headlineSmall.copy(lineHeight = 32.sp), fontWeight = FontWeight.Bold, color = color.copy(alpha = shade))
            }
        }
        AnimatedVisibility(paused, Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp), enter = fadeIn() + slideInVertically { it / 2 },
            exit = fadeOut() + slideOutVertically { it / 2 }) {
            Button({ paused = false }) { Text(stringResource(Res.string.lyrics_follow)) }
        }
    }
}

private fun LyricsSource.label() = when (this) {
    LyricsSource.EMBEDDED -> Res.string.lyrics_source_embedded
    LyricsSource.SIDECAR -> Res.string.lyrics_source_sidecar
    LyricsSource.SERVER -> Res.string.lyrics_source_server
    LyricsSource.LRCLIB -> Res.string.lyrics_source_lrclib
    LyricsSource.NETEASE -> Res.string.lyrics_source_netease
}
