package me.d3sox.nevumi.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.soundcloud.ScGateFeedLogin
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.sources_soundcloud_feed_account
import me.d3sox.nevumi.resources.sources_soundcloud_feed_own_account
import me.d3sox.nevumi.resources.sources_soundcloud_feed_sign_in
import me.d3sox.nevumi.resources.sources_soundcloud_feed_sign_in_again
import me.d3sox.nevumi.resources.sources_soundcloud_feed_sign_in_failed
import me.d3sox.nevumi.resources.sources_soundcloud_feed_signed_in
import me.d3sox.nevumi.resources.sources_soundcloud_feed_signed_out
import me.d3sox.nevumi.resources.sources_soundcloud_feed_signing_in
import me.d3sox.nevumi.resources.sources_soundcloud_feed_signing_in_viewer
import org.jetbrains.compose.resources.stringResource

/** The sign-in of the listener's own account, which runs in a browser on sc-gate-dl's machine. */
private class FeedSignIn(private val controller: MusicController, private val failed: String) {
    enum class Progress { IN_VIEWER, ON_COMPUTER }
    var login by mutableStateOf<ScGateFeedLogin?>(null)
        private set
    /** Where to finish the open sign-in, or null without one. */
    var progress by mutableStateOf<Progress?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    val signedIn: Boolean get() = login?.signedIn == true
    val busy: Boolean get() = progress != null || login == null && error == null

    /** Loads the account, and waits for a sign-in opened before the page closed or on another device. */
    suspend fun load() = attempt {
        val current = controller.soundCloudController.feedLogin()
        login = current
        if (current.signingIn) { progress = Progress.ON_COMPUTER; await() }
    }

    suspend fun start(open: (viewer: String) -> Unit) = attempt {
        progress = Progress.ON_COMPUTER
        controller.soundCloudController.signInToFeed()?.let { viewer -> progress = Progress.IN_VIEWER; open(viewer) }
        await()
    }

    private suspend fun await() {
        val result = controller.soundCloudController.awaitFeedSignIn()
        login = result
        if (!result.signedIn) error = result.error ?: failed
    }

    private suspend fun attempt(operation: suspend () -> Unit) {
        error = null
        try { operation() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message ?: failed }
        finally { progress = null }
    }
}

@Composable
private fun FeedSignIn.description(): String = when (progress) {
    FeedSignIn.Progress.IN_VIEWER -> stringResource(Res.string.sources_soundcloud_feed_signing_in_viewer)
    FeedSignIn.Progress.ON_COMPUTER -> stringResource(Res.string.sources_soundcloud_feed_signing_in)
    null -> if (!signedIn) stringResource(Res.string.sources_soundcloud_feed_signed_out)
        else login?.account?.let { stringResource(Res.string.sources_soundcloud_feed_account, it) } ?: stringResource(Res.string.sources_soundcloud_feed_signed_in)
}

/** The listener's own SoundCloud account on sc-gate-dl. */
@Composable
internal fun SoundCloudFeedAccount(controller: MusicController, enabled: Boolean = true) {
    val browser = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val failed = stringResource(Res.string.sources_soundcloud_feed_sign_in_failed)
    val signIn = remember { FeedSignIn(controller, failed) }
    LaunchedEffect(Unit) { signIn.load() }
    SettingsCard(AppIcon.CLOUD) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(Res.string.sources_soundcloud_feed_own_account), style = MaterialTheme.typography.titleMedium)
            Text(signIn.description(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            signIn.error?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
            if (signIn.busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
            ActionButton(stringResource(if (signIn.signedIn) Res.string.sources_soundcloud_feed_sign_in_again else Res.string.sources_soundcloud_feed_sign_in),
                AppIcon.CLOUD, enabled = enabled && signIn.progress == null, style = if (signIn.signedIn) ActionStyle.OUTLINED else ActionStyle.TONAL) {
                scope.launch { signIn.start(browser::openUri) }
            }
        }
    }
}
