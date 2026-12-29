package me.d3sox.nevumi.playback

import android.os.Bundle
import androidx.media3.session.SessionCommand
import kotlinx.serialization.json.Json

/** Private app/session messages. They contain identifiers and controls, never audio locations. */
object SessionPlaybackCommands {
    const val STATUS = "me.d3sox.nevumi.PLAYBACK_STATUS"
    const val CROSSFADE = "me.d3sox.nevumi.CROSSFADE"
    const val CROSSFADE_ON_SKIP = "me.d3sox.nevumi.CROSSFADE_ON_SKIP"
    const val GAPLESS = "me.d3sox.nevumi.GAPLESS"
    const val AUTOMIX = "me.d3sox.nevumi.AUTOMIX"
    const val REPEAT = "me.d3sox.nevumi.REPEAT"
    const val AUDIO_EFFECTS = "me.d3sox.nevumi.AUDIO_EFFECTS"
    const val REPLAY_GAIN = "me.d3sox.nevumi.REPLAY_GAIN"
    const val BIT_PERFECT = "me.d3sox.nevumi.BIT_PERFECT"
    const val PLAY_PAUSE_FADE = "me.d3sox.nevumi.PLAY_PAUSE_FADE"
    const val SKIP_SILENCE = "me.d3sox.nevumi.SKIP_SILENCE"
    const val RESUME = "me.d3sox.nevumi.RESUME"
    const val END_AFTER_CURRENT = "me.d3sox.nevumi.END_AFTER_CURRENT"
    val actions = listOf(STATUS, CROSSFADE, CROSSFADE_ON_SKIP, GAPLESS, AUTOMIX, REPEAT, AUDIO_EFFECTS, REPLAY_GAIN, PLAY_PAUSE_FADE, SKIP_SILENCE, RESUME, BIT_PERFECT, END_AFTER_CURRENT)
    fun command(action: String) = SessionCommand(action, Bundle.EMPTY)
    fun encodeStatus(status: PlaybackStatus) = encode(status)
    fun decodeStatus(bundle: Bundle): PlaybackStatus = decode(bundle)
    fun encodeAudioEffects(effects: AudioEffects) = encode(effects)
    fun decodeAudioEffects(bundle: Bundle): AudioEffects = decode(bundle)
    fun encodeReplayGain(replayGain: ReplayGain) = encode(replayGain)
    fun decodeReplayGain(bundle: Bundle): ReplayGain = decode(bundle)
    private inline fun <reified T> encode(value: T) = Bundle().apply { putString("value", Json.encodeToString(value)) }
    private inline fun <reified T> decode(bundle: Bundle): T = Json.decodeFromString(requireNotNull(bundle.getString("value")))
}
