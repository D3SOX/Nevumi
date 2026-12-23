package me.d3sox.nevumi.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.history.LastFmHistoryStatus
import me.d3sox.nevumi.history.ScrobblingProfile
import me.d3sox.nevumi.history.ScrobblingService
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.plays
import me.d3sox.nevumi.resources.sources_lastfm_history
import me.d3sox.nevumi.resources.sources_lastfm_history_add
import me.d3sox.nevumi.resources.sources_lastfm_history_description
import me.d3sox.nevumi.resources.sources_lastfm_history_dismiss
import me.d3sox.nevumi.resources.sources_lastfm_history_importing
import me.d3sox.nevumi.resources.sources_lastfm_history_included
import me.d3sox.nevumi.resources.sources_lastfm_history_offer
import me.d3sox.nevumi.resources.sources_lastfm_history_starting
import org.jetbrains.compose.resources.stringResource

@Composable
private fun LastFmHistoryStatus.label(): String = when {
    !importing -> stringResource(Res.string.sources_lastfm_history_included, groupedCount(plays.toLong(), Res.plurals.plays), formatListenTime(checkedAt))
    expected > plays -> stringResource(Res.string.sources_lastfm_history_importing, groupedNumber(plays.toLong()), groupedCount(expected.toLong(), Res.plurals.plays))
    else -> stringResource(Res.string.sources_lastfm_history_starting)
}

/** Turns the plays of the Last.fm account [profile] on or off as part of the listening history. */
@Composable
internal fun LastFmHistorySetting(profile: ScrobblingProfile, state: AppState, controller: MusicController) {
    val status = state.scrobbling.lastFmHistory.firstOrNull { it.profileId == profile.id }
    val name = stringResource(Res.string.sources_lastfm_history)
    SettingsCard(AppIcon.HISTORY, def = SettingDefs.lastFmHistory) {
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyLarge)
            Text(status?.label() ?: stringResource(Res.string.sources_lastfm_history_description), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            status?.error?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
        }
        Switch(status != null, { controller.includeLastFmHistory(profile.id, it) }, Modifier.semantics { contentDescription = name })
    }
}

/** Offers a connected Last.fm account's plays where they would show up, until the user takes them or declines, and then follows the import. */
@Composable
internal fun LastFmHistoryOffer(state: AppState, controller: MusicController) {
    val profile = state.scrobbling.profiles.filter { it.service == ScrobblingService.LASTFM }.maxByOrNull { it.enabled } ?: return
    val status = state.scrobbling.lastFmHistory.firstOrNull { it.profileId == profile.id }
    if (if (status == null) state.preferences.hideLastFmHistoryOffer else status.checkedAt != 0L) return
    Surface(Modifier.fillMaxWidth().testTag("lastfm-history-offer"), RoundedCornerShape(20.dp), MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(start = 20.dp, end = 12.dp, top = 16.dp, bottom = if (status == null) 4.dp else 16.dp), Arrangement.spacedBy(4.dp)) {
            Text(stringResource(Res.string.sources_lastfm_history_offer), style = MaterialTheme.typography.titleMedium)
            Text(status?.label() ?: stringResource(Res.string.sources_lastfm_history_description), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            status?.error?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
            if (status == null) Row(Modifier.fillMaxWidth(), Arrangement.End) {
                TextButton({ controller.updatePreferences { it.copy(hideLastFmHistoryOffer = true) } }) { Text(stringResource(Res.string.sources_lastfm_history_dismiss)) }
                TextButton({ controller.includeLastFmHistory(profile.id, true) }) { Text(stringResource(Res.string.sources_lastfm_history_add)) }
            }
        }
    }
}
