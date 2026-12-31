package me.d3sox.nevumi.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.stringResource

/** The playing song's lyrics over Now Playing, lit by its cover. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LyricsSheet(state: AppState, controller: MusicController, current: Track, requested: Boolean, buffering: Boolean, dismiss: () -> Unit) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    AppBottomSheet(onDismissRequest = dismiss, sheetState = sheet) {
        Box(Modifier.fillMaxWidth().fillMaxHeight(.94f)) {
            // The glow is drawn at almost three times this size, so it reaches over the whole width.
            Box(Modifier.align(Alignment.TopCenter).fillMaxWidth(.4f).height(200.dp)) { PlayerArtworkGlow(state.artwork[current.id], .5f) }
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Surface(Modifier.size(56.dp).clip(RoundedCornerShape(12.dp)), color = MaterialTheme.colorScheme.secondaryContainer) {
                        MusicArtwork(state, current.id)
                    }
                    Column(Modifier.weight(1f).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        PlayerMarquee(current.metadata.title, MaterialTheme.typography.titleMedium)
                        PlayerMarquee(artistLine(current, state), MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton({ controller.togglePlayback() }) { PlayPauseIcon(requested, buffering, 28.dp) }
                    AppIconButton(AppIcon.CLOSE, stringResource(Res.string.lyrics_close)) {
                        scope.launch { sheet.hide() }.invokeOnCompletion { dismiss() }
                    }
                }
                LyricsPanel(state, controller, Modifier.weight(1f).fillMaxWidth())
            }
        }
    }
}
