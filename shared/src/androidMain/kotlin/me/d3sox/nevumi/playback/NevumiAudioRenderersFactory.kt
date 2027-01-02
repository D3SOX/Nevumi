package me.d3sox.nevumi.playback

import android.content.Context
import android.os.Build
import android.os.Handler
import androidx.media3.common.Format
import androidx.media3.common.Metadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessorChain
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.extractor.metadata.id3.InternalFrame
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import androidx.media3.extractor.metadata.vorbis.VorbisComment
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

private val flatEffects = AudioEffects()
private val noReplayGain = ReplayGain()

@UnstableApi
class NevumiAudioRenderersFactory(context: Context, private val outputMonitor: AudioProcessor? = null,
    private val effects: () -> AudioEffects = { flatEffects }, private val energyMonitor: AudioLevelProcessor? = null,
    private val replayGain: () -> ReplayGain = { noReplayGain }, private val mix: () -> MixSound = { MixSound.WHOLE }, private val bitPerfect: Boolean = false,
    private val bitPerfectOutput: (Context) -> AudioOutputProvider = ::usbBitPerfectOutput,
    private val clock: OutputClock = OutputClock(), private val exactPositions: () -> Boolean = { false }) : DefaultRenderersFactory(context) {
    override fun buildAudioRenderers(context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean, audioSink: AudioSink, eventHandler: Handler, eventListener: AudioRendererEventListener, out: ArrayList<Renderer>) {
        // Automix gives every song and every seek a new decoder. One that is only flushed no longer leaves out the silence an encoder put
        // before the song, and an Opus decoder then leaves out 80 ms of sound, so the position would not be what is heard.
        out += object : MediaCodecAudioRenderer(context, codecAdapterFactory, mediaCodecSelector, enableDecoderFallback, eventHandler, eventListener, audioSink) {
            override fun shouldReleaseCodecInsteadOfFlushing() = super.shouldReleaseCodecInsteadOfFlushing() || exactPositions()
            override fun canReuseCodec(codecInfo: MediaCodecInfo, oldFormat: Format, newFormat: Format, isAdaptiveFormatChange: Boolean): DecoderReuseEvaluation =
                if (exactPositions()) DecoderReuseEvaluation(codecInfo.name, oldFormat, newFormat, DecoderReuseEvaluation.REUSE_RESULT_NO,
                    DecoderReuseEvaluation.DISCARD_REASON_APP_OVERRIDE)
                else super.canReuseCodec(codecInfo, oldFormat, newFormat, isAdaptiveFormatChange)
        }
    }

    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParameters: Boolean): AudioSink {
        // The renderer configures the sink when a track's first decoded audio arrives, after the previous track's audio
        // has passed the effects processor, so the gain switches exactly at the track boundary.
        val tags = AtomicReference<ReplayGainTags?>()
        var songEnds = false
        val effectsProcessor = EffectsAudioProcessor(effects, { replayGain().gainDb(tags.get()) }, mix, { songEnds })
        val processing = DefaultAudioSink.DefaultAudioProcessorChain(*listOfNotNull(effectsProcessor, energyMonitor).toTypedArray())
        val visualizer = VisualizerAudioProcessor()
        val tempoSteps = TempoStepProcessor()
        val chain = object : AudioProcessorChain by processing {
            override fun getAudioProcessors(): Array<AudioProcessor> = processing.audioProcessors + listOfNotNull(tempoSteps, outputMonitor, visualizer)
            override fun applyPlaybackParameters(playbackParameters: PlaybackParameters): PlaybackParameters {
                // Media3 does not resample for less than this.
                tempoSteps.resampling = maxOf(abs(playbackParameters.speed - 1), abs(playbackParameters.pitch - 1)) >= 0.0001f
                return processing.applyPlaybackParameters(playbackParameters)
            }
        }
        // Float output asks decoders for float samples, which skip the processors: 24-bit songs keep every bit. 16-bit PCM still passes
        // the chain, so bit-perfect output leaves the app's processors out. Nothing changes the samples except the 20 ms fade-in
        // DefaultAudioSink always applies when it opens an output, on start and after seeks. 32-bit integer PCM is the exception:
        // its float samples keep 24 bits, so its lowest bits are rounded before the DAC gets them.
        val bitPerfectSink = bitPerfect && Build.VERSION.SDK_INT >= 34
        val sink = DefaultAudioSink.Builder(context).apply {
            if (bitPerfectSink) setAudioProcessorChain(DefaultAudioSink.DefaultAudioProcessorChain()).setEnableFloatOutput(true)
                .setAudioOutputProvider(bitPerfectOutput(context))
            else setAudioProcessorChain(chain).setEnableFloatOutput(false)
        }.setEnableAudioOutputPlaybackParameters(false).build()
        return object : ForwardingAudioSink(sink) {
            private var streamOffsetUs = 0L
            init {
                clock.readOutput = { super.getCurrentPositionUs(false).takeIf { it != AudioSink.CURRENT_POSITION_NOT_SET } }
                clock.read = { clock.readOutput?.invoke()?.minus(streamOffsetUs) }
            }
            override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) { streamOffsetUs = outputStreamOffsetUs; super.setOutputStreamOffsetUs(outputStreamOffsetUs) }
            override fun configure(config: AudioSink.AudioSinkConfig) {
                tags.set(config.format.metadata?.replayGainTags())
                paddingUs = config.format.encoderDelay.coerceAtLeast(0) * 1_000_000L / config.format.sampleRate.coerceAtLeast(1)
                firstTimeUs = null
                super.configure(config)
            }
            /** The silence an encoder put before the song, which the sink cuts from its first buffers. */
            private var paddingUs = 0L
            private var firstTimeUs: Long? = null
            override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
                // Without a change of tempo the sink counts what it played, which leaves the padding out. Each change starts the count
                // from the time of the next buffer, though, and that time includes the padding.
                val first = firstTimeUs ?: presentationTimeUs.also { firstTimeUs = it }
                val timeUs = if (presentationTimeUs == first) first else presentationTimeUs - paddingUs
                energyMonitor?.startBuffer(timeUs)
                songEnds = false
                // What goes through the processors now is heard once all that is buffered before it has played.
                return super.handleBuffer(buffer, timeUs, encodedAccessUnitCount).also { taken -> if (taken) clock.measure(timeUs, playbackParameters.speed) }
            }
            override fun playToEndOfStream() { songEnds = true; super.playToEndOfStream() }
            override fun flush() { super.flush(); paddingUs = 0; firstTimeUs = null }
        }
    }
}

/**
 * Reads the song's position in microseconds from the audio output. Media3 itself only updates the player's position a few times
 * a second, which is too coarse to match beats. Only the playback thread may [read] it.
 */
class OutputClock {
    @Volatile internal var read: (() -> Long?)? = null
    /** The same on the output's own timeline, which goes on from song to song. */
    @Volatile internal var readOutput: (() -> Long?)? = null
    /** How long it takes until a change of the filters is heard, which depends on the device. */
    @Volatile internal var latencyMs = 700L
        private set

    /** What was just processed is at [processedUs] of a song that plays at [speed]. */
    internal fun measure(processedUs: Long, speed: Float) {
        val heardUs = readOutput?.invoke() ?: return
        latencyMs = ((processedUs - heardUs) / speed / 1_000).toLong().coerceIn(100, 1_000)
    }
}

@UnstableApi
private fun usbBitPerfectOutput(context: Context): AudioOutputProvider =
    if (Build.VERSION.SDK_INT >= 34) BitPerfectAudioOutputProvider(AudioTrackAudioOutputProvider.Builder(context).build(), UsbBitPerfectMixers(context))
    else AudioTrackAudioOutputProvider.Builder(context).build()

private fun Metadata.replayGainTags(): ReplayGainTags? = replayGainTags((0 until length()).mapNotNull { index ->
    when (val entry = get(index)) {
        is VorbisComment -> entry.key to entry.value
        is TextInformationFrame -> entry.description?.let { it to entry.value }
        is InternalFrame -> entry.description to entry.text
        else -> null
    }
})
