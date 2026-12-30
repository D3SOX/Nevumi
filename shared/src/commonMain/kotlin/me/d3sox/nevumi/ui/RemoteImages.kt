package me.d3sox.nevumi.ui

import androidx.compose.runtime.*
import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val MAX_BYTES = 32L * 1024 * 1024

// Images of SoundCloud, YouTube and releases, so scrolling back or returning to a page does not fetch them again. Null marks a missing one.
private val remoteImages = mutableMapOf<String, ImageBitmap?>()

/** Removes the oldest images until the rest take at most [maxBytes]. */
internal fun <K, V : ImageBitmap?> MutableMap<K, V>.dropOldest(maxBytes: Long) {
    // Also counts something for the entry, so missing images do not pile up.
    fun ImageBitmap?.bytes() = 1_024L + if (this == null) 0L else width.toLong() * height * 4
    var bytes = values.sumOf { it.bytes() }
    val oldest = entries.iterator()
    while (bytes > maxBytes && oldest.hasNext()) {
        bytes -= oldest.next().value.bytes()
        oldest.remove()
    }
}

/**
 * The image [key] names, at most [maxDimension] pixels wide or high once decoded. [load] returns null when there is none, which is
 * remembered; a failed download is tried again the next time the image shows.
 */
@Composable
internal fun rememberRemoteImage(key: String?, maxDimension: Int, load: suspend () -> ByteArray?): ArtworkImage {
    fun known() = key?.let(remoteImages::get).let { ArtworkImage(it, it == null && key != null && key !in remoteImages) }
    val image by produceState(known(), key) {
        // A reused row or card keeps the previous image until it learns this one's.
        value = known()
        if (key == null) return@produceState
        try {
            val shown = if (key in remoteImages) remoteImages.remove(key) else load()?.let { withContext(Dispatchers.Default) { decodeArtwork(it, maxDimension) } }
            // The image shown last is dropped last.
            remoteImages.remove(key)
            remoteImages[key] = shown
            remoteImages.dropOldest(MAX_BYTES)
            value = ArtworkImage(shown, loading = false)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { value = ArtworkImage(null, loading = false) }
    }
    return image
}
