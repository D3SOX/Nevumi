package me.d3sox.nevumi.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.back
import me.d3sox.nevumi.resources.settings_search_settings
import org.jetbrains.compose.resources.stringResource

@Composable
internal expect fun PlatformBackHandler(onBack: () -> Unit)

@Composable
internal expect fun PlatformPredictiveBackHandler(enabled: Boolean, onStarted: (fromRightEdge: Boolean) -> Unit,
    onProgress: (Float) -> Unit, onCancelled: () -> Unit, onBack: () -> Unit)

/** Opens Settings search. Pages shown inside Settings provide it, so each of them offers search in its top bar. */
internal val LocalOpenSettingsSearch = compositionLocalOf<(() -> Unit)?> { null }

/**
 * Whether the open Settings page is in the middle of a change, such as connecting to a server. Its work belongs to the page,
 * so while it runs, search and the overview beside it stay put instead of leaving the page, as its own Back button does.
 */
internal class SettingsNavigationLock {
    // Each screen counts on its own, so a screen composed only for a back preview cannot clear the busy page's claim.
    private val owners = mutableStateListOf<Any>()
    val busy: Boolean get() = owners.isNotEmpty()
    fun hold(owner: Any, busy: Boolean) { if (!busy) owners.remove(owner) else if (owner !in owners) owners.add(owner) }
}
internal val LocalSettingsNavigationLock = staticCompositionLocalOf<SettingsNavigationLock?> { null }

/** Settings pages keep a readable line length in wide windows instead of stretching rows across them. */
internal val SettingsPageMaxWidth = 760.dp

@Composable
internal fun SettingsScreen(onDismissRequest: () -> Unit, title: @Composable () -> Unit,
    text: @Composable () -> Unit, confirmButton: (@Composable () -> Unit)? = null,
    dismissButton: (@Composable () -> Unit)? = null, actions: (@Composable () -> Unit)? = null, busy: Boolean = false) {
    if (!LocalPageBackHandled.current) PlatformBackHandler(onDismissRequest)
    val search = LocalOpenSettingsSearch.current
    val lock = LocalSettingsNavigationLock.current
    val owner = remember { Any() }
    if (lock != null) DisposableEffect(lock, busy) {
        lock.hold(owner, busy)
        onDispose { lock.hold(owner, false) }
    }
    Surface(Modifier.fillMaxSize().testTag("settings-page").onPreviewKeyEvent {
        if (it.key == Key.Escape && it.type == KeyEventType.KeyUp) { onDismissRequest(); true } else false
    }) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = SettingsPageMaxWidth).fillMaxSize().imePadding()) {
            Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                AppIconButton(AppIcon.BACK, stringResource(Res.string.back), onClick = onDismissRequest)
                Box(Modifier.weight(1f)) { ProvideTextStyle(MaterialTheme.typography.titleLarge) { title() } }
                if (search != null) AppIconButton(AppIcon.SEARCH, stringResource(Res.string.settings_search_settings), enabled = !busy && lock?.busy != true, onClick = search)
                actions?.invoke()
            }
            Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp)) { CompositionLocalProvider(LocalSettingsCards provides true) { text() } }
            if (confirmButton != null || dismissButton != null) Column(Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) { confirmButton?.invoke(); dismissButton?.invoke() }
        }
        }
    }
}

@Composable
internal fun PageAction(label: String, icon: AppIcon = AppIcon.CHECK, enabled: Boolean = true,
    modifier: Modifier = Modifier, secondary: Boolean = false, loading: Boolean = false, onClick: () -> Unit) {
    val content: @Composable RowScope.() -> Unit = {
        // A running action shows in place of the icon, so nothing around the button moves.
        if (loading) CircularProgressIndicator(Modifier.size(20.dp), LocalContentColor.current, strokeWidth = 2.dp)
        else Icon(icon.vector, null, Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(label)
    }
    val button = modifier.fillMaxWidth().heightIn(min = 48.dp)
    if (secondary) OutlinedButton(onClick, button, enabled = enabled, content = content)
    else Button(onClick, button, enabled = enabled, content = content)
}

internal enum class ActionStyle { TONAL, OUTLINED, DESTRUCTIVE }

@Composable
internal fun ActionButton(label: String, icon: AppIcon, modifier: Modifier = Modifier, enabled: Boolean = true,
    style: ActionStyle = ActionStyle.TONAL, onClick: () -> Unit) {
    val content: @Composable RowScope.() -> Unit = {
        Icon(icon.vector, null, Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(label)
    }
    when (style) {
        ActionStyle.TONAL -> FilledTonalButton(onClick, modifier, enabled = enabled, content = content)
        ActionStyle.OUTLINED -> OutlinedButton(onClick, modifier, enabled = enabled, content = content)
        ActionStyle.DESTRUCTIVE -> OutlinedButton(onClick, modifier, enabled = enabled,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            border = BorderStroke(1.dp, if (enabled) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)),
            content = content)
    }
}
