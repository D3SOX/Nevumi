package me.d3sox.nevumi.playback

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Metadata
import androidx.media3.extractor.metadata.icy.IcyInfo
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.coroutines.resume
import kotlin.time.TimeSource
import kotlin.uuid.Uuid
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Protocol

/** A local decoder. The owning session coordinates audio focus for all overlapping decoders. */
@UnstableApi
class AndroidExoPlaybackEngine(context: Context, private val outputMonitor: AudioProcessor? = null) : PlaybackEngine {
    private val appContext = context.applicationContext
    private val detailsScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var detailsJob: Job? = null
    private var detailsSource: String? = null
    private var fileAudioInfo: AudioInfo? = null
    private val main = Handler(Looper.getMainLooper())
    private val effects = AtomicReference(AudioEffects())
    private val replayGain = AtomicReference(ReplayGain())
    /** The levels of the song and of its bass in a mix. */
    @Volatile private var mix = 1.0 to 1.0
    private val clock = OutputClock()
    @Volatile private var automix = false
    override fun setAutomix(enabled: Boolean) { automix = enabled }
    private var volume = 1.0
    private var fade = 1.0
    private var speed = 1.0
    private var pitch = 1.0
    private var tempo = 1.0
    private val mutableStatus = MutableStateFlow(PlaybackStatus())
    override val status = mutableStatus.asStateFlow()
    private val mutableAudioLevel = MutableStateFlow(0f)
    override val audioLevel = mutableAudioLevel.asStateFlow()
    private val beats = BeatMeter()
    private val meter = AudioLevelProcessor(beats)
    private var following: Job? = null
    override fun setAudioLevelEnabled(enabled: Boolean) {
        main.post {
            following?.cancel()
            mutableAudioLevel.value = 0f
            following = if (enabled) detailsScope.launch {
                while (true) {
                    mutableAudioLevel.value = position(clock.readOutput)?.let { beats.at(it.now()) } ?: 0f
                    delay(16)
                }
            } else null
        }
    }
    private var player: ExoPlayer? = null
    private val pending = mutableListOf<ExoPlayer.() -> Unit>()
    private var closed = false
    private var playbackId: String? = null
    private var playbackEntry: String? = null
    private var repeatMode = RepeatMode.OFF
    private var repeatPlays: Int? = null
    private var repeatedEntry: String? = null
    private var repeatStarted = false
    /** The ICY title an internet radio stream announced last; ExoPlayer requests these titles for every progressive stream. */
    private var streamTitle: String? = null
    private val listener = object : Player.Listener {
        // The code only: the message can name the address of a stream.
        override fun onPlayerError(error: PlaybackException) { Log.w("NevumiPlayback", error.errorCodeName) }
        override fun onMetadata(metadata: Metadata) {
            val title = (0 until metadata.length()).firstNotNullOfOrNull { (metadata[it] as? IcyInfo)?.title?.trim() } ?: return
            streamTitle = title.takeIf { it.isNotEmpty() }
            player?.let(::publish)
        }
        override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
            streamTitle = null
            val entry = item?.mediaId
            if (entry != playbackEntry || reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) {
                playbackEntry = entry
                playbackId = entry?.let { Uuid.random().toString() }
            }
            val remaining = repeatPlays ?: return
            if (entry != repeatedEntry) {
                repeatPlays = null
                repeatMode = RepeatMode.OFF
            } else if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) {
                repeatPlays = (remaining - 1).coerceAtLeast(1)
            }
        }
        override fun onEvents(player: Player, events: Player.Events) {
            if ((repeatMode == RepeatMode.OFF || repeatPlays == 1) && player.repeatMode != Player.REPEAT_MODE_OFF)
                player.repeatMode = Player.REPEAT_MODE_OFF
            publish(player)
        }
    }
    // Only a playing song moves its position; a paused decoder is polled slowly and published by events and commands.
    private val progress = object : Runnable {
        override fun run() {
            if (!closed) {
                val current = player?.also(::publish)
                main.postDelayed(this, if (current == null || current.isPlaying || current.playWhenReady) 50 else 500)
            }
        }
    }

    private var bitPerfect = false

    private val sources = DefaultDataSource.Factory(appContext, OkHttpDataSource.Factory { streamHttp.newCall(it) })

    private fun createPlayer() = ExoPlayer.Builder(appContext,
        NevumiAudioRenderersFactory(appContext, outputMonitor, effects::get, meter, replayGain::get, { mix }, bitPerfect, clock = clock, exactPositions = { automix }),
        DefaultMediaSourceFactory(sources, ExactMp3Extractors(sources) { automix }))
        .setLoadControl(localFileLoadControl())
        .setAudioAttributes(AudioAttributes.Builder().setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .setUsage(C.USAGE_MEDIA).build(), false).build().also { created ->
            created.addListener(listener)
            created.addAnalyticsListener(AudioUnderrunRecorder(appContext, created))
        }

    init {
        onMain {
            if (!closed) try {
                val created = createPlayer()
                player = created
                pending.forEach { it(created) }
                pending.clear()
                progress.run()
            } catch (_: Exception) {
                mutableStatus.update { it.copy(error = "Could not start the audio decoder") }
            }
        }
    }

    /** The audio sink is fixed when a player is built, so switching rebuilds the player and continues where it was. */
    override fun setBitPerfectOutput(enabled: Boolean) = onMain {
        if (closed || bitPerfect == enabled) return@onMain
        bitPerfect = enabled
        rebuild()
    }

    /** Media3 keeps an open output when a DAC connects, so a new player lets the DAC's bit-perfect mixer take over. */
    private val dacs = object : AudioDeviceCallback() {
        private var listed = false
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
            // The first call lists the outputs connected before registration.
            if (!listed) { listed = true; return }
            if (bitPerfect && !closed && added.any { it.isSink && (it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET) }) rebuild()
        }
    }

    init { appContext.getSystemService(AudioManager::class.java).registerAudioDeviceCallback(dacs, main) }

    private fun rebuild() {
        val previous = player ?: return
        val items = (0 until previous.mediaItemCount).map(previous::getMediaItemAt)
        val index = previous.currentMediaItemIndex
        val position = previous.currentPosition
        val repeat = previous.repeatMode
        val volume = previous.volume
        val parameters = previous.playbackParameters
        // Bit-perfect output never skips silence, so the new player starts without it before the setting arrives.
        val skipSilence = previous.skipSilenceEnabled && !bitPerfect
        val playWhenReady = previous.playWhenReady
        // The level meter belongs to one audio sink at a time, so the old player goes first.
        previous.removeListener(listener)
        previous.release()
        player = null
        val replacement = try { createPlayer() } catch (_: Exception) {
            mutableStatus.update { it.copy(error = "Could not start the audio decoder") }
            return
        }
        replacement.repeatMode = repeat
        replacement.volume = volume
        replacement.playbackParameters = parameters
        replacement.skipSilenceEnabled = skipSilence
        if (items.isNotEmpty()) {
            replacement.setMediaItems(items, index, position)
            replacement.prepare()
        }
        replacement.playWhenReady = playWhenReady
        player = replacement
        publish(replacement)
    }

    private fun publish(player: Player) {
        if (repeatPlays != null && player.playbackState == Player.STATE_READY) repeatStarted = true
        if (repeatStarted && player.playbackState == Player.STATE_ENDED) {
            repeatPlays = null
            repeatMode = RepeatMode.OFF
            repeatStarted = false
        }
        val item = player.currentMediaItem
        val uri = item?.localConfiguration?.uri
        if (uri?.toString() != detailsSource) {
            detailsJob?.cancel()
            detailsSource = uri?.toString()
            fileAudioInfo = null
            if (uri != null && uri.scheme in listOf(null, "file", "content")) {
                val source = detailsSource
                detailsJob = detailsScope.launch {
                    val info = withContext(Dispatchers.IO) { readFileAudioInfo(uri) }
                    if (!closed && detailsSource == source) { fileAudioInfo = info; this@AndroidExoPlaybackEngine.player?.let(::publish) }
                }
            }
        }
        val format = this.player?.audioFormat
        val info = if (player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_ENDED) {
            (fileAudioInfo?.format ?: audioFormatName(format?.sampleMimeType, uri?.toString()))?.let { name ->
                AudioInfo(name, fileAudioInfo?.bitrateBitsPerSecond ?: format?.averageBitrate?.toLong()?.takeIf { it > 0 },
                    format?.sampleRate?.takeIf { it > 0 } ?: fileAudioInfo?.sampleRateHz)
            }
        } else null
        mutableStatus.value = PlaybackStatus(trackId = item?.mediaMetadata?.extras?.getString("trackId"),
            playing = player.isPlaying, positionMs = player.currentPosition.coerceAtLeast(0),
            durationMs = player.duration.takeUnless { it == C.TIME_UNSET || item?.mediaMetadata?.extras?.getBoolean("live") == true } ?: 0,
            ended = player.playbackState == Player.STATE_ENDED, error = player.playerError?.let(::describe),
            entryId = item?.mediaId, sourceId = item?.mediaMetadata?.extras?.getString("sourceId"),
            volume = volume, speed = player.playbackParameters.speed.toDouble(),
            pitch = player.playbackParameters.pitch.toDouble(), playWhenReady = player.playWhenReady,
            repeatMode = repeatMode, repeatPlays = repeatPlays, playbackId = playbackId, audioEffects = effects.get(), audioInfo = info,
            streamTitle = streamTitle)
    }

    private fun readFileAudioInfo(uri: Uri): AudioInfo? {
        val reader = MediaMetadataRetriever()
        return try {
            if (uri.scheme == "content") reader.setDataSource(appContext, uri)
            else reader.setDataSource(if (uri.scheme == "file") uri.path else uri.toString())
            val name = audioFormatName(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE), uri.toString()) ?: return null
            AudioInfo(name, reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()?.takeIf { it > 0 },
                runCatching { reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE) }.getOrNull()?.toIntOrNull()?.takeIf { it > 0 })
        } catch (_: Exception) { null }
        finally { reader.release() }
    }

    private fun mediaItem(track: PlayableTrack) = MediaItem.Builder().setMediaId(track.entryId).setUri(track.location)
        .setMediaMetadata(MediaMetadata.Builder().setTitle(track.title).setArtist(track.artist)
            .setExtras(Bundle().apply { putString("trackId", track.id); putString("sourceId", track.sourceId); putBoolean("live", track.live) }).build()).build()

    override fun load(track: PlayableTrack, positionMs: Long, play: Boolean) = loadQueue(listOf(track), 0, positionMs, play)
    override fun loadQueue(tracks: List<PlayableTrack>, startIndex: Int, positionMs: Long, play: Boolean) {
        require(startIndex in tracks.indices)
        command {
            val selected = tracks[startIndex]
            detailsJob?.cancel()
            detailsSource = null
            fileAudioInfo = null
            val previous = mutableStatus.value
            playbackId = previous.playbackId.takeIf { previous.entryId == selected.entryId && previous.sourceId != selected.sourceId }
                ?: Uuid.random().toString()
            playbackEntry = selected.entryId
            streamTitle = null
            repeatedEntry = selected.entryId.takeIf { repeatPlays != null }
            repeatStarted = false
            setMediaItems(tracks.map(::mediaItem), startIndex, positionMs.coerceAtLeast(0))
            prepare()
            playWhenReady = play
        }
    }
    override fun updateQueue(tracks: List<PlayableTrack>) = command {
        val current = currentMediaItem
        val destination = tracks.indexOfFirst { it.entryId == current?.mediaId }
        val updated = tracks.map(::mediaItem)
        if (current == null || destination < 0) {
            replaceMediaItems(0, mediaItemCount, updated)
        } else {
            val track = tracks[destination]
            val sourceId = if (current.localConfiguration?.uri.toString() != track.location)
                current.mediaMetadata.extras?.getString("sourceId") else track.sourceId
            val metadata = current.mediaMetadata.buildUpon().setTitle(track.title).setArtist(track.artist)
                .setExtras(Bundle().apply { putString("trackId", track.id); putString("sourceId", sourceId); putBoolean("live", track.live) }).build()
            // Keep the current media source and decoder; replace each surrounding range in one operation.
            replaceMediaItem(currentMediaItemIndex, current.buildUpon().setMediaMetadata(metadata).build())
            replaceMediaItems(0, currentMediaItemIndex, updated.take(destination))
            replaceMediaItems(destination + 1, mediaItemCount, updated.drop(destination + 1))
        }
    }
    override fun play() = command { play() }
    override fun pause() = command { pause(); mutableAudioLevel.value = 0f }
    override fun seek(positionMs: Long) = command { seekTo(positionMs.coerceAtLeast(0)) }
    override fun setVolume(volume: Double) {
        require(volume.isFinite())
        command { this@AndroidExoPlaybackEngine.volume = volume.coerceIn(0.0, 1.0); applyVolume() }
    }
    override fun setFade(level: Double) = command { fade = level.coerceIn(0.0, 1.0); applyVolume() }
    private fun ExoPlayer.applyVolume() { volume = (this@AndroidExoPlaybackEngine.volume * fade).toFloat() }
    override fun setMix(level: Double, bass: Double) { mix = level to bass }
    override fun setSpeed(speed: Double) {
        require(speed in 0.5..2.0)
        command { this@AndroidExoPlaybackEngine.speed = speed; applyTempo() }
    }
    override fun setPitch(pitch: Double) {
        require(pitch in 0.5..2.0)
        command { this@AndroidExoPlaybackEngine.pitch = pitch; applyTempo() }
    }
    override fun setTempo(factor: Double) = command { tempo = factor; applyTempo() }
    override val startLatencyMs get() = 60L
    /** What the audio track has buffered still plays at the old tempo. */
    override val latencyMs get() = 700L
    // Media3 only resamples while speed and pitch are the same, which keeps every beat in place.
    private fun ExoPlayer.applyTempo() {
        val parameters = PlaybackParameters((speed * tempo).toFloat(), (pitch * tempo).toFloat())
        if (playbackParameters != parameters) playbackParameters = parameters
    }
    override suspend fun position() = position(clock.read)
    private suspend fun position(read: (() -> Long?)?): PlaybackPosition? {
        val (looper, rate) = withContext(Dispatchers.Main.immediate) {
            player?.takeIf { it.isPlaying && !closed }?.let { it.playbackLooper to it.playbackParameters.speed.toDouble() }
        } ?: return null
        // A player released meanwhile never answers.
        return withTimeoutOrNull(200) {
            suspendCancellableCoroutine { answer ->
                Handler(looper).post {
                    val position = read?.invoke()
                    answer.resume(position?.let { PlaybackPosition(it / 1_000.0, TimeSource.Monotonic.markNow(), rate) })
                }
            }
        }
    }
    override suspend fun setAudioEffects(effects: AudioEffects) {
        effects.validate()
        this.effects.set(effects)
        mutableStatus.update { it.copy(audioEffects = effects) }
    }
    override fun setReplayGain(replayGain: ReplayGain) {
        replayGain.validate()
        this.replayGain.set(replayGain)
    }
    // ExoPlayer keeps reporting positions in the file, which the waveforms, seeking and crossfades rely on.
    override fun setSkipSilence(enabled: Boolean) = command { skipSilenceEnabled = enabled }
    override fun setRepeat(mode: RepeatMode, playCount: Int?) {
        require(playCount == null || mode == RepeatMode.ONE && playCount > 0)
        command {
            this@AndroidExoPlaybackEngine.repeatMode = mode
            repeatPlays = playCount
            repeatedEntry = currentMediaItem?.mediaId.takeIf { playCount != null }
            repeatStarted = false
            repeatMode = when (mode) {
                RepeatMode.OFF -> Player.REPEAT_MODE_OFF
                RepeatMode.ONE -> if (playCount == 1) Player.REPEAT_MODE_OFF else Player.REPEAT_MODE_ONE
                RepeatMode.ALL -> Player.REPEAT_MODE_ALL
            }
        }
    }
    private fun command(operation: ExoPlayer.() -> Unit) = onMain {
        if (!closed) player?.let { operation(it); publish(it) } ?: run { pending += operation }
    }
    private fun onMain(operation: () -> Unit) {
        if (Looper.myLooper() == main.looper) operation() else main.post { operation() }
    }
    override fun close() = onMain {
        if (!closed) {
            closed = true
            appContext.getSystemService(AudioManager::class.java).unregisterAudioDeviceCallback(dacs)
            detailsScope.cancel()
            main.removeCallbacks(progress)
            pending.clear()
            player?.release()
            player = null
        }
    }
}

private fun describe(error: PlaybackException) = when (error.errorCode) {
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED, PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
    PlaybackException.ERROR_CODE_DECODING_FAILED, PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES -> "This file is damaged or not supported"
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "Could not reach the server"
    else -> "This song could not be played"
}

/**
 * Opens streams for all decoders. Media3's own client waits eight seconds for a server's IPv6 address that does not answer before it
 * tries the IPv4 one, while OkHttp tries the next address after a quarter of a second. HTTP/2 would send all songs over one
 * connection, where the rest of a skipped song still arrives before the next one starts. Like Media3's client, this one does not
 * follow redirects between HTTPS and HTTP.
 */
private val streamHttp by lazy { OkHttpClient.Builder().protocols(listOf(Protocol.HTTP_1_1)).followSslRedirects(false).build() }

/**
 * Media3 reads a local file again only once less than a second of it is buffered. Behind Bluetooth's output latency the
 * decoder then runs dry before the next chunk is read, which drops about a second of audio every 50 seconds of a song.
 * Reading again at ten seconds leaves the chunk time to arrive.
 */
@UnstableApi
private fun localFileLoadControl() = DefaultLoadControl.Builder().setBufferDurationsMsForLocalPlayback(LOCAL_MIN_BUFFER_MS,
    DefaultLoadControl.DEFAULT_MAX_BUFFER_FOR_LOCAL_PLAYBACK_MS, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_FOR_LOCAL_PLAYBACK_MS,
    DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_FOR_LOCAL_PLAYBACK_MS).build()

private const val LOCAL_MIN_BUFFER_MS = 10_000
