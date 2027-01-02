package me.d3sox.nevumi.playback

import kotlin.math.*

internal class AudioFrameProcessor(sampleRateHz: Int, private val channels: Int, private val effects: AudioEffects,
    replayGainDb: Double = 0.0) {
    private val gain = 10.0.pow((effects.effectivePreampDb + replayGainDb) / 20)
    private val filters: List<Biquad>

    init {
        effects.validate()
        require(sampleRateHz > 0 && channels in 1..32)
        filters = if (effects.enabled) effects.bands.filter { it.gainDb != 0.0 && it.frequencyHz < sampleRateHz / 2.0 }
            .map { Biquad(it, sampleRateHz, channels) } else emptyList()
    }

    fun process(frame: DoubleArray) {
        require(frame.size == channels)
        if (effects.mono && channels > 1) frame.fill(frame.sum() / channels)
        for (channel in frame.indices) {
            var sample = frame[channel] * gain
            for (filter in filters) sample = filter.process(sample, channel)
            frame[channel] = sample
        }
    }
}

/**
 * What a mix makes of a song, as on the mixer of a DJ: how loud its [bass], its [middle] with voices and melodies, and its [treble]
 * with hi-hats and claps are, as factors up to 1. The bass ends at [bassHz], so a song without bass loses more the higher that
 * goes. [echo] is how much of the song goes into an echo that repeats every [echoMs] of the song and dies away by itself.
 */
data class MixSound(val bass: Double, val middle: Double, val treble: Double, val bassHz: Double = MIX_BASS_HZ, val echo: Double = 0.0,
    val echoMs: Double = 0.0) {
    companion object {
        /** A song outside a mix. */
        val WHOLE = MixSound(1.0, 1.0, 1.0)
        val SILENT = MixSound(0.0, 0.0, 0.0)
    }
}

/**
 * What brings a song to its [MixSound]: the volume of its loudest part and three shelves. One takes away the bass, one everything above
 * it, and the last one sets the treble apart from the middle. So a part that stays is left alone while the others go.
 */
internal data class MixGains(private val sound: MixSound) {
    val volume: Double = maxOf(sound.bass, sound.middle, sound.treble)
    val bassDb: Double = shelfDb(sound.bass)
    val middleDb: Double = shelfDb(sound.middle)
    val trebleDb: Double = shelfDb(sound.treble) - middleDb
    private fun shelfDb(part: Double) = if (volume <= 0) 0.0 else 20 * log10((part / volume).coerceAtLeast(DEEPEST_SHELF))
    private companion object {
        /** −24 dB. Deeper shelves would reach far beyond their part of the sound. */
        const val DEEPEST_SHELF = 0.063
    }
}

/** How loud each repeat of the echo in a mix is. They start low, as the next song is heard as well. */
internal val ECHO_LEVELS = listOf(0.45, 0.35, 0.27, 0.2, 0.14, 0.08)

/** Brings a song to its [MixSound] in steps too small to hear. */
internal class MixFilter(private val sampleRateHz: Int, private val channels: Int) {
    private var sound = MixSound.WHOLE
    private var gains = MixGains(sound)
    private var frames = 0
    private val low = Biquad(band(EqualizerKind.LOW_SHELF, 0.0, MIX_BASS_HZ), sampleRateHz, channels)
    private val upper = Biquad(band(EqualizerKind.HIGH_SHELF, 0.0, MIX_BASS_HZ), sampleRateHz, channels)
    private val high = Biquad(band(EqualizerKind.HIGH_SHELF, 0.0, MIX_TREBLE_HZ), sampleRateHz, channels)
    private var echo: Echo? = null
    private fun band(kind: EqualizerKind, gainDb: Double, frequencyHz: Double) = EqualizerBand(frequencyHz, gainDb, MIX_SHELF_Q, kind)

    /** Jumps to [sound], for a song that is not heard yet. */
    fun reset(sound: MixSound) { this.sound = sound; tune() }

    fun process(frame: DoubleArray, target: MixSound) {
        if (sound == target && target == MixSound.WHOLE && echo == null) return
        if (sound != target && frames++ % STEP_FRAMES == 0) {
            sound = MixSound(step(sound.bass, target.bass), step(sound.middle, target.middle), step(sound.treble, target.treble),
                target.bassHz.coerceIn(sound.bassHz * (1 - STEP), sound.bassHz * (1 + STEP)), step(sound.echo, target.echo), target.echoMs)
            tune()
        }
        if (echo == null && sound.echo > 0) echo = Echo((sound.echoMs * sampleRateHz / 1_000).toInt().coerceAtLeast(1), channels)
        for (channel in frame.indices) frame[channel] = gains.volume * high.process(upper.process(low.process(frame[channel], channel), channel), channel)
        echo?.process(frame, sound.echo)
        if (echo?.left == 0) echo = null
    }

    /** For how many frames the echo still sounds. */
    val echoFrames get() = echo?.left ?: 0

    /** Turns [frame] into what is left of the echo after the song. */
    fun ringOut(frame: DoubleArray) {
        frame.fill(0.0)
        echo?.process(frame, 0.0)
    }

    private fun step(from: Double, to: Double) = from + (to - from).coerceIn(-STEP, STEP)

    private fun tune() {
        gains = MixGains(sound)
        low.tune(band(EqualizerKind.LOW_SHELF, gains.bassDb, sound.bassHz))
        upper.tune(band(EqualizerKind.HIGH_SHELF, gains.middleDb, MIX_BASS_HZ))
        high.tune(band(EqualizerKind.HIGH_SHELF, gains.trebleDb, MIX_TREBLE_HZ))
    }

    private companion object {
        const val STEP_FRAMES = 32
        const val STEP = 0.005
    }
}

/** Repeats what it is given every [delay] frames, quieter each time. */
private class Echo(private val delay: Int, private val channels: Int) {
    private val past = FloatArray(delay * ECHO_LEVELS.size * channels)
    private var next = 0
    /** For how many frames there is something to repeat. */
    var left = 0
        private set

    /** Adds the repeats to [frame] and takes [share] of it for later ones. */
    fun process(frame: DoubleArray, share: Double) {
        for (channel in frame.indices) {
            val dry = frame[channel]
            for ((repeat, level) in ECHO_LEVELS.withIndex())
                frame[channel] += level * past[(next - (repeat + 1) * delay * channels).mod(past.size) + channel]
            past[next + channel] = (share * dry).toFloat()
        }
        next = (next + channels) % past.size
        left = if (share > 0) delay * ECHO_LEVELS.size else (left - 1).coerceAtLeast(0)
    }
}

// RBJ biquad equations: https://www.w3.org/TR/audio-eq-cookbook/
private class Biquad(band: EqualizerBand, private val sampleRateHz: Int, channels: Int) {
    private val z1 = DoubleArray(channels)
    private val z2 = DoubleArray(channels)
    private var b0 = 1.0
    private var b1 = 0.0
    private var b2 = 0.0
    private var a1 = 0.0
    private var a2 = 0.0

    init { tune(band) }

    /** Changes the filter while it runs. */
    fun tune(band: EqualizerBand) {
        val amplitude = 10.0.pow(band.gainDb / 40)
        val angle = 2 * PI * band.frequencyHz / sampleRateHz
        val cosine = cos(angle)
        val alpha = sin(angle) / (2 * band.q)
        val shelf = 2 * sqrt(amplitude) * alpha
        val coefficients = when (band.kind) {
            EqualizerKind.PEAK -> doubleArrayOf(1 + alpha * amplitude, -2 * cosine, 1 - alpha * amplitude,
                1 + alpha / amplitude, -2 * cosine, 1 - alpha / amplitude)
            EqualizerKind.LOW_SHELF -> doubleArrayOf(
                amplitude * ((amplitude + 1) - (amplitude - 1) * cosine + shelf),
                2 * amplitude * ((amplitude - 1) - (amplitude + 1) * cosine),
                amplitude * ((amplitude + 1) - (amplitude - 1) * cosine - shelf),
                (amplitude + 1) + (amplitude - 1) * cosine + shelf,
                -2 * ((amplitude - 1) + (amplitude + 1) * cosine),
                (amplitude + 1) + (amplitude - 1) * cosine - shelf)
            EqualizerKind.HIGH_SHELF -> doubleArrayOf(
                amplitude * ((amplitude + 1) + (amplitude - 1) * cosine + shelf),
                -2 * amplitude * ((amplitude - 1) + (amplitude + 1) * cosine),
                amplitude * ((amplitude + 1) + (amplitude - 1) * cosine - shelf),
                (amplitude + 1) - (amplitude - 1) * cosine + shelf,
                2 * ((amplitude - 1) - (amplitude + 1) * cosine),
                (amplitude + 1) - (amplitude - 1) * cosine - shelf)
        }
        b0 = coefficients[0] / coefficients[3]
        b1 = coefficients[1] / coefficients[3]
        b2 = coefficients[2] / coefficients[3]
        a1 = coefficients[4] / coefficients[3]
        a2 = coefficients[5] / coefficients[3]
    }

    fun process(input: Double, channel: Int): Double {
        val output = b0 * input + z1[channel]
        z1[channel] = b1 * input - a1 * output + z2[channel]
        z2[channel] = b2 * input - a2 * output
        return output
    }
}
