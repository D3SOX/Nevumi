package me.d3sox.nevumi.playback

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlin.time.TimeMark

@Serializable
enum class RepeatMode { OFF, ONE, ALL }

@Serializable
data class PlaybackStatus(
    val trackId: String? = null,
    val playing: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val ended: Boolean = false,
    val error: String? = null,
    val entryId: String? = null,
    val volume: Double = 1.0,
    val speed: Double = 1.0,
    val sourceId: String? = null,
    val playWhenReady: Boolean = playing,
    val repeatMode: RepeatMode = RepeatMode.OFF,
    val repeatPlays: Int? = null,
    val playbackId: String? = null,
    val pitch: Double = 1.0,
    val audioEffects: AudioEffects = AudioEffects(),
    /** The song that played to its end and still fades out under this one; a skipped song that fades out is not reported. */
    val fadingOut: PlaybackStatus? = null,
    val crossfadeDurationMs: Long = 0,
    val audioInfo: AudioInfo? = null,
    /** The title a live stream announces for what it plays now, such as an internet radio station's ICY title. */
    val streamTitle: String? = null,
    /** The current song's tempo and key, while Automix is on and knows them. */
    val bpm: Double? = null,
    val key: MusicalKey? = null,
)

/**
 * [live] marks an endless stream, such as internet radio, whose engines report no length even where they estimate one.
 * [continuesAlbum] marks a song that follows the one before it in the queue on their album too.
 */
data class PlayableTrack(val id: String, val location: String, val title: String = "", val artist: String = "",
    val entryId: String = id, val sourceId: String? = null, val live: Boolean = false, val continuesAlbum: Boolean = false)

/** Where a decoder was in its song at [at], as heard, while it moves on by [rate] milliseconds each millisecond. */
class PlaybackPosition(private val positionMs: Double, private val at: TimeMark, private val rate: Double) {
    fun now(): Double = positionMs + at.elapsedNow().inWholeMicroseconds / 1_000.0 * rate
}

/** How long pausing fades out and playing fades in when [PlaybackEngine.setPlayPauseFade] is on. */
const val PLAY_PAUSE_FADE_MS = 250L

private val silentAudioLevel = MutableStateFlow(0f).asStateFlow()

interface PlaybackEngine : AutoCloseable {
    val status: StateFlow<PlaybackStatus>
    /** How hard the beat of the song hits right now, from 0 to 1, separate from library and transport updates. */
    val audioLevel: StateFlow<Float> get() = silentAudioLevel
    fun setAudioLevelEnabled(enabled: Boolean) {}
    fun load(track: PlayableTrack, positionMs: Long = 0, play: Boolean = true) = loadQueue(listOf(track), 0, positionMs, play)
    fun loadQueue(tracks: List<PlayableTrack>, startIndex: Int = 0, positionMs: Long = 0, play: Boolean = true)
    fun updateQueue(tracks: List<PlayableTrack>)
    fun play()
    fun pause()
    fun seek(positionMs: Long)
    fun setVolume(volume: Double)
    fun setSpeed(speed: Double)
    fun setPitch(pitch: Double)
    suspend fun setAudioEffects(effects: AudioEffects)
    fun setCrossfadeDuration(milliseconds: Long) { require(milliseconds == 0L) { "This decoder does not support crossfade" } }
    /** Fades briefly into a song that replaces a playing one through [loadQueue], while crossfade or Automix is on. */
    fun setCrossfadeOnSkip(enabled: Boolean) {}
    fun setGaplessPlayback(enabled: Boolean) {}
    /** Blends songs whose beats can be matched into each other like a DJ; other songs play as they would without it. */
    fun setAutomix(enabled: Boolean) {}
    /** The exact position while the decoder plays, or null while it is paused, buffering or loading. */
    suspend fun position(): PlaybackPosition? = null
    /** Gets a paused decoder ready, so that [play] is heard at once. */
    fun cue() {}
    /** How long it usually takes from [play] on a decoder made ready by [cue] until it is heard. */
    val startLatencyMs: Long get() = 10
    /** How long it takes until a [setTempo] or [setMix] is heard, as what is buffered plays first. */
    val latencyMs: Long get() = 250
    /** Plays [factor] times as fast and as high as the chosen speed and pitch, like a record on a turntable. */
    fun setTempo(factor: Double) {}
    /** Lowers the volume to [level] at once for a crossfade, apart from the listener's volume. */
    fun setFade(level: Double) {}
    /** Plays the song at [level] and its bass at the level [bass]. Only works with [setAutomix] on, as it may need a filter. */
    fun setMix(level: Double, bass: Double) {}
    fun setReplayGain(replayGain: ReplayGain) {}
    /** Whether [setBitPerfectOutput] can reach a bit-perfect output on this device. */
    val supportsBitPerfectOutput: Boolean get() = false
    /** Sends decoded samples unprocessed to an output that can take them bit for bit. */
    fun setBitPerfectOutput(enabled: Boolean) {}
    fun setPlayPauseFade(enabled: Boolean) {}
    /** Shortens silent stretches; positions stay those of the file, so they jump over what was skipped. */
    fun setSkipSilence(enabled: Boolean) {}
    /** Continues [entryId], the current song, at [positionMs] where it was left; unlike [seek], a crossfade into it keeps going. */
    fun resume(entryId: String, positionMs: Long) { if (status.value.entryId == entryId) seek(positionMs) }
    fun setRepeat(mode: RepeatMode, playCount: Int? = null)
    /**
     * Pauses at the end of the current song instead of moving on or repeating, until turned off, and then reports it as ended.
     * The queue and the repeat setting stay as they are, so media controls can still skip to another song, which it then ends after.
     */
    fun setEndAfterCurrent(enabled: Boolean) { require(!enabled) { "This decoder cannot stop at the end of a song" } }
}
