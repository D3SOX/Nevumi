package me.d3sox.nevumi.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalUriHandler
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.stringResource

/** Hands a link to the platform: Android's share sheet, or the clipboard on desktop, which [copies] tells apart. */
internal interface LinkSharer {
    val copies: Boolean
    fun share(title: String, url: String)
}

@Composable
internal expect fun rememberLinkSharer(): LinkSharer

/** Opens links in the browser, and shows an error where no app can open them. */
@Composable
internal fun rememberLinkOpener(controller: MusicController): (String) -> Unit {
    val browser = LocalUriHandler.current
    val failed = stringResource(Res.string.open_link_failed)
    return { url -> try { browser.openUri(url) } catch (_: Exception) { controller.showError(failed) } }
}
