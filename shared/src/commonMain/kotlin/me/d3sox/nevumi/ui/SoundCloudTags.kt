package me.d3sox.nevumi.ui

import androidx.compose.foundation.Image
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.soundcloud.ScGateDestination
import me.d3sox.nevumi.soundcloud.ScGateFormat
import me.d3sox.nevumi.soundcloud.ScGateTagChoice
import me.d3sox.nevumi.soundcloud.ScGateTagPreview
import me.d3sox.nevumi.soundcloud.ScGateTags
import me.d3sox.nevumi.soundcloud.SoundCloudJob
import me.d3sox.nevumi.soundcloud.SoundCloudTagReview
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

private enum class TagField(val label: StringResource, val copy: StringResource, val reset: StringResource) {
    TITLE(Res.string.title, Res.string.sources_copy_title_into_form, Res.string.sources_reset_title_to_original),
    ARTIST(Res.string.artist, Res.string.sources_copy_artist_into_form, Res.string.sources_reset_artist_to_original),
    ALBUM(Res.string.album, Res.string.sources_copy_album_into_form, Res.string.sources_reset_album_to_original),
    GENRE(Res.string.genre, Res.string.sources_copy_genre_into_form, Res.string.sources_reset_genre_to_original);

    fun of(tags: ScGateTags) = when (this) { TITLE -> tags.title; ARTIST -> tags.artist; ALBUM -> tags.album; GENRE -> tags.genre }
    fun set(tags: ScGateTags, value: String) = when (this) {
        TITLE -> tags.copy(title = value); ARTIST -> tags.copy(artist = value); ALBUM -> tags.copy(album = value); GENRE -> tags.copy(genre = value)
    }
}

/**
 * What the tag editor offers for one download: the [original] tags, the tags and cover the downloaded file already has,
 * and how to load covers and save the choice. SoundCloud and YouTube downloads each describe theirs: sc-gate-dl cleans up the
 * tags and names the file with [preview], unless it is too old and the answer is null, and Nevumi
 * names YouTube downloads itself with [fileName].
 */
internal class DownloadTagReview(val key: String, val intro: String, val original: ScGateTags, val hint: String? = null,
    val fileTags: ScGateTags? = null, val cover: Boolean = false, val fileCover: Boolean = false, val fileSize: Long? = null,
    val fileName: ((artistTitle: Boolean, tags: ScGateTags) -> String)? = null,
    val preview: (suspend (ScGateTagChoice) -> ScGateTagPreview?)? = null,
    val loadCover: suspend (fromFile: Boolean) -> ByteArray?,
    val finish: suspend (ScGateTagChoice) -> Unit)

/** The server's or the file's cover, [ArtworkImage.loading] until it is fetched and decoded. */
@Composable
private fun rememberCover(review: DownloadTagReview, available: Boolean, fromFile: Boolean): ArtworkImage {
    val cover by produceState(ArtworkImage(null, loading = available), review.key, available) {
        // A new review or cover starts loading again instead of showing the previous one.
        value = ArtworkImage(null, loading = available)
        if (!available) return@produceState
        value = ArtworkImage(try {
            review.loadCover(fromFile)?.let { withContext(Dispatchers.Default) { decodeArtwork(it, 512) } }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }, loading = false)
    }
    return cover
}

/** Checks the tags of a downloaded SoundCloud song before sc-gate-dl saves it, with the same choices as sc-gate-dl's web interface. */
@Composable
internal fun SoundCloudTagEditor(job: SoundCloudJob, controller: MusicController, dismiss: () -> Unit) {
    val review = job.review ?: SoundCloudTagReview(ScGateTags(job.track.title, job.track.artist))
    DownloadTagEditor(DownloadTagReview(job.id, stringResource(if (job.destination == ScGateDestination.LIBRARY) Res.string.sources_tags_intro_server
            else Res.string.sources_tags_intro_device, job.track.title), review.tags,
        hint = if (job.format == ScGateFormat.FLAC && review.losslessSource == false) stringResource(Res.string.sources_lossy_flac_hint) else null,
        fileTags = review.fileTags, cover = review.cover, fileCover = review.fileCover, fileSize = review.fileSize,
        preview = { choice -> controller.previewSoundCloudTags(job.id, choice) },
        loadCover = { fromFile -> controller.soundCloudCover(job.id, fromFile) },
        finish = { choice -> controller.finishSoundCloudTags(job.id, choice) }), dismiss)
}

/** How long the form waits after an edit before it asks sc-gate-dl about the tags. */
private const val PREVIEW_PAUSE_MS = 400L

/** What [answer] says about the form with [tags] and [artistTitle]. */
private class TagPreview(val tags: ScGateTags, val artistTitle: Boolean, val answer: ScGateTagPreview)

/** Where the cover in the form comes from. */
private enum class CoverChoice(val label: StringResource) {
    SONG(Res.string.sources_song_cover), FILE(Res.string.sources_cover_in_file), CHOSEN(Res.string.sources_chosen_cover)
}

/**
 * Checks a download's tags and cover before it is saved. Everything that comes and goes keeps its place, such as the cleanup
 * action in the heading and the file's own tags under their fields, so the form does not jump while it is edited.
 */
@Composable
internal fun DownloadTagEditor(review: DownloadTagReview, dismiss: () -> Unit) {
    val original = review.original
    var tags by remember(review.key) { mutableStateOf(original) }
    // The tags before and after the last cleanup, which can be undone while the form still shows its result.
    var cleanup by remember(review.key) { mutableStateOf<Pair<ScGateTags, ScGateTags>?>(null) }
    var artistTitle by remember(review.key) { mutableStateOf(true) }
    var edited by remember(review.key) { mutableStateOf(false) }
    // Only these are removed from the file. It keeps its own for tags that were empty from the start or since the first cleanup.
    var emptied by remember(review.key) { mutableStateOf(emptySet<TagField>()) }
    var preview by remember(review.key) { mutableStateOf<TagPreview?>(null) }
    // Keeps the space of the file name while there is no current one. Null when sc-gate-dl never sent one.
    var lastFileName by remember(review.key) { mutableStateOf<String?>("") }
    var outdated by remember(review.key) { mutableStateOf(false) }
    var cover by remember(review.key) { mutableStateOf<ByteArray?>(null) }
    var coverChoice by remember(review.key) { mutableStateOf(CoverChoice.SONG) }
    var coverMenu by remember { mutableStateOf(false) }
    val action = rememberBusyAction()
    val busy by action::busy
    var error by action::error
    val picker = LocalArtworkPicker.current
    val scope = rememberCoroutineScope()
    val serverCover = rememberCover(review, review.cover, fromFile = false)
    val fileCover = rememberCover(review, review.fileCover, fromFile = true)
    val chosenCover by produceState(ArtworkImage(null, loading = cover != null), cover) {
        value = ArtworkImage(null, loading = cover != null)
        value = ArtworkImage(cover?.let { withContext(Dispatchers.Default) { decodeArtwork(it, 512) } }, loading = false)
    }
    val writeFailed = stringResource(Res.string.sources_write_tags_failed)
    val fileCoverUnavailable = stringResource(Res.string.sources_file_cover_unavailable)
    val imageUnavailable = stringResource(Res.string.selected_image_unavailable)
    val written = ScGateTags(tags.title.trim(), tags.artist.trim(), tags.album.trim(), tags.genre.trim())
    val fileTags = review.fileTags
    fun edit(changed: ScGateTags) {
        emptied = TagField.entries.filterTo(mutableSetOf()) { it.of(changed).isBlank() && (it in emptied || it.of(tags).isNotBlank()) }
        edited = true; tags = changed
    }
    fun choice(keepFileTags: Boolean = false) = ScGateTagChoice(written, keepFileTags, artistTitle, cover.takeUnless { keepFileTags },
        emptied = emptied.mapTo(mutableSetOf()) { it.name.lowercase() })
    val currentPreview = preview?.takeIf { it.tags == written && it.artistTitle == artistTitle }?.answer
    // A change cancels the request for the tags before it.
    review.preview?.let { ask ->
        LaunchedEffect(review.key, written, artistTitle) {
            if (currentPreview != null || outdated) return@LaunchedEffect
            // The first answers, for the original tags and then for the cleaned ones, should not wait.
            if (edited || preview?.artistTitle == !artistTitle) delay(PREVIEW_PAUSE_MS)
            // The choice can change before the answer arrives.
            val asked = artistTitle
            val answer = try { ask(choice()) }
                catch (cancelled: CancellationException) { throw cancelled }
                // The tags can be checked and written without the preview.
                catch (_: Exception) {
                    if (lastFileName.isNullOrEmpty()) lastFileName = null
                    return@LaunchedEffect
                }
            if (answer == null) { outdated = true; return@LaunchedEffect }
            preview = TagPreview(written, asked, answer)
            lastFileName = answer.fileName
            // Promo text like [FREE DL] is almost never wanted, so an untouched form starts without it, like in sc-gate-dl's web interface.
            if (!edited && cleanup == null && answer.cleaned != written) {
                cleanup = tags to answer.cleaned
                tags = answer.cleaned
            }
        }
    }
    fun finish(keepFileTags: Boolean) {
        // The tags being written stay in the form, even when an answer arrives now.
        edited = true
        val choice = choice(keepFileTags)
        action.run(writeFailed) { review.finish(choice); dismiss() }
    }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    // Registered after the page's back gesture, so a save in progress keeps the editor open.
    if (busy) PlatformBackHandler {}
    @Composable fun Field(field: TagField, modifier: Modifier) {
        val value = field.of(tags)
        val default = field.of(original)
        // The file's own tag, where it differs from sc-gate-dl's. It stays while the form changes, so it can always be copied back.
        val inFile = fileTags?.let { field.of(it).trim() }?.takeIf { it.isNotEmpty() && it != default.trim() }
        val resetDescription = stringResource(field.reset)
        val copyDescription = stringResource(field.copy)
        OutlinedTextField(value, { edit(field.set(tags, it)) }, modifier, label = { Text(stringResource(field.label)) }, singleLine = true,
            enabled = !busy, trailingIcon = if (value == default) null else ({
                AppIconButton(AppIcon.RESET, resetDescription, enabled = !busy) { edit(field.set(tags, default)); emptied -= field }
            }), supportingText = inFile?.let { ({
                Row(Modifier.clickable(enabled = !busy, onClickLabel = copyDescription, role = Role.Button) { edit(field.set(tags, inFile)) },
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(AppIcon.COPY.vector, null, Modifier.size(14.dp))
                    Text(stringResource(Res.string.sources_in_file, inFile), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }) })
    }
    SettingsScreen(onDismissRequest = { if (!busy) dismiss() }, title = { Text(stringResource(Res.string.sources_check_the_tags)) }, text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(review.intro, color = muted)
            review.hint?.let { Text(it, color = muted) }
            Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                CoverThumbnail(if (cover != null) chosenCover else serverCover, 96, stringResource(coverChoice.label))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(coverChoice.label), style = MaterialTheme.typography.titleSmall)
                    Box {
                        ActionButton(stringResource(Res.string.change_cover), AppIcon.ARTWORK_COLORS, enabled = !busy, style = ActionStyle.OUTLINED) {
                            coverMenu = true
                        }
                        DropdownMenu(coverMenu, { coverMenu = false }) {
                            AppMenuItem(stringResource(Res.string.sources_choose_image), AppIcon.ARTWORK_COLORS) {
                                coverMenu = false
                                scope.launch {
                                    try { picker.pick()?.let { cover = it; coverChoice = CoverChoice.CHOSEN } }
                                    catch (cancelled: CancellationException) { throw cancelled }
                                    catch (failure: Exception) { error = failure.message ?: imageUnavailable }
                                }
                            }
                            if (review.fileCover && coverChoice != CoverChoice.FILE) AppMenuItem(text = { Text(stringResource(Res.string.sources_copy_cover_into_form)) },
                                leadingIcon = { CoverThumbnail(fileCover, 24, stringResource(Res.string.sources_cover_in_file), corner = 4) }, onClick = {
                                    coverMenu = false
                                    action.run(fileCoverUnavailable) { review.loadCover(true)?.let { cover = it; coverChoice = CoverChoice.FILE } }
                                })
                            if (cover != null) AppMenuItem(stringResource(Res.string.sources_reset_cover), AppIcon.RESET) {
                                coverMenu = false; cover = null; coverChoice = CoverChoice.SONG
                            }
                        }
                    }
                }
            }
            val undoable = cleanup?.takeIf { it.second == tags }
            val cleaned = currentPreview?.cleaned?.takeIf { it != written }
            // The heading keeps the cleanup action in one place, whether it cleans or undoes.
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(Res.string.sources_tags_heading), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                if (undoable != null) TextButton({ edit(undoable.first); cleanup = null }, enabled = !busy) {
                    Icon(AppIcon.UNDO.vector, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(stringResource(Res.string.sources_undo_cleanup))
                } else if (cleaned != null) TextButton({ cleanup = tags to cleaned; edit(cleaned) }, enabled = !busy) {
                    Icon(AppIcon.CLEAN_UP.vector, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(stringResource(Res.string.sources_clean_up_tags))
                }
            }
            Field(TagField.TITLE, Modifier.fillMaxWidth())
            Field(TagField.ARTIST, Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Field(TagField.ALBUM, Modifier.weight(1f))
                Field(TagField.GENRE, Modifier.weight(1f))
            }
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(artistTitle, enabled = !busy, role = Role.Checkbox) { artistTitle = it },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Checkbox(artistTitle, null, enabled = !busy)
                Column {
                    Text(stringResource(Res.string.sources_name_file_artist_title))
                    val current = review.fileName?.invoke(artistTitle, written) ?: currentPreview?.fileName
                    if (outdated) Text(stringResource(Res.string.sources_update_for_cleanup), style = MaterialTheme.typography.bodyMedium, color = muted)
                    else (current ?: lastFileName)?.let { name ->
                        Text(review.fileSize?.let { size -> "$name · ${mebibytes(size)}" } ?: name,
                            if (current == null) Modifier.alpha(0f).clearAndSetSemantics {} else Modifier,
                            style = MaterialTheme.typography.bodyMedium, color = muted)
                    }
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }, confirmButton = {
        PageAction(stringResource(Res.string.sources_write_tags), enabled = !busy, loading = busy) { finish(keepFileTags = false) }
    }, dismissButton = if (fileTags != null || review.fileCover) ({
        PageAction(stringResource(Res.string.sources_keep_file_tags), AppIcon.TAGS, enabled = !busy, secondary = true) { finish(keepFileTags = true) }
    }) else null, busy = busy)
}

@Composable
private fun CoverThumbnail(artwork: ArtworkImage, size: Int, description: String, corner: Int = 12) {
    Surface(Modifier.size(size.dp), color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(corner.dp)) {
        artwork.image?.let { Image(it, description, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            ?: ArtworkPlaceholder(artwork.loading, AppIcon.ALBUM, null, Modifier)
    }
}
