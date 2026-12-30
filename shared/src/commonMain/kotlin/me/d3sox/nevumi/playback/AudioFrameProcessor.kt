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
 * What brings a song to [level] and its bass to the level [bass]: a volume and what the shelves then take from the bass or
 * from the rest. Nothing is ever raised, as a song at full scale would clip.
 */
internal data class MixGains(private val level: Double, private val bass: Double) {
    val volume: Double get() = maxOf(level, bass)
    val bassDb: Double get() = shelfDb(bass)
    val restDb: Double get() = shelfDb(level)
    // Deeper shelves would reach far beyond the bass and thin out voices as well.
    private fun shelfDb(part: Double) = if (volume <= 0) 0.0 else 20 * log10((part / volume).coerceAtLeast(DEEPEST_SHELF))
    private companion object {
        /** −24 dB. */
        const val DEEPEST_SHELF = 0.063
    }
}

/** Sets the levels of a song and its bass in steps too small to hear. */
internal class MixFilter(sampleRateHz: Int, channels: Int) {
    private var level = 1.0
    private var bass = 1.0
    private var volume = 1.0
    private var frames = 0
    private val low = Biquad(band(EqualizerKind.LOW_SHELF, 0.0), sampleRateHz, channels)
    private val high = Biquad(band(EqualizerKind.HIGH_SHELF, 0.0), sampleRateHz, channels)
    private fun band(kind: EqualizerKind, gainDb: Double) = EqualizerBand(MIX_BASS_HZ, gainDb, MIX_BASS_Q, kind)

    /** Jumps to the levels, for a song that is not heard yet. */
    fun reset(level: Double, bass: Double) { this.level = level; this.bass = bass; tune() }

    fun process(frame: DoubleArray, targetLevel: Double, targetBass: Double) {
        val settled = level == targetLevel && bass == targetBass
        if (settled && level == 1.0 && bass == 1.0) return
        if (!settled && frames++ % STEP_FRAMES == 0) {
            level += (targetLevel - level).coerceIn(-STEP, STEP)
            bass += (targetBass - bass).coerceIn(-STEP, STEP)
            tune()
        }
        for (channel in frame.indices) frame[channel] = volume * high.process(low.process(frame[channel], channel), channel)
    }

    private fun tune() {
        val gains = MixGains(level, bass)
        volume = gains.volume
        low.tune(band(EqualizerKind.LOW_SHELF, gains.bassDb))
        high.tune(band(EqualizerKind.HIGH_SHELF, gains.restDb))
    }

    private companion object {
        const val STEP_FRAMES = 32
        const val STEP = 0.005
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
