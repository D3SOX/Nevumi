package me.d3sox.nevumi.ui

import androidx.compose.runtime.Composable
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.settings_youtube_about
import me.d3sox.nevumi.resources.settings_youtube_enable_description
import me.d3sox.nevumi.resources.settings_youtube_review_tags_description
import me.d3sox.nevumi.settings.MusicSettings
import org.jetbrains.compose.resources.stringResource

/** Turns YouTube on, which is off until chosen because this device then contacts YouTube itself. */
@Composable
internal fun YouTubeSettings(settings: MusicSettings, controller: MusicController) {
    SettingsSection(null) {
        SettingsToggle(SettingDefs.youTube, stringResource(Res.string.settings_youtube_enable_description),
            settings.youTube) { enabled -> controller.updatePreferences { it.copy(youTube = enabled) } }
        if (SettingDefs.youTubeReviewTags.available(controller)) SettingsToggle(SettingDefs.youTubeReviewTags,
            stringResource(Res.string.settings_youtube_review_tags_description), settings.youTubeReviewTags, enabled = settings.youTube) { enabled ->
            controller.updatePreferences { it.copy(youTubeReviewTags = enabled) }
        }
    }
    SettingsNote(stringResource(Res.string.settings_youtube_about))
}
