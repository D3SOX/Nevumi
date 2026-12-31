package me.d3sox.nevumi.ui

import androidx.compose.runtime.Composable
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.resources.*
import me.d3sox.nevumi.settings.MusicSettings
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun LyricsSettings(settings: MusicSettings, controller: MusicController) {
    SettingsToggle(SettingDefs.lyricsAuto, stringResource(Res.string.lyrics_setting_auto_description),
        settings.autoLoadLyrics) { enabled -> controller.updatePreferences { it.copy(autoLoadLyrics = enabled) } }
    SettingsToggle(SettingDefs.lyricsOnline, stringResource(Res.string.lyrics_setting_online_description),
        settings.fetchLyricsOnline) { enabled -> controller.updatePreferences { it.copy(fetchLyricsOnline = enabled) } }
    SettingsToggle(SettingDefs.lyricsNetEase, stringResource(Res.string.lyrics_setting_netease_description), settings.fetchLyricsFromNetEase,
        enabled = settings.fetchLyricsOnline) { enabled ->
        controller.updatePreferences { it.copy(fetchLyricsFromNetEase = enabled) }
    }
}
