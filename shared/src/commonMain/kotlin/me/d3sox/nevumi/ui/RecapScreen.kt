package me.d3sox.nevumi.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.app.rethrowCancellation
import me.d3sox.nevumi.history.deviceCalendar
import me.d3sox.nevumi.history.listeningRecap
import me.d3sox.nevumi.history.playlistTrackIds
import me.d3sox.nevumi.history.recapYears
import me.d3sox.nevumi.library.LibraryTab
import me.d3sox.nevumi.playlists.recapOf
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.recap_choose_year
import me.d3sox.nevumi.resources.recap_close
import me.d3sox.nevumi.resources.recap_empty
import me.d3sox.nevumi.resources.recap_empty_hint
import me.d3sox.nevumi.resources.recap_pause
import me.d3sox.nevumi.resources.recap_pause_songs
import me.d3sox.nevumi.resources.recap_play_songs
import me.d3sox.nevumi.resources.recap_playlist_description
import me.d3sox.nevumi.resources.recap_playlist_name
import me.d3sox.nevumi.resources.recap_playlist_open
import me.d3sox.nevumi.resources.recap_playlist_save
import me.d3sox.nevumi.resources.recap_playlist_update
import me.d3sox.nevumi.resources.recap_replay
import me.d3sox.nevumi.resources.recap_resume
import me.d3sox.nevumi.resources.recap_share
import org.jetbrains.compose.resources.stringResource
import kotlin.time.Clock

/** Opens the year in review over the app. */
internal val LocalOpenRecap = staticCompositionLocalOf<(Int) -> Unit> { {} }

/** The recap of [year] once it has been worked out; [content] is null for a year without listens. */
private class LoadedRecap(val year: Int, val content: RecapContent?, val years: List<Int>, val playable: List<String>)

/** Shows the review of [year] over the app, or nothing while [year] is null. */
@Composable
internal fun RecapOverlay(year: Int?, state: AppState, controller: MusicController, choose: (Int) -> Unit, close: () -> Unit) {
    // The last year stays on screen while the review slides away.
    var shown by remember { mutableIntStateOf(year ?: 0) }
    if (year != null) shown = year
    // Rotating the device brings the review back as it was, without sliding in again.
    val visible = remember { MutableTransitionState(year != null) }
    visible.targetState = year != null
    AnimatedVisibility(visible, enter = slideInVertically(tween(350)) { it } + fadeIn(tween(150)), exit = slideOutVertically(tween(300)) { it } + fadeOut(tween(300))) {
        RecapScreen(state, controller, shown, year != null, choose, close)
    }
    // Also when the app returns without the review, such as after it was swiped away while the review's songs played on.
    // Once the review is gone it ends again, for a tap on the sound button while it slid away.
    LaunchedEffect(year == null, visible.isIdle) { if (year == null) controller.endInterlude() }
    // The pages color the system bars, so the app takes them back once they are gone.
    if (visible.isIdle && !visible.currentState) platformSystemBars(MaterialTheme.colorScheme.surface.luminance() < .4f)
}

@Composable
private fun RecapScreen(state: AppState, controller: MusicController, year: Int, open: Boolean, choose: (Int) -> Unit, close: () -> Unit) {
    val splitting = rememberArtistSplitting(state.preferences)
    // Worked out once, so a listen that arrives meanwhile, such as from the recap's own music, does not change the pages.
    val loaded by produceState<LoadedRecap?>(null, year, splitting, state.listens.isEmpty(), state.tracks.isEmpty()) {
        value = withContext(Dispatchers.Default) {
            val calendar = deviceCalendar()
            val recap = listeningRecap(state.listens, state.tracks, year, Clock.System.now().toEpochMilliseconds(), calendar, splitting)
            LoadedRecap(year, recap?.let { RecapContent(it, state.artwork) }, (recapYears(state.listens, calendar) + year).distinct().sortedDescending(),
                recap?.playlistTrackIds(state.tracks).orEmpty())
        }
    }
    PlatformBackHandler(close)
    val focus = remember { FocusRequester() }
    val current = loaded?.takeIf { it.year == year }
    val content = current?.content
    if (content == null) LaunchedEffect(Unit) { focus.requestFocus() }
    // The app stays underneath, where neither taps nor the Tab key may reach it while the review is open.
    Box(Modifier.fillMaxSize().background(RecapColors.lavender).testTag("recap").pointerInput(Unit) {}
        .focusProperties { onExit = { if (open) cancelFocusChange() } }.focusRequester(focus).onKeyEvent {
            (it.type == KeyEventType.KeyDown && it.key == Key.Escape).also { escape -> if (escape) close() }
        }.focusable()) {
        if (current == null) return@Box
        if (content == null) EmptyRecap(year, current.years, choose, close)
        else key(year) { PlayingRecap(content, current, state, controller, choose, close) }
    }
}

@Composable
private fun PlayingRecap(content: RecapContent, loaded: LoadedRecap, state: AppState, controller: MusicController, choose: (Int) -> Unit, close: () -> Unit) {
    val pages = recapPages(content)
    val painter = rememberRecapPainter(content)
    val playback = rememberSaveable(pages.size, saver = RecapPlayback.saver(pages.lastIndex)) { RecapPlayback(pages.lastIndex) }
    var sharing by rememberSaveable { mutableStateOf<String?>(null) }
    var top by remember { mutableIntStateOf(0) }
    var actions by remember { mutableIntStateOf(0) }
    val edge = WindowInsets.systemBars.getBottom(LocalDensity.current)
    val page = pages[playback.index]
    val front = pages[playback.front]
    val last = playback.index == playback.last
    if (sharing == null) platformSystemBars(front.field.luminance() < .4f)
    val focus = remember { FocusRequester() }
    LaunchedEffect(sharing) { if (sharing == null) focus.requestFocus() }
    Box(Modifier.fillMaxSize().focusRequester(focus).onKeyEvent { event ->
        if (sharing == null) playback.press(event)
        else (event.type == KeyEventType.KeyDown && event.key == Key.Escape).also { if (it) sharing = null }
    }.focusable()) {
        Box(if (sharing == null) Modifier else Modifier.clearAndSetSemantics {}) {
            RecapPlayer(playback, pages, painter, active = sharing == null, top = top, bottom = if (last) actions else edge) {
                Column(Modifier.onSizeChanged { top = it.height }.windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout)
                    .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))) {
                    RecapProgress(playback, pages, Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp).height(3.dp))
                    RecapControls(content.recap.year, loaded.years, front, choose, close) {
                        RecapMusic(content, loaded.playable, state, controller, front)
                        RecapButton(AppIcon.SHARE, stringResource(Res.string.recap_share), front) { sharing = page.id }
                        RecapButton(if (playback.paused) AppIcon.PLAY else AppIcon.PAUSE,
                            stringResource(if (playback.paused) Res.string.recap_resume else Res.string.recap_pause), front) { playback.paused = !playback.paused }
                    }
                }
                if (last) RecapActions(content, painter, state, controller, close, Modifier.align(Alignment.BottomEnd).onSizeChanged { actions = it.height },
                    share = { sharing = page.id }, replay = { playback.open(0) })
            }
        }
        sharing?.let { id -> RecapShareScreen(content, painter, pages, id) { sharing = null } }
    }
}

private fun RecapPlayback.press(event: KeyEvent): Boolean {
    // With these held, the arrow keys skip and seek in the playing song.
    val modified = event.isCtrlPressed || event.isShiftPressed || event.isAltPressed
    if (event.type != KeyEventType.KeyDown || modified) return false
    when (event.key) {
        Key.DirectionRight -> turn(true)
        Key.DirectionLeft -> turn(false)
        Key.Spacebar -> paused = !paused
        else -> return false
    }
    return true
}

@Composable
private fun RecapControls(year: Int, years: List<Int>, page: RecapPage?, choose: (Int) -> Unit, close: () -> Unit, buttons: @Composable () -> Unit = {}) {
    val field = page?.field ?: RecapColors.lavender
    val ink = page?.ink ?: RecapColors.ink
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        var menu by remember { mutableStateOf(false) }
        Box {
            TextButton({ menu = true }, enabled = years.size > 1, colors = ButtonDefaults.textButtonColors(field, ink, field, ink)) {
                Text(year.toString(), fontFamily = recapTextFamily(), fontSize = 17.sp)
                if (years.size > 1) Icon(AppIcon.DOWN.vector, stringResource(Res.string.recap_choose_year), Modifier.size(20.dp))
            }
            DropdownMenu(menu, { menu = false }) {
                years.forEach { option -> AppMenuItem({ Text(option.toString()) }, { menu = false; choose(option) },
                    trailingIcon = if (option == year) ({ Icon(AppIcon.CHECK.vector, null) }) else null) }
            }
        }
        Spacer(Modifier.weight(1f))
        buttons()
        RecapButton(AppIcon.CLOSE, stringResource(Res.string.recap_close), page, close)
    }
}

/** A control on [page], backed by its color so it stays visible over whatever the page draws behind it. */
@Composable
private fun RecapButton(icon: AppIcon, label: String, page: RecapPage?, onClick: () -> Unit) = IconButton(onClick,
    colors = IconButtonDefaults.iconButtonColors((page?.field ?: RecapColors.lavender).copy(alpha = .8f), page?.ink ?: RecapColors.ink)) { Icon(icon.vector, label) }

/** Plays the year's top songs behind the pages, only once the user asks for it; the queue comes back when the review closes. */
@Composable
private fun RecapMusic(content: RecapContent, playable: List<String>, state: AppState, controller: MusicController, page: RecapPage) {
    if (playable.isEmpty()) return
    val name = stringResource(Res.string.recap_playlist_name, content.recap.year.toString())
    val started = state.queue.interlude
    val playing = started && state.playback.playWhenReady
    RecapButton(if (playing) AppIcon.VOLUME else AppIcon.MUTE, stringResource(if (playing) Res.string.recap_pause_songs else Res.string.recap_play_songs), page) {
        if (playing) controller.pause()
        else if (started && state.queue.contextName == name) controller.play()
        else controller.playInterlude(playable, name)
    }
}

@Composable
private fun RecapActions(content: RecapContent, painter: RecapPainter, state: AppState, controller: MusicController, close: () -> Unit, modifier: Modifier,
    share: () -> Unit, replay: () -> Unit) {
    val year = content.recap.year.toString()
    val name = stringResource(Res.string.recap_playlist_name, year)
    val description = stringResource(Res.string.recap_playlist_description, year)
    val saved = state.playlists.recapOf(content.recap.year)
    // The pages stay as they were opened, but the playlist takes only songs that are in the library now.
    val songs = remember(content, state.tracks, saved?.server?.serverId) { content.recap.playlistTrackIds(state.tracks, saved?.server?.serverId) }
    val current = saved != null && (songs.isEmpty() || saved.trackIds == songs)
    val navigate = LocalLibraryNavigate.current
    val scope = rememberCoroutineScope()
    Row(modifier.widthIn(max = 460.dp).windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
        .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 10.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        val padding = PaddingValues(horizontal = 12.dp)
        Button(share, Modifier.weight(1f).heightIn(min = 48.dp), contentPadding = padding,
            colors = ButtonDefaults.buttonColors(RecapColors.mint, RecapColors.ink)) { Text(stringResource(Res.string.recap_share), maxLines = 1) }
        if (current || songs.isNotEmpty()) Button({
            if (current) { close(); navigate(LibraryTab.PLAYLISTS, saved.id) }
            else scope.launch {
                val cover = try { renderRecapCover(content, painter).let { withContext(Dispatchers.Default) { encodePng(it) } } }
                    catch (error: Exception) { rethrowCancellation(error); null }
                controller.saveRecapPlaylist(content.recap, name, description, cover)
            }
        }, Modifier.weight(1.2f).heightIn(min = 48.dp), contentPadding = padding, colors = ButtonDefaults.buttonColors(RecapColors.lavender, RecapColors.ink)) {
            Text(stringResource(if (current) Res.string.recap_playlist_open else if (saved != null) Res.string.recap_playlist_update else Res.string.recap_playlist_save), maxLines = 1)
        }
        IconButton(replay, colors = IconButtonDefaults.iconButtonColors(Color.Transparent, RecapColors.paper)) {
            Icon(AppIcon.RESET.vector, stringResource(Res.string.recap_replay))
        }
    }
}

@Composable
private fun EmptyRecap(year: Int, years: List<Int>, choose: (Int) -> Unit, close: () -> Unit) {
    platformSystemBars(false)
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout))) {
        RecapControls(year, years, null, choose, close)
        Column(Modifier.weight(1f).fillMaxWidth().padding(32.dp), Arrangement.spacedBy(8.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
            Text(stringResource(Res.string.recap_empty, year.toString()), color = RecapColors.ink, fontFamily = recapTextFamily(), fontSize = 26.sp, lineHeight = 32.sp, textAlign = TextAlign.Center)
            Text(stringResource(Res.string.recap_empty_hint), color = RecapColors.ink, fontFamily = recapTextFamily(), fontSize = 16.sp, textAlign = TextAlign.Center)
        }
    }
}
