package me.d3sox.nevumi.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.history.ServiceHistoryStatus
import me.d3sox.nevumi.history.ScrobblingProfile
import me.d3sox.nevumi.history.ScrobblingService
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.cancel
import me.d3sox.nevumi.resources.plays
import me.d3sox.nevumi.resources.remove
import me.d3sox.nevumi.resources.sources_history_add
import me.d3sox.nevumi.resources.sources_lastfm_history_description
import me.d3sox.nevumi.resources.sources_listenbrainz_history_description
import me.d3sox.nevumi.resources.sources_history_dismiss
import me.d3sox.nevumi.resources.sources_history_importing
import me.d3sox.nevumi.resources.sources_history_included
import me.d3sox.nevumi.resources.sources_history_offer
import me.d3sox.nevumi.resources.sources_history_starting
import me.d3sox.nevumi.resources.sources_spotify_history
import me.d3sox.nevumi.resources.sources_spotify_history_description
import me.d3sox.nevumi.resources.sources_spotify_included
import me.d3sox.nevumi.resources.sources_spotify_remove
import me.d3sox.nevumi.resources.sources_spotify_remove_description
import me.d3sox.nevumi.resources.sources_spotify_remove_question
import org.jetbrains.compose.resources.stringResource

/** Null when an import fails before it brought anything, as its error says all there is. */
@Composable
private fun ServiceHistoryStatus.label(): String? = when {
    !importing -> stringResource(Res.string.sources_history_included, groupedCount(plays.toLong(), Res.plurals.plays), formatListenTime(checkedAt))
    plays in 1..<expected -> stringResource(Res.string.sources_history_importing, groupedNumber(plays.toLong()), groupedCount(expected.toLong(), Res.plurals.plays))
    error != null -> null
    else -> stringResource(Res.string.sources_history_starting)
}

/** What including the plays of [service] does, or how it is going once [status] exists. */
@Composable
private fun ServiceHistoryText(service: ScrobblingService, status: ServiceHistoryStatus?) {
    val text = if (status != null) status.label() else stringResource(if (service == ScrobblingService.LISTENBRAINZ)
        Res.string.sources_listenbrainz_history_description else Res.string.sources_lastfm_history_description)
    text?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    status?.error?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
}

/** Turns the plays of the Last.fm or ListenBrainz account [profile] on or off as part of the listening history. */
@Composable
internal fun ServiceHistorySetting(profile: ScrobblingProfile, state: AppState, controller: MusicController) {
    val status = state.scrobbling.serviceHistory.firstOrNull { it.profileId == profile.id }
    val def = if (profile.service == ScrobblingService.LISTENBRAINZ) SettingDefs.listenBrainzHistory else SettingDefs.lastFmHistory
    val name = stringResource(def.title)
    SettingsCard(AppIcon.HISTORY, def = def) {
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyLarge)
            ServiceHistoryText(profile.service, status)
        }
        Switch(status != null, { controller.includeServiceHistory(profile.id, it) }, Modifier.semantics { contentDescription = name })
    }
}

/** Offers a connected account's plays where they would show up, until the user takes them or declines, and then follows the import. */
@Composable
internal fun ServiceHistoryOffer(state: AppState, controller: MusicController) {
    val included = state.scrobbling.serviceHistory
    val status = included.firstOrNull { it.checkedAt == 0L }
    if (status == null && (included.isNotEmpty() || state.preferences.hideLastFmHistoryOffer)) return
    // ListenBrainz comes first, as Last.fm only shares plays with Last.fm Pro.
    val profile = state.scrobbling.profiles.filter { if (status != null) it.id == status.profileId else it.service != ScrobblingService.NAVIDROME }
        .minWithOrNull(compareBy({ it.service != ScrobblingService.LISTENBRAINZ }, { !it.enabled })) ?: return
    Surface(Modifier.fillMaxWidth().testTag("service-history-offer"), RoundedCornerShape(20.dp), MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(start = 20.dp, end = 12.dp, top = 16.dp, bottom = if (status == null) 4.dp else 16.dp), Arrangement.spacedBy(4.dp)) {
            Text(stringResource(Res.string.sources_history_offer, profile.service.displayName()), style = MaterialTheme.typography.titleMedium)
            ServiceHistoryText(profile.service, status)
            if (status == null) Row(Modifier.fillMaxWidth(), Arrangement.End) {
                TextButton({ controller.updatePreferences { it.copy(hideLastFmHistoryOffer = true) } }) { Text(stringResource(Res.string.sources_history_dismiss)) }
                TextButton({ controller.includeServiceHistory(profile.id, true) }) { Text(stringResource(Res.string.sources_history_add)) }
            }
        }
    }
}

/** Adds the plays of a Spotify data export to the listening history, and removes them again. */
@Composable
internal fun SpotifyHistorySetting(state: AppState, controller: MusicController) {
    val files = LocalSpotifyExportFiles.current
    val plays = state.spotifyPlays
    var removing by remember { mutableStateOf(false) }
    SettingsCard(AppIcon.HISTORY, onClick = { controller.spotifyController.import(files) }, enabled = !state.importingSpotify,
        def = SettingDefs.spotifyHistory) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(Res.string.sources_spotify_history), style = MaterialTheme.typography.bodyLarge)
            Text(when {
                state.importingSpotify -> stringResource(Res.string.sources_history_starting)
                plays == null -> stringResource(Res.string.sources_spotify_history_description)
                else -> stringResource(Res.string.sources_spotify_included, groupedCount(plays.plays.toLong(), Res.plurals.plays),
                    formatScrollDate(plays.first), formatScrollDate(plays.last))
            }, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (plays != null) AppIconButton(AppIcon.REMOVE, stringResource(Res.string.sources_spotify_remove), enabled = !state.importingSpotify) { removing = true }
    }
    if (removing) AlertDialog(onDismissRequest = { removing = false }, title = { Text(stringResource(Res.string.sources_spotify_remove_question)) },
        text = { Text(stringResource(Res.string.sources_spotify_remove_description)) },
        confirmButton = { TextButton({ controller.spotifyController.remove(); removing = false }) { Text(stringResource(Res.string.remove)) } },
        dismissButton = { TextButton({ removing = false }) { Text(stringResource(Res.string.cancel)) } })
}
