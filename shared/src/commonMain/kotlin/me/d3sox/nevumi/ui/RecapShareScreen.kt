package me.d3sox.nevumi.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.back
import me.d3sox.nevumi.resources.recap_share
import me.d3sox.nevumi.resources.recap_share_chosen
import me.d3sox.nevumi.resources.recap_share_copied
import me.d3sox.nevumi.resources.recap_share_copy
import me.d3sox.nevumi.resources.recap_share_copy_one
import me.d3sox.nevumi.resources.recap_share_failed
import me.d3sox.nevumi.resources.recap_share_none
import me.d3sox.nevumi.resources.recap_share_save
import me.d3sox.nevumi.resources.recap_share_saved
import me.d3sox.nevumi.resources.recap_share_title
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/** Lets the user choose which [pages] to share as images; [opened] is the page they came from. */
@Composable
internal fun RecapShareScreen(content: RecapContent, painter: RecapPainter, pages: List<RecapPage>, opened: String, dismiss: () -> Unit) {
    var chosen by rememberSaveable { mutableStateOf(listOf(opened)) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val sharer = rememberRecapImageSharer()
    val scope = rememberCoroutineScope()
    val year = content.recap.year
    val grid = rememberLazyGridState(pages.indexOfFirst { it.id == opened }.coerceAtLeast(0))
    /** [done] says what to tell the user, if anything. */
    fun send(done: suspend (List<RecapImage>) -> String?) = scope.launch {
        busy = true
        message = null
        // The grid stays usable meanwhile, so later choices count for the next time.
        val sent = pages.filter { it.id in chosen }
        try {
            val complete = painter.withImages(content.loadCovers())
            val images = sent.map { page ->
                // Painting stays on this thread, so one page a frame; writing the file takes longest and does not have to.
                withFrameNanos { }
                val image = renderRecapImage(page, complete, year)
                RecapImage("nevumi-$year-${page.id}.png", withContext(Dispatchers.Default) { encodePng(image) })
            }
            message = done(images)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { message = error.message ?: getString(Res.string.recap_share_failed) }
        finally { busy = false }
    }
    PlatformBackHandler(dismiss)
    platformSystemBars(MaterialTheme.colorScheme.surface.luminance() < .4f)
    Surface(Modifier.fillMaxSize().testTag("recap-share")) {
        Column(Modifier.windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout))) {
            Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                AppIconButton(AppIcon.BACK, stringResource(Res.string.back), onClick = dismiss)
                Text(stringResource(Res.string.recap_share_title), Modifier.padding(start = 4.dp), style = MaterialTheme.typography.titleLarge)
            }
            LazyVerticalGrid(GridCells.Adaptive(148.dp), Modifier.weight(1f), grid, contentPadding = PaddingValues(16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(pages, key = { it.id }) { page ->
                    RecapPreview(page, painter, year, page.id in chosen) { message = null; chosen = if (it) chosen + page.id else chosen - page.id }
                }
            }
            RecapShareActions(sharer.copies, chosen.size, busy, message, Modifier.align(Alignment.CenterHorizontally),
                save = { send { if (sharer.save(it)) getPluralString(Res.plurals.recap_share_saved, it.size, it.size) else null } },
                share = { send { sharer.share(it); if (sharer.copies) getString(Res.string.recap_share_copied) else null } })
        }
    }
}

/** What to do with the [chosen] number of pages. With [copies], sharing puts a single one on the clipboard. */
@Composable
private fun RecapShareActions(copies: Boolean, chosen: Int, busy: Boolean, message: String?, modifier: Modifier, save: () -> Unit, share: () -> Unit) {
    val hint = when {
        chosen == 0 -> stringResource(Res.string.recap_share_none)
        copies && chosen > 1 -> stringResource(Res.string.recap_share_copy_one)
        else -> pluralStringResource(Res.plurals.recap_share_chosen, chosen, chosen)
    }
    val ready = chosen > 0 && !busy
    Column(modifier.widthIn(max = 560.dp).padding(16.dp), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
        Text(message ?: hint, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            PageAction(stringResource(Res.string.recap_share_save), AppIcon.SAVE, ready, Modifier.weight(1f), secondary = true, onClick = save)
            PageAction(stringResource(if (copies) Res.string.recap_share_copy else Res.string.recap_share), if (copies) AppIcon.DUPLICATES else AppIcon.SHARE,
                ready && (!copies || chosen == 1), Modifier.weight(1f), loading = busy, onClick = share)
        }
    }
}

@Composable
private fun RecapPreview(page: RecapPage, painter: RecapPainter, year: Int, chosen: Boolean, choose: (Boolean) -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    val colors = MaterialTheme.colorScheme
    Box(Modifier.aspectRatio(9 / 16f).clip(shape).toggleable(chosen, role = Role.Checkbox, onValueChange = choose).semantics { contentDescription = page.description }) {
        Canvas(Modifier.fillMaxSize()) { paintRecapImage(page, painter, year) }
        if (chosen) {
            Box(Modifier.fillMaxSize().border(4.dp, colors.primary, shape))
            Surface(Modifier.align(Alignment.BottomEnd).padding(10.dp).size(32.dp), CircleShape, colors.primary, colors.onPrimary) {
                Icon(AppIcon.CHECK.vector, null, Modifier.padding(6.dp))
            }
        }
    }
}
