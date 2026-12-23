package me.d3sox.nevumi.playback

import android.os.Bundle
import androidx.media3.session.SessionCommand
import kotlinx.serialization.json.Json

/** Private app/session messages. They contain identifiers and controls, never audio locations. */
object SessionPlaybackCommands {
    const val STATUS = "me.d3sox.nevumi.PLAYBACK_STATUS"
    const val CROSSFADE = "me.d3sox.nevumi.CROSSFADE"
    const val GAPLESS = "me.d3sox.nevumi.GAPLESS"
    const val AUTOMIX = "me.d3sox.nevumi.AUTOMIX"
    const val REPEAT = "me.d3sox.nevumi.REPEAT"
    const val REPLAY_GAIN = "me.d3sox.nevumi.REPLAY_GAIN"
    const val BIT_PERFECT = "me.d3sox.nevumi.BIT_PERFECT"
    const val PLAY_PAUSE_FADE = "me.d3sox.nevumi.PLAY_PAUSE_FADE"
    const val SKIP_SILENCE = "me.d3sox.nevumi.SKIP_SILENCE"
    const val RESUME = "me.d3sox.nevumi.RESUME"
    const val END_AFTER_CURRENT = "me.d3sox.nevumi.END_AFTER_CURRENT"
    val actions = listOf(STATUS, CROSSFADE, GAPLESS, AUTOMIX, REPEAT, REPLAY_GAIN, PLAY_PAUSE_FADE, SKIP_SILENCE, RESUME, BIT_PERFECT, END_AFTER_CURRENT)
    fun command(action: String) = SessionCommand(action, Bundle.EMPTY)
    fun encodeStatus(status: PlaybackStatus) = Bundle().apply { putString("status", Json.encodeToString(status)) }
    fun encodeReplayGain(replayGain: ReplayGain) = Bundle().apply { putString("replayGain", Json.encodeToString(replayGain)) }
    fun decodeReplayGain(bundle: Bundle): ReplayGain {
        val text = requireNotNull(bundle.getString("replayGain"))
        require(text.length <= 1_024)
        return Json.decodeFromString<ReplayGain>(text).also { it.validate() }
    }
    fun decodeStatus(bundle: Bundle): PlaybackStatus {
        val text = requireNotNull(bundle.getString("status"))
        require(text.length <= 65_536)
        return Json.decodeFromString<PlaybackStatus>(text)
    }
}
