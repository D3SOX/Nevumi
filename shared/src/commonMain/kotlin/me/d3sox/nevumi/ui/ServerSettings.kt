package me.d3sox.nevumi.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.navidrome.ServerRefreshStage
import me.d3sox.nevumi.navidrome.sendsPasswordInClearText
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.cancel
import me.d3sox.nevumi.resources.music_server
import me.d3sox.nevumi.resources.sources_change_server
import me.d3sox.nevumi.resources.sources_connect
import me.d3sox.nevumi.resources.sources_connected
import me.d3sox.nevumi.resources.sources_disconnect
import me.d3sox.nevumi.resources.sources_disconnect_music_server_description
import me.d3sox.nevumi.resources.sources_disconnect_music_server_question
import me.d3sox.nevumi.resources.sources_disconnect_music_server_sftp
import me.d3sox.nevumi.resources.sources_password
import me.d3sox.nevumi.resources.sources_refresh_library
import me.d3sox.nevumi.resources.sources_server_address
import me.d3sox.nevumi.resources.sources_server_intro
import me.d3sox.nevumi.resources.sources_server_unencrypted_hint
import me.d3sox.nevumi.resources.sources_sync_play_queue_description
import me.d3sox.nevumi.resources.sources_user_on_server
import me.d3sox.nevumi.resources.sources_username
import me.d3sox.nevumi.resources.shares_description
import me.d3sox.nevumi.resources.shares_title
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun ServerSettings(state: AppState, controller: MusicController, onClose: () -> Unit) {
    var address by remember { mutableStateOf(state.server?.baseUrl.orEmpty()) }
    var username by remember { mutableStateOf(state.server?.username.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var submitted by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(state.server == null) }
    var disconnecting by remember { mutableStateOf(false) }
    var sharing by remember { mutableStateOf(false) }
    val media by controller.serverMediaController.media.collectAsState()
    if (sharing) { SharesPage(controller) { sharing = false }; return }
    LaunchedEffect(state.serverRefresh, state.server) {
        if (submitted && state.serverRefresh?.stage == ServerRefreshStage.COMPLETE && state.server != null) onClose()
    }
    val server = state.server.takeUnless { editing }
    SettingsScreen(onDismissRequest = onClose, title = { Text(stringResource(Res.string.music_server)) }, text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (server != null) {
                SettingsCard(AppIcon.SERVER) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(Res.string.sources_connected), style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(Res.string.sources_user_on_server, server.username, server.baseUrl.substringAfter("://")), style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            ActionButton(stringResource(Res.string.sources_refresh_library), AppIcon.LIBRARY, enabled = !state.loading) { controller.refreshServer() }
                            ActionButton(stringResource(Res.string.sources_change_server), AppIcon.EDIT, enabled = !state.loading, style = ActionStyle.OUTLINED) { editing = true }
                            ActionButton(stringResource(Res.string.sources_disconnect), AppIcon.UNLINK, enabled = !state.loading, style = ActionStyle.DESTRUCTIVE) { disconnecting = true }
                        }
                    }
                }
                SettingsToggle(SettingDefs.syncPlayQueue,
                    stringResource(Res.string.sources_sync_play_queue_description), state.preferences.syncPlayQueue) { enabled ->
                    controller.updatePreferences { it.copy(syncPlayQueue = enabled) }
                }
                if (media.sharingAvailable) SettingsLink(stringResource(Res.string.shares_title), AppIcon.LINK,
                    stringResource(Res.string.shares_description)) { sharing = true }
            } else {
                Text(stringResource(Res.string.sources_server_intro))
                OutlinedTextField(address, { address = it }, modifier = Modifier.fillMaxWidth(), label = { Text(stringResource(Res.string.sources_server_address)) }, leadingIcon = { Icon(AppIcon.CLOUD.vector, null) }, singleLine = true,
                    supportingText = if (sendsPasswordInClearText(address)) {{ Text(stringResource(Res.string.sources_server_unencrypted_hint)) }} else null)
                OutlinedTextField(username, { username = it }, modifier = Modifier.fillMaxWidth(), label = { Text(stringResource(Res.string.sources_username)) }, leadingIcon = { Icon(AppIcon.ARTIST.vector, null) }, singleLine = true)
                OutlinedTextField(password, { password = it }, modifier = Modifier.fillMaxWidth(), label = { Text(stringResource(Res.string.sources_password)) }, leadingIcon = { Icon(AppIcon.LOCK.vector, null) }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation())
                PageAction(stringResource(Res.string.sources_connect), AppIcon.CLOUD, enabled = !state.loading, onClick = {
                    submitted = true
                    controller.connectServer(address, username, password)
                })
                // Changing servers can be called off without leaving the page; a first setup is left with Back.
                if (state.server != null) PageAction(stringResource(Res.string.cancel), AppIcon.CLOSE, secondary = true, onClick = { editing = false })
            }
            val refresh = state.serverRefresh
            if (refresh != null) ServerRefreshStatus(refresh, controller::cancelServerRefresh, controller::dismissServerRefresh)
            else if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    })
    if (disconnecting) AlertDialog(onDismissRequest = { disconnecting = false },
        title = { Text(stringResource(Res.string.sources_disconnect_music_server_question)) },
        text = { Text(stringResource(Res.string.sources_disconnect_music_server_description) +
            if (state.sftp?.serverId == state.server?.serverId) " " + stringResource(Res.string.sources_disconnect_music_server_sftp) else "") },
        confirmButton = { TextButton(onClick = { controller.disconnectServer(); disconnecting = false }) { Text(stringResource(Res.string.sources_disconnect)) } },
        dismissButton = { TextButton(onClick = { disconnecting = false }) { Text(stringResource(Res.string.cancel)) } })
}
