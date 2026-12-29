package me.d3sox.nevumi.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.ImageBitmap

/** A PNG file to share, such as "nevumi-2026-songs.png". */
internal class RecapImage(val name: String, val png: ByteArray)

/** Hands recap images to the platform: Android's share sheet, or the clipboard on desktop, which [copies] tells apart. */
internal interface RecapImageSharer {
    /** Whether [share] copies to the clipboard, which holds only one image. */
    val copies: Boolean
    suspend fun share(images: List<RecapImage>)
    /** Saves [images] as files; false when the user cancels. */
    suspend fun save(images: List<RecapImage>): Boolean
}

@Composable
internal expect fun rememberRecapImageSharer(): RecapImageSharer

internal expect fun encodePng(image: ImageBitmap): ByteArray
