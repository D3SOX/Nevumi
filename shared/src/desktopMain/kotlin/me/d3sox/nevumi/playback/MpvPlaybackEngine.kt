package me.d3sox.nevumi.playback

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.StringArray
import com.sun.jna.Structure
import me.d3sox.nevumi.system.DesktopSystem
import me.d3sox.nevumi.system.mpvLibrary
import java.io.File
import java.net.URI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.uuid.Uuid
import kotlin.math.log10
import kotlin.time.TimeSource

internal interface LibCLocale : Library {
    fun setlocale(category: Int, locale: String): String?
}

private val nativeLocaleLock = Any()
private val nativeLocale by lazy {
    Native.load(if (DesktopSystem.current == DesktopSystem.WINDOWS) "ucrtbase" else "c", LibCLocale::class.java)
}
/**
 * The locale categories mpv needs in their plain C form, by the numbers each system gives them. Everywhere that is LC_NUMERIC. On macOS
 * it is also LC_COLLATE, by which scanf orders character ranges there, so FFmpeg would take the c in a channel name for a capital letter.
 */
private val plainLocaleCategories = when (DesktopSystem.current) {
    DesktopSystem.LINUX -> listOf(1)
    DesktopSystem.WINDOWS -> listOf(4)
    DesktopSystem.MACOS -> listOf(4, 1)
}

/** mpv always takes and returns UTF-8, while JNA would use the system's code page, which on Windows lacks most characters. */
private const val MPV_ENCODING = "UTF-8"

internal interface LibMpv : Library {
    fun mpv_create(): Pointer?
    fun mpv_initialize(context: Pointer): Int
    fun mpv_set_option_string(context: Pointer, name: String, value: String): Int
    fun mpv_set_property_string(context: Pointer, name: String, value: String): Int
    fun mpv_get_property(context: Pointer, name: String, format: Int, value: Pointer): Int
    fun mpv_command(context: Pointer, arguments: Pointer): Int
    fun mpv_command_string(context: Pointer, arguments: String): Int
    fun mpv_wait_event(context: Pointer, timeout: Double): Pointer
    fun mpv_terminate_destroy(context: Pointer)
    fun mpv_error_string(error: Int): String
    fun mpv_get_property_string(context: Pointer, name: String): Pointer?
    fun mpv_free(value: Pointer)
}

@Structure.FieldOrder("eventId", "error", "replyUserdata", "data")
internal class MpvEvent(pointer: Pointer) : Structure(pointer) {
    @JvmField var eventId: Int = 0
    @JvmField var error: Int = 0
    @JvmField var replyUserdata: Long = 0
    @JvmField var data: Pointer? = null
    init { read() }
}

@Structure.FieldOrder("playlistEntryId")
internal class MpvStartFile(pointer: Pointer) : Structure(pointer) {
    @JvmField var playlistEntryId: Long = 0
    init { read() }
}

@Structure.FieldOrder("reason", "error", "playlistEntryId", "playlistInsertId", "playlistInsertEntries")
internal class MpvEndFile(pointer: Pointer) : Structure(pointer) {
    @JvmField var reason: Int = 0
    @JvmField var error: Int = 0
    @JvmField var playlistEntryId: Long = 0
    @JvmField var playlistInsertId: Long = 0
    @JvmField var playlistInsertEntries: Int = 0
    init { read() }
}

class MpvPlaybackEngine(audioOutput: String = "auto", pcmOutputFile: String? = null, audioDevice: String? = null) : PlaybackEngine {
    private val native = Native.load(mpvLibrary, LibMpv::class.java, mapOf(Library.OPTION_STRING_ENCODING to MPV_ENCODING))
    private val handle = synchronized(nativeLocaleLock) {
        // libmpv requires C numeric parsing, independently of the UI locale.
        plainLocaleCategories.forEach { requireNotNull(nativeLocale.setlocale(it, "C")) { "Could not configure the audio player's locale" } }
        requireNotNull(native.mpv_create()) { "Could not create audio player" }
    }
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableStatus = MutableStateFlow(PlaybackStatus())
    override val status = mutableStatus.asStateFlow()
    private val mutableAudioLevel = MutableStateFlow(0f)
    override val audioLevel = mutableAudioLevel.asStateFlow()
    /** Receives the beats while they are asked for. */
    private var beats: MpvBeats? = null
    private var closed = false
    private var tracks = emptyList<PlayableTrack>()
    private var pausedSeekPosition: Long? = null
    private var pendingSeek: PendingSeek? = null
    /** The paused position mpv already went to, see [cue]. */
    private var cuedPosition: Long? = null
    private data class PendingLoad(val nativeEntryId: Long, val positionMs: Long, val play: Boolean, val entryId: String)
    /** A seek to [positionMs] that mpv accepted but runs a moment later. Until its seek event, mpv reports the position [from] and the audio buffered there. */
    private data class PendingSeek(val from: Double, val positionMs: Long)
    private data class FailedLoad(val track: PlayableTrack, val error: String, val positionMs: Long, val durationMs: Long)
    private var pendingLoad: PendingLoad? = null
    /** mpv started the current file but has not loaded it yet, so it rejects seeks; [seekAfterLoad] holds one until it has. */
    private var loadingFile = false
    private var seekAfterLoad: Long? = null
    private var failedLoad: FailedLoad? = null
    private var startedNativeEntryId: Long? = null
    private var playWhenReady = false
    private var playbackId: String? = null
    private var bufferedRepeatId: String? = null
    private var repeatMode = RepeatMode.OFF
    private var repeatPlays: Int? = null
    private var repeatedEntryId: String? = null
    private var audioEffects = AudioEffects()
    private var skipSilence = false
    private var speed = 1.0
    private var pitch = 1.0
    private var tempo = 1.0
    /** Whether the chain holds the filter that sets the levels while two songs are mixed. */
    private var mixFilter = false
    /** What that filter was last told. mpv builds it anew for every file and after every seek, and then nothing is known. */
    private var filterGains: MixGains? = null

    init {
        try {
            // An unset ao lets mpv choose the system's driver, such as PipeWire, WASAPI or Core Audio. "auto" is not a driver name.
            if (audioOutput != "auto") checked(native.mpv_set_option_string(handle, "ao", audioOutput))
            mapOf("vid" to "no", "terminal" to "no", "config" to "no",
                "idle" to "yes", "keep-open" to "yes", "hr-seek" to "yes").forEach { (name, value) ->
                checked(native.mpv_set_option_string(handle, name, value))
            }
            // A system libmpv with Lua would hand a failing stream URL, with its server credentials, to yt-dlp. Builds without Lua lack the option.
            native.mpv_set_option_string(handle, "ytdl", "no")
            if (pcmOutputFile != null) checked(native.mpv_set_option_string(handle, "ao-pcm-file", pcmOutputFile))
            if (audioDevice != null) checked(native.mpv_set_option_string(handle, "audio-device", audioDevice))
            checked(native.mpv_initialize(handle))
        } catch (failure: Exception) {
            // The constructor never returns this engine, so nothing else can close the handle.
            native.mpv_terminate_destroy(handle)
            throw failure
        }
        scope.launch {
            while (isActive) {
                var busy = true
                // One failed event or property read must not stop status updates for the rest of the session.
                try { synchronized(lock) {
                    if (!closed) {
                        drainEvents()
                        if (pendingLoad != null) return@synchronized
                        val failure = failedLoad
                        val currentTrack = failure?.track ?: tracks.getOrNull(longProperty("playlist-pos").toInt())
                        // mpv estimates the length of the stream it has buffered so far, which a live stream does not have.
                        val duration = if (currentTrack?.live == true) 0.0 else doubleProperty("duration")
                        val idle = flagProperty("idle-active")
                        val paused = flagProperty("pause")
                        val timePos = doubleProperty("time-pos")
                        // Streams that cannot seek send no event, but play on.
                        if (timePos != pendingSeek?.from) pendingSeek = null
                        val audioPts = doublePropertyOrNull("audio-pts")
                        // Gapless looping can decode the next pass while the previous pass is still audible.
                        // Its negative audio timestamp describes the old pass's remaining buffered samples.
                        // A song paused there resumes with a seek into the old pass, so what is still buffered must not count as a repeat.
                        val bufferedRepeat = repeatMode == RepeatMode.ONE && duration > 0 && audioPts != null && audioPts < -0.002 &&
                            pausedSeekPosition == null && pendingSeek == null
                        if (bufferedRepeat && bufferedRepeatId == null) bufferedRepeatId = Uuid.random().toString()
                        val completedRepeat = !bufferedRepeat && !paused && bufferedRepeatId != null
                        if (completedRepeat) bufferedRepeatId?.let {
                            playbackId = it
                            bufferedRepeatId = null
                            repeatPlays = repeatPlays?.let { remaining -> (remaining - 1).coerceAtLeast(1) }
                        }
                        val position = if (bufferedRepeat) duration + audioPts else timePos
                        val atEnd = flagProperty("eof-reached") && paused &&
                            (playWhenReady || mutableStatus.value.ended) &&
                            (duration <= 0 || pausedSeekPosition == null || pausedSeekPosition!! / 1_000.0 >= duration - 0.002)
                        if (!paused) pausedSeekPosition = null
                        busy = !paused || playWhenReady || System.nanoTime() - commandedAtNanos < 500_000_000L
                        if (repeatPlays != null && currentTrack != null) {
                            if (repeatedEntryId == null) repeatedEntryId = currentTrack.entryId
                            if (currentTrack.entryId != repeatedEntryId || atEnd) {
                                setRepeat(RepeatMode.OFF)
                            } else if (completedRepeat && repeatPlays == 1)
                                checked(native.mpv_set_property_string(handle, "loop-file", "no"))
                        }
                        mutableStatus.value = PlaybackStatus(currentTrack?.id,
                            // mpv stays unpaused while it opens a stream, starts or seeks it, or refills its cache. Like ExoPlayer's isPlaying, that is not playing.
                            playing = failure == null && !idle && !paused && !atEnd && !loadingFile &&
                                !flagProperty("seeking") && !flagProperty("paused-for-cache"),
                            positionMs = failure?.positionMs ?: pausedSeekPosition ?: pendingSeek?.positionMs ?: (position * 1_000).toLong().coerceAtLeast(0),
                            durationMs = failure?.durationMs ?: (duration * 1_000).toLong(),
                            ended = failure == null && atEnd, entryId = currentTrack?.entryId, error = failure?.error,
                            volume = doubleProperty("volume") / 100, speed = doubleProperty("speed"),
                            sourceId = currentTrack?.sourceId, playWhenReady = playWhenReady,
                            repeatMode = repeatMode, repeatPlays = repeatPlays, playbackId = playbackId.takeIf { currentTrack != null },
                            pitch = doubleProperty("pitch"), audioEffects = audioEffects,
                            audioInfo = if (failure == null && currentTrack != null) audioFormatName(stringProperty("audio-codec-name"), currentTrack.location)?.let {
                                AudioInfo(it, longProperty("current-tracks/audio/demux-bitrate").takeIf { bits -> bits > 0 }
                                    ?: doubleProperty("audio-bitrate").toLong().takeIf { bits -> bits > 0 },
                                    longProperty("audio-params/samplerate").toInt().takeIf { rate -> rate > 0 })
                            } else null,
                            // mpv reads the ICY titles of an internet radio stream into its metadata.
                            streamTitle = if (failure == null && currentTrack != null)
                                stringProperty("metadata/by-key/icy-title")?.trim()?.takeIf { it.isNotEmpty() } else null)
                    }
                } }
                catch (_: Exception) { }
                // A paused player's properties only change through commands, which are applied at once; poll it slowly.
                delay(if (busy) 50 else 250)
            }
        }
    }

    @Volatile private var commandedAtNanos = Long.MIN_VALUE / 2
    private fun commanded() { commandedAtNanos = System.nanoTime() }

    override fun loadQueue(tracks: List<PlayableTrack>, startIndex: Int, positionMs: Long, play: Boolean) = synchronized(lock) {
        check(!closed)
        commanded()
        require(startIndex in tracks.indices)
        val selected = tracks[startIndex]
        val previous = mutableStatus.value
        playbackId = previous.playbackId.takeIf { previous.entryId == selected.entryId && previous.sourceId != selected.sourceId }
            ?: Uuid.random().toString()
        this.tracks = tracks
        playWhenReady = play
        failedLoad = null
        bufferedRepeatId = null
        pausedSeekPosition = null
        pendingSeek = null
        cuedPosition = null
        seekAfterLoad = null
        checked(native.mpv_set_property_string(handle, "pause", "yes"))
        checked(native.mpv_set_property_string(handle, "playlist-start", startIndex.toString()))
        val playlist = tracks.joinToString("\n", prefix = "memory://#EXTM3U\n", postfix = "\n") { mpvLocation(it.location) }
        command("loadlist", playlist, "replace")
        // What was measured ahead in the song before is no longer heard.
        beats?.meter?.clear()
        pendingLoad = PendingLoad(longProperty("playlist/$startIndex/id"), positionMs.coerceAtLeast(0), play, tracks[startIndex].entryId)
        if (repeatPlays != null) repeatedEntryId = selected.entryId
        mutableStatus.value = PlaybackStatus(selected.id, positionMs = positionMs.coerceAtLeast(0), entryId = selected.entryId,
            sourceId = selected.sourceId, playWhenReady = play, volume = doubleProperty("volume") / 100, speed = doubleProperty("speed"),
            repeatMode = repeatMode, repeatPlays = repeatPlays, playbackId = playbackId, pitch = doubleProperty("pitch"), audioEffects = audioEffects)
    }

    override fun play() = synchronized(lock) {
        check(!closed)
        commanded()
        // A repeat that mpv started to buffer sent a seek event too, which must not count for the seek below.
        drainEvents()
        playWhenReady = true
        pendingLoad = pendingLoad?.copy(play = true)
        if (pendingLoad == null) {
            pausedSeekPosition?.takeIf { it != cuedPosition }?.let(::resumeAt) ?: checked(native.mpv_set_property_string(handle, "pause", "no"))
            cuedPosition = null
        }
        mutableStatus.update { it.copy(playWhenReady = true) }
    }
    override fun cue() = synchronized(lock) {
        check(!closed)
        val position = pausedSeekPosition.takeIf { loaded() && flagProperty("pause") }
        // Seeking takes mpv a moment, so it happens now instead of when the song has to start.
        if (position != null) {
            command("seek", (position / 1_000.0).toString(), "absolute+exact")
            cuedPosition = position
        }
    }
    private fun loaded() = !closed && pendingLoad == null && !loadingFile
    override fun updateQueue(tracks: List<PlayableTrack>) = synchronized(lock) {
        check(!closed)
        // An emptied queue never finishes loading its song, and waiting for it or keeping its failure would go on reporting that song.
        if (tracks.isEmpty()) { pendingLoad = null; failedLoad = null }
        val working = this.tracks.toMutableList()
        val currentEntry = working.getOrNull(longProperty("playlist-pos").toInt())?.entryId
        val replacements = tracks.associateBy { it.entryId }
        for (index in working.lastIndex downTo 0) {
            val replacement = replacements[working[index].entryId]
            if (replacement == null || (working[index].entryId != currentEntry && replacement.location != working[index].location)) {
                command("playlist-remove", index.toString())
                working.removeAt(index)
            }
        }
        tracks.forEachIndexed { destination, track ->
            // Entries before the destination are already in their final order.
            var origin = (destination until working.size).firstOrNull { working[it].entryId == track.entryId } ?: -1
            if (origin < 0) {
                command("loadfile", mpvLocation(track.location), "append")
                working += track
                origin = working.lastIndex
            }
            if (origin != destination) {
                command("playlist-move", origin.toString(), destination.toString())
                working.add(destination, working.removeAt(origin))
            }
        }
        this.tracks = tracks.map { updated ->
            val active = working.firstOrNull { it.entryId == currentEntry && it.entryId == updated.entryId }
            if (active != null) updated.copy(location = active.location, sourceId = active.sourceId) else updated
        }
        playPastEndOf(currentEntry)
    }
    /** mpv pauses at the end of its last song and stays paused when it goes on to one added just then, before the end was reported. */
    private fun playPastEndOf(entryId: String?) {
        val stopped = !playWhenReady || mutableStatus.value.ended
        if (stopped || pendingLoad != null || failedLoad != null) return
        val last = tracks.lastOrNull()?.entryId
        if (entryId != null && last != null && last != entryId) checked(native.mpv_set_property_string(handle, "pause", "no"))
    }
    override fun pause() = synchronized(lock) {
        check(!closed)
        commanded()
        playWhenReady = false
        mutableAudioLevel.value = 0f
        pendingLoad = pendingLoad?.copy(play = false)
        if (pendingLoad == null && !flagProperty("pause") && !mutableStatus.value.ended &&
            (flagProperty("eof-reached") || bufferedRepeatId != null)) {
            val audioPts = doublePropertyOrNull("audio-pts")
            val position = if (bufferedRepeatId != null && audioPts != null && audioPts < 0)
                doubleProperty("duration") + audioPts else audioPts ?: doubleProperty("time-pos")
            pausedSeekPosition = (position * 1_000).toLong().coerceAtLeast(0)
            bufferedRepeatId = null
        }
        checked(native.mpv_set_property_string(handle, "pause", "yes"))
        mutableStatus.update { it.copy(playing = false, playWhenReady = false) }
    }
    override fun seek(positionMs: Long) = synchronized(lock) {
        commanded()
        check(!closed)
        // The status may already show the next song while mpv is still opening it.
        drainEvents()
        bufferedRepeatId = null
        pendingSeek = null
        if (pendingLoad != null) {
            pendingLoad = pendingLoad?.copy(positionMs = positionMs.coerceAtLeast(0))
            return@synchronized
        }
        if (flagProperty("pause")) {
            pausedSeekPosition = positionMs.coerceAtLeast(0)
            if (mutableStatus.value.ended) playWhenReady = false
            mutableStatus.update { it.copy(positionMs = positionMs.coerceAtLeast(0), ended = false, playWhenReady = playWhenReady) }
        } else {
            // mpv may start the next file between the event check and the command; then the seek waits for it as well.
            val result = if (loadingFile) -1 else seekPlaying(positionMs.coerceAtLeast(0))
            if (result < 0) {
                if (!loadingFile) drainEvents()
                // The next file may also have finished loading meanwhile, so it accepts the seek now.
                if (!loadingFile) checked(seekPlaying(positionMs.coerceAtLeast(0)))
                else {
                    seekAfterLoad = positionMs.coerceAtLeast(0)
                    mutableStatus.update { it.copy(positionMs = positionMs.coerceAtLeast(0)) }
                }
            }
        }
    }
    override fun setVolume(volume: Double) = synchronized(lock) {
        check(!closed)
        require(volume.isFinite()) { "Volume must be finite" }
        checked(native.mpv_set_property_string(handle, "volume", (volume.coerceIn(0.0, 1.0) * 100).toString()))
    }
    override fun setSpeed(speed: Double) = synchronized(lock) {
        check(!closed)
        require(speed in 0.5..2.0) { "Playback speed must be between 0.5 and 2" }
        this.speed = speed
        applyTempo()
    }
    override fun setPitch(pitch: Double) = synchronized(lock) {
        check(!closed)
        require(pitch in 0.5..2.0) { "Playback pitch must be between 0.5 and 2" }
        this.pitch = pitch
        applyTempo()
    }
    override fun setTempo(factor: Double) = synchronized(lock) {
        check(!closed)
        if (tempo != factor) { tempo = factor; applyTempo() }
    }
    // mpv resamples when speed and pitch change together, which keeps every beat in place. Between two separate commands it
    // would stretch the audio for a moment, which moves beats by up to 20 ms.
    private fun applyTempo() = checked(native.mpv_command_string(handle, "no-osd set speed ${speed * tempo}; no-osd set pitch ${pitch * tempo}"))
    override fun setFade(level: Double) = synchronized(lock) {
        check(!closed)
        // The volume property follows a cube, so two songs fading through it would leave a hole in the middle.
        checked(native.mpv_set_property_string(handle, "volume-gain", (20 * log10(level.coerceIn(SILENT_LEVEL, 1.0))).toString()))
    }
    override fun setAutomix(enabled: Boolean) = synchronized(lock) {
        check(!closed)
        if (mixFilter != enabled) { mixFilter = enabled; applyAudioFilters() }
    }
    override fun setMix(sound: MixSound) = synchronized(lock) {
        check(!closed)
        val gains = MixGains(sound)
        if (!mixFilter || gains == filterGains) return@synchronized
        // Unlike a new chain, commands reach a filter without interrupting the audio. Before its first audio it refuses them, so the
        // next call tries again.
        val steps = buildList {
            // An echo that is still heard must not move, and the delay only matters for what goes into the echo.
            if (sound.echo > 0) add(Triple("adelay", "delays", "${sound.echoMs}|${sound.echoMs}"))
            add(Triple("bass", "frequency", "${sound.bassHz}"))
            add(Triple("bass", "gain", "${gains.bassDb}"))
            add(Triple("treble@middle", "gain", "${gains.middleDb}"))
            add(Triple("treble@treble", "gain", "${gains.trebleDb}"))
            add(Triple("volume@song", "volume", gliding(gains.volume)))
            add(Triple("volume@echo", "volume", gliding(sound.echo)))
        }
        filterGains = gains.takeIf { steps.all { (filter, option, value) ->
            native.mpv_command(handle, StringArray(arrayOf("af-command", "nevumi-mix", option, value, filter), MPV_ENCODING)) >= 0
        } }
    }
    override suspend fun position(): PlaybackPosition? = synchronized(lock) {
        if (!loaded() || flagProperty("pause")) return null
        val before = TimeSource.Monotonic.markNow()
        val seconds = doublePropertyOrNull("audio-pts") ?: return null
        // The read took place somewhere between the two marks.
        PlaybackPosition(seconds * 1_000 + before.elapsedNow().inWholeMicroseconds / 2_000.0 * speed * tempo, TimeSource.Monotonic.markNow(), speed * tempo)
    }
    override fun setAudioLevelEnabled(enabled: Boolean): Unit = synchronized(lock) {
        if (closed || enabled == (beats != null)) return
        mutableAudioLevel.value = 0f
        val previous = beats
        // The cover stands still where the beats cannot be measured, while the song has to play on.
        beats = if (enabled) runCatching { MpvBeats() }.getOrNull() else null
        try { applyAudioFilters() } catch (_: Exception) { beats?.close(); beats = null; applyAudioFilters() }
        finally { previous?.close() }
        val current = beats ?: return
        scope.launch { followBeats(current) }
    }
    private suspend fun followBeats(current: MpvBeats) {
        while (true) {
            synchronized(lock) {
                if (closed || beats !== current) return
                val position = if (mutableStatus.value.playing) doublePropertyOrNull("audio-pts") else null
                mutableAudioLevel.value = position?.let { current.meter.at(it * 1_000) } ?: 0f
            }
            delay(16)
        }
    }
    override suspend fun setAudioEffects(effects: AudioEffects) = synchronized(lock) {
        check(!closed)
        effects.validate()
        audioEffects = effects
        applyAudioFilters()
        mutableStatus.update { it.copy(audioEffects = effects) }
    }
    override fun setReplayGain(replayGain: ReplayGain) = synchronized(lock) {
        check(!closed)
        replayGain.validate()
        // mpv reads the tags itself, including from streams, and lowers gains that would clip the stored peak.
        checked(native.mpv_set_property_string(handle, "replaygain", replayGain.mode.name.lowercase().replace("off", "no")))
        checked(native.mpv_set_property_string(handle, "replaygain-preamp", replayGain.preampDb.toString()))
    }
    override fun setSkipSilence(enabled: Boolean) = synchronized(lock) {
        check(!closed)
        if (skipSilence != enabled) {
            skipSilence = enabled
            // libmpv rejects the whole chain when FFmpeg's silenceremove lacks an option; keep the effects that worked.
            try { applyAudioFilters() } catch (failure: Exception) { skipSilence = !enabled; applyAudioFilters(); throw failure }
        }
    }
    private fun applyAudioFilters() {
        val effects = audioEffects
        val filters = buildList {
            // Silence at the start is removed, and any longer than 0.3 seconds later on shrinks to 0.1 seconds. Copied timestamps keep
            // positions in the file, so they jump over the removed audio instead of falling behind the waveform and seeking.
            if (skipSilence) add("silenceremove=start_periods=1:start_threshold=-50dB:stop_periods=-1:stop_duration=0.3:" +
                "stop_threshold=-50dB:stop_silence=0.1:timestamp=copy")
            if (effects.mono) add("pan=stereo|c0<c0+c1+c2+c3+c4+c5+c6+c7|c1<c0+c1+c2+c3+c4+c5+c6+c7")
            if (effects.enabled) {
                effects.bands.filter { it.gainDb != 0.0 }.forEach { band ->
                    val filter = when (band.kind) {
                        EqualizerKind.PEAK -> "equalizer"
                        EqualizerKind.LOW_SHELF -> "bass"
                        EqualizerKind.HIGH_SHELF -> "treble"
                    }
                    add("$filter=f=${band.frequencyHz}:t=q:w=${band.q}:g=${band.gainDb}")
                }
                if (effects.effectivePreampDb != 0.0) add("volume=${effects.effectivePreampDb}dB")
            }
        }
        val chain = buildList {
            if (filters.isNotEmpty()) add("lavfi=[${filters.joinToString(",")}]")
            // Floating point first, so a song at full scale has room for what the shelves do to its peaks. The volume glides in small
            // pieces of audio, which are too short to measure the loudness of. As long as neither the text nor the format it gets changes,
            // mpv keeps the filter with its levels when the effects before it change during a mix.
            if (mixFilter) add("format=floatp,@nevumi-mix:lavfi=[$MIX_FILTER]")
            beats?.let { add("@nevumi-level:lavfi=[${it.filter}]") }
        }.joinToString(",")
        filterGains = null
        checked(native.mpv_set_property_string(handle, "af", chain))
    }
    override fun setRepeat(mode: RepeatMode, playCount: Int?) = synchronized(lock) {
        check(!closed)
        require(playCount == null || (mode == RepeatMode.ONE && playCount > 0)) { "A repeat count requires song repeat and at least one play" }
        repeatMode = mode
        repeatPlays = playCount
        repeatedEntryId = if (playCount != null) mutableStatus.value.entryId else null
        checked(native.mpv_set_property_string(handle, "loop-file", if (mode == RepeatMode.ONE)
            playCount?.let { if (it == 1) "no" else (it - 1).toString() } ?: "inf" else "no"))
        checked(native.mpv_set_property_string(handle, "loop-playlist", if (mode == RepeatMode.ALL) "inf" else "no"))
        mutableStatus.update { it.copy(repeatMode = mode, repeatPlays = playCount) }
    }

    private fun mpvLocation(location: String): String = when {
        location.startsWith("file:") -> "file://${URI(location).rawPath}"
        "://" in location -> location
        else -> "file://${File(location).toURI().rawPath}"
    }.also { require('\n' !in it && '\r' !in it) { "Invalid audio location" } }

    private fun command(vararg arguments: String) = checked(native.mpv_command(handle, StringArray(arguments, MPV_ENCODING)))
    private fun resumeAt(positionMs: Long) {
        // Run both numeric commands together so EOF handling cannot discard a short buffered tail between them.
        checked(seekPlaying(positionMs, "no-osd set pause no; "))
    }
    private fun seekPlaying(positionMs: Long, before: String = ""): Int {
        // mpv already used up a repeat whose start it has buffered, but the seek goes back into the pass before it.
        if (repeatMode == RepeatMode.ONE && repeatPlays != null)
            checked(native.mpv_set_property_string(handle, "loop-file", if (repeatPlays == 1) "no" else (repeatPlays!! - 1).toString()))
        val seek = PendingSeek(doubleProperty("time-pos"), positionMs)
        return native.mpv_command_string(handle, "${before}no-osd seek ${positionMs / 1_000.0} absolute+exact").also { if (it >= 0) pendingSeek = seek }
    }
    private fun drainEvents() {
        while (true) {
            val event = MpvEvent(native.mpv_wait_event(handle, 0.0))
            when (event.eventId) {
                0 -> return
                6 -> {
                    loadingFile = true
                    seekAfterLoad = null
                    pendingSeek = null
                    startedNativeEntryId = event.data?.let { MpvStartFile(it).playlistEntryId }
                    if (pendingLoad == null) playbackId = Uuid.random().toString()
                }
                7 -> event.data?.let(::MpvEndFile)?.also { loadingFile = false; seekAfterLoad = null }?.let { end ->
                    if (end.reason == 4) {
                        val pending = pendingLoad
                        val track = if (pending?.nativeEntryId == end.playlistEntryId)
                            tracks.firstOrNull { it.entryId == pending.entryId }
                        else tracks.indices.firstOrNull { longProperty("playlist/$it/id") == end.playlistEntryId }?.let(tracks::get)
                        if (track != null) {
                            if (pending?.nativeEntryId == end.playlistEntryId) pendingLoad = null
                            val previous = mutableStatus.value.takeIf { it.entryId == track.entryId }
                            failedLoad = FailedLoad(track, "Could not play audio: ${native.mpv_error_string(end.error)}",
                                previous?.positionMs ?: pending?.positionMs ?: 0, previous?.durationMs ?: 0)
                            checked(native.mpv_set_property_string(handle, "pause", "yes"))
                        }
                    }
                }
                8 -> {
                    loadingFile = false
                    seekAfterLoad?.let { position ->
                        seekAfterLoad = null
                        if (pendingLoad == null) checked(seekPlaying(position))
                    }
                    pendingLoad?.let { pending -> if (pending.nativeEntryId == startedNativeEntryId) {
                        if (pending.play) {
                            if (pending.positionMs > 0) resumeAt(pending.positionMs)
                            else checked(native.mpv_set_property_string(handle, "pause", "no"))
                        } else {
                            pausedSeekPosition = pending.positionMs
                            checked(native.mpv_set_property_string(handle, "pause", "yes"))
                        }
                        pendingLoad = null
                    } }
                }
                20 -> pendingSeek = null
                21 -> filterGains = null
            }
        }
    }
    private fun checked(result: Int) { check(result >= 0) { "Audio backend failed ($result)" } }
    private fun stringProperty(name: String): String? {
        val value = native.mpv_get_property_string(handle, name) ?: return null
        return try { value.getString(0, MPV_ENCODING) } finally { native.mpv_free(value) }
    }
    private fun doubleProperty(name: String): Double = doublePropertyOrNull(name) ?: 0.0
    private fun doublePropertyOrNull(name: String): Double? = Memory(8).use { value ->
        if (native.mpv_get_property(handle, name, 5, value) >= 0) value.getDouble(0) else null
    }
    private fun longProperty(name: String): Long = Memory(8).use { value ->
        if (native.mpv_get_property(handle, name, 4, value) >= 0) value.getLong(0) else -1
    }
    private fun flagProperty(name: String): Boolean = Memory(4).use { value ->
        native.mpv_get_property(handle, name, 3, value) >= 0 && value.getInt(0) != 0
    }

    override fun close() = synchronized(lock) {
        if (!closed) {
            closed = true
            scope.cancel()
            native.mpv_terminate_destroy(handle)
            beats?.close()
        }
    }
}

/** A volume that moves to [target] in inaudible steps, one for each small piece of audio, however late the commands arrive. */
private fun gliding(target: Double) = "if(isnan(volume),$target,volume+clip($target-volume,-0.005,0.005))"

/**
 * Sets the volume of a song and of its parts, as [MixGains] says, and adds an echo of what volume@echo lets through. FFmpeg's own echo cannot
 * change while it plays, so each repeat is a delay of its own. They start at 0, as a later delay would come on top of the first one.
 */
private val MIX_FILTER = buildString {
    append("asetnsamples=n=64:p=0,bass=f=$MIX_BASS_HZ:t=q:w=$MIX_SHELF_Q:g=0,")
    append("treble@middle=f=$MIX_BASS_HZ:t=q:w=$MIX_SHELF_Q:g=0,treble@treble=f=$MIX_TREBLE_HZ:t=q:w=$MIX_SHELF_Q:g=0,")
    append("volume@song=volume='${gliding(1.0)}':eval=frame,asplit[song][send];[send]volume@echo=volume='${gliding(0.0)}':eval=frame[repeat0];")
    val repeats = ECHO_LEVELS.size
    for (repeat in 1..repeats) append("[repeat${repeat - 1}]adelay=delays=0:all=1${if (repeat < repeats) ",asplit[repeat$repeat]" else ""}[heard$repeat];")
    append("[song]${(1..repeats).joinToString("") { "[heard$it]" }}amix=inputs=${repeats + 1}:normalize=0:dropout_transition=0:")
    append("weights='1 ${ECHO_LEVELS.joinToString(" ")}',asetnsamples=n=1024:p=0")
}

/** 80 dB below full level: silent, and within the 96 dB mpv allows. */
private const val SILENT_LEVEL = 0.000_1
