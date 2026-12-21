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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.soundcloud.ScGateDestination
import me.d3sox.nevumi.soundcloud.ScGateFormat
import me.d3sox.nevumi.soundcloud.ScGateTagChoice
import me.d3sox.nevumi.soundcloud.ScGateTags
import me.d3sox.nevumi.soundcloud.SoundCloudJob
import me.d3sox.nevumi.soundcloud.SoundCloudTagReview
import me.d3sox.nevumi.soundcloud.taggedFileName
import me.d3sox.nevumi.soundcloud.withoutPromo
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.album
import me.d3sox.nevumi.resources.artist
import me.d3sox.nevumi.resources.sources_change_cover
import me.d3sox.nevumi.resources.sources_check_the_tags
import me.d3sox.nevumi.resources.sources_chosen_cover
import me.d3sox.nevumi.resources.sources_copy_album_into_form
import me.d3sox.nevumi.resources.sources_copy_artist_into_form
import me.d3sox.nevumi.resources.sources_copy_cover_into_form
import me.d3sox.nevumi.resources.sources_copy_genre_into_form
import me.d3sox.nevumi.resources.sources_copy_title_into_form
import me.d3sox.nevumi.resources.sources_cover_in_file
import me.d3sox.nevumi.resources.sources_file_cover_unavailable
import me.d3sox.nevumi.resources.sources_genre
import me.d3sox.nevumi.resources.sources_keep_file_tags
import me.d3sox.nevumi.resources.sources_lossy_flac_hint
import me.d3sox.nevumi.resources.sources_name_file_artist_title
import me.d3sox.nevumi.resources.sources_choose_image
import me.d3sox.nevumi.resources.sources_clean_up_tags
import me.d3sox.nevumi.resources.sources_in_file
import me.d3sox.nevumi.resources.sources_tags_heading
import me.d3sox.nevumi.resources.sources_undo_cleanup
import me.d3sox.nevumi.resources.sources_reset_album_to_original
import me.d3sox.nevumi.resources.sources_reset_artist_to_original
import me.d3sox.nevumi.resources.sources_reset_cover
import me.d3sox.nevumi.resources.sources_reset_genre_to_original
import me.d3sox.nevumi.resources.sources_reset_title_to_original
import me.d3sox.nevumi.resources.sources_selected_image_unavailable
import me.d3sox.nevumi.resources.sources_song_cover
import me.d3sox.nevumi.resources.sources_tags_intro_device
import me.d3sox.nevumi.resources.sources_tags_intro_server
import me.d3sox.nevumi.resources.sources_write_tags
import me.d3sox.nevumi.resources.sources_write_tags_failed
import me.d3sox.nevumi.resources.title
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

private enum class TagField(val label: StringResource, val copy: StringResource, val reset: StringResource) {
    TITLE(Res.string.title, Res.string.sources_copy_title_into_form, Res.string.sources_reset_title_to_original),
    ARTIST(Res.string.artist, Res.string.sources_copy_artist_into_form, Res.string.sources_reset_artist_to_original),
    ALBUM(Res.string.album, Res.string.sources_copy_album_into_form, Res.string.sources_reset_album_to_original),
    GENRE(Res.string.sources_genre, Res.string.sources_copy_genre_into_form, Res.string.sources_reset_genre_to_original);

    fun of(tags: ScGateTags) = when (this) { TITLE -> tags.title; ARTIST -> tags.artist; ALBUM -> tags.album; GENRE -> tags.genre }
    fun set(tags: ScGateTags, value: String) = when (this) {
        TITLE -> tags.copy(title = value); ARTIST -> tags.copy(artist = value); ALBUM -> tags.copy(album = value); GENRE -> tags.copy(genre = value)
    }
}

/**
 * What the tag editor offers for one download: the [original] tags, the tags and cover the downloaded file already has,
 * and how to load covers and save the choice. SoundCloud and YouTube downloads each describe theirs.
 */
internal class DownloadTagReview(val key: String, val intro: String, val original: ScGateTags, val hint: String? = null,
    val fileTags: ScGateTags? = null, val cover: Boolean = false, val fileCover: Boolean = false, val fileSize: Long? = null,
    val fileName: (artistTitle: Boolean, tags: ScGateTags) -> String,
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
        fileName = { artistTitle, tags -> taggedFileName(review.fileName, job.format, artistTitle, tags, review.losslessSource) },
        loadCover = { fromFile -> controller.soundCloudCover(job.id, fromFile) },
        finish = { choice -> controller.finishSoundCloudTags(job.id, choice) }), dismiss)
}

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
    // Promo text like [FREE DL] is almost never wanted, so the form starts without it, like in sc-gate-dl's web interface.
    val cleanedOriginal = remember(review.key) { original.withoutPromo() }
    var tags by remember(review.key) { mutableStateOf(cleanedOriginal) }
    // The tags before and after the last cleanup, which can be undone while the form still shows its result.
    var cleanup by remember(review.key) { mutableStateOf(if (cleanedOriginal != original) original to cleanedOriginal else null) }
    var artistTitle by remember(review.key) { mutableStateOf(true) }
    var cover by remember(review.key) { mutableStateOf<ByteArray?>(null) }
    var coverChoice by remember(review.key) { mutableStateOf(CoverChoice.SONG) }
    var coverMenu by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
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
    val imageUnavailable = stringResource(Res.string.sources_selected_image_unavailable)
    val written = ScGateTags(tags.title.trim(), tags.artist.trim(), tags.album.trim(), tags.genre.trim())
    val fileTags = review.fileTags
    fun run(fallback: String, operation: suspend () -> Unit) {
        busy = true; error = null
        scope.launch {
            try { operation() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: fallback }
            finally { busy = false }
        }
    }
    fun finish(keepFileTags: Boolean) = run(writeFailed) {
        review.finish(ScGateTagChoice(written, keepFileTags, artistTitle, cover.takeUnless { keepFileTags }))
        dismiss()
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
        OutlinedTextField(value, { tags = field.set(tags, it) }, modifier, label = { Text(stringResource(field.label)) }, singleLine = true,
            enabled = !busy, trailingIcon = if (value == default) null else ({
                AppIconButton(AppIcon.RESET, resetDescription, enabled = !busy) { tags = field.set(tags, default) }
            }), supportingText = inFile?.let { ({
                Row(Modifier.clickable(enabled = !busy, onClickLabel = copyDescription, role = Role.Button) { tags = field.set(tags, inFile) },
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
                        ActionButton(stringResource(Res.string.sources_change_cover), AppIcon.ARTWORK_COLORS, enabled = !busy, style = ActionStyle.OUTLINED) {
                            coverMenu = true
                        }
                        DropdownMenu(coverMenu, { coverMenu = false }) {
                            DropdownMenuItem(text = { Text(stringResource(Res.string.sources_choose_image)) },
                                leadingIcon = { Icon(AppIcon.ARTWORK_COLORS.vector, null) }, onClick = {
                                    coverMenu = false
                                    scope.launch {
                                        try { picker.pick()?.let { cover = it; coverChoice = CoverChoice.CHOSEN } }
                                        catch (cancelled: CancellationException) { throw cancelled }
                                        catch (failure: Exception) { error = failure.message ?: imageUnavailable }
                                    }
                                })
                            if (review.fileCover && coverChoice != CoverChoice.FILE) DropdownMenuItem(text = { Text(stringResource(Res.string.sources_copy_cover_into_form)) },
                                leadingIcon = { CoverThumbnail(fileCover, 24, stringResource(Res.string.sources_cover_in_file), corner = 4) }, onClick = {
                                    coverMenu = false
                                    run(fileCoverUnavailable) { review.loadCover(true)?.let { cover = it; coverChoice = CoverChoice.FILE } }
                                })
                            if (cover != null) DropdownMenuItem(text = { Text(stringResource(Res.string.sources_reset_cover)) },
                                leadingIcon = { Icon(AppIcon.RESET.vector, null) }, onClick = {
                                    coverMenu = false; cover = null; coverChoice = CoverChoice.SONG
                                })
                        }
                    }
                }
            }
            val undoable = cleanup?.takeIf { it.second == tags }
            val cleaned = tags.withoutPromo()
            // The heading keeps the cleanup action in one place, whether it cleans or undoes.
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(Res.string.sources_tags_heading), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                if (undoable != null) TextButton({ tags = undoable.first; cleanup = null }, enabled = !busy) {
                    Icon(AppIcon.UNDO.vector, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(stringResource(Res.string.sources_undo_cleanup))
                } else if (cleaned != tags) TextButton({ cleanup = tags to cleaned; tags = cleaned }, enabled = !busy) {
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
                    review.fileName(artistTitle, written).takeIf { it.isNotEmpty() }?.let { name ->
                        Text(review.fileSize?.let { size -> "$name · ${mebibytes(size)}" } ?: name, style = MaterialTheme.typography.bodyMedium, color = muted)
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
