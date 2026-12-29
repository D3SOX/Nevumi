package me.d3sox.nevumi.playback

import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** How much of a song [SoundListener] hears, from its middle. */
internal const val SOUND_EXCERPT_MS = 100_000L

/**
 * What a song sounds like, to compare it with others: its average [tone] color, and its [rhythm], which tells how strongly bass, middle and
 * treble repeat after each of [RHYTHM_STEPS] times between a tenth of a second and two seconds. Tempo and groove both show in it, so a two-step beat
 * differs from a straight one of the same tempo.
 */
class SoundProfile internal constructor(internal val tone: FloatArray, internal val rhythm: FloatArray) {
    /** One byte per rhythm value and two per tone value, as text. */
    internal fun encode(): String {
        val bytes = ByteArray(TONES * 2 + RHYTHMS)
        for (index in 0 until TONES) {
            val value = (tone[index] * TONE_SCALE).roundToInt().coerceIn(-32_768, 32_767)
            bytes[2 * index] = (value shr 8).toByte()
            bytes[2 * index + 1] = value.toByte()
        }
        for (index in 0 until RHYTHMS) bytes[TONES * 2 + index] = (rhythm[index] * 255).roundToInt().toByte()
        return bytes.toByteString().base64()
    }

    internal companion object {
        const val TONES = 11
        const val RHYTHM_STEPS = 32
        const val RHYTHMS = 3 * RHYTHM_STEPS
        private const val TONE_SCALE = 200f

        fun decode(text: String): SoundProfile? {
            val bytes = text.decodeBase64()?.takeIf { it.size == TONES * 2 + RHYTHMS } ?: return null
            return SoundProfile(FloatArray(TONES) { ((bytes[2 * it].toInt() shl 8) or (bytes[2 * it + 1].toInt() and 255)) / TONE_SCALE },
                FloatArray(RHYTHMS) { (bytes[TONES * 2 + it].toInt() and 255) / 255f })
        }
    }
}

/** Finds the [SoundProfile] of mono samples at [sourceRate] while a decoder reads them. */
internal class SoundListener(sourceRate: Int) {
    private val decimator = Decimator((sourceRate / 8_000.0).roundToInt().coerceAtLeast(1))
    private val rate = sourceRate.toDouble() / decimator.factor
    private val hop = (rate * HOP_SECONDS).roundToInt()
    private val window = DoubleArray(WINDOW) { 0.5 - 0.5 * cos(2 * PI * it / (WINDOW - 1)) }
    private val fourier = Fourier(WINDOW)
    private val recent = FloatArray(WINDOW)
    private val real = DoubleArray(WINDOW)
    private val imaginary = DoubleArray(WINDOW)
    /** Whether [real] holds a frame that still needs a second one next to it. */
    private var waiting = false
    private val powers = DoubleArray(WINDOW / 2)
    private val levels = DoubleArray(WINDOW / 2)
    private var received = 0L
    private var frames = 0
    private val toneSums = DoubleArray(TONE_BANDS)
    private val toneStarts = IntArray(TONE_BANDS)
    private val toneWeights = toneBands()
    private val edges = IntArray(4) { (ONSET_EDGES_HZ[it] * WINDOW / rate).roundToInt().coerceAtMost(WINDOW / 2) }
    private val onsets = Array(3) { GrowingFloats() }

    fun add(samples: FloatArray, count: Int = samples.size) {
        for (index in 0 until count) if (decimator.add(samples[index])) {
            recent[received++.toInt() and WINDOW - 1] = decimator.value
            if (received >= WINDOW && (received - WINDOW) % hop == 0L) frame()
        }
    }

    /** Two frames share one transform, as each on its own would leave half of it empty. */
    private fun frame() {
        val oldest = received.toInt() and WINDOW - 1
        val real = real
        val imaginary = imaginary
        val powers = powers
        val recent = recent
        val window = window
        val target = if (waiting) imaginary else real
        for (index in 0 until WINDOW) target[index] = recent[oldest + index and WINDOW - 1] * window[index]
        waiting = !waiting
        if (waiting) return
        fourier.transform(real, imaginary)
        for (bin in 0 until WINDOW / 2) powers[bin] = power(real[bin] + real[-bin and WINDOW - 1], imaginary[bin] - imaginary[-bin and WINDOW - 1])
        measure()
        for (bin in 0 until WINDOW / 2) powers[bin] = power(imaginary[bin] + imaginary[-bin and WINDOW - 1], real[bin] - real[-bin and WINDOW - 1])
        measure()
    }

    private fun power(real: Double, imaginary: Double) = (real * real + imaginary * imaginary) / 4

    /** Takes in the [powers] of one frame. */
    private fun measure() {
        val powers = powers
        val levels = levels
        for (band in 0 until TONE_BANDS) {
            val weights = toneWeights[band]
            val first = toneStarts[band]
            var energy = 0.0
            for (index in weights.indices) energy += weights[index] * powers[first + index]
            toneSums[band] += quickLn(energy + SILENCE)
        }
        for (band in 0..2) {
            var rise = 0.0
            for (bin in edges[band] until edges[band + 1]) {
                val level = quickLn(1 + LOUDNESS * sqrt(powers[bin]))
                val more = level - levels[bin]
                if (more > 0) rise += more
                levels[bin] = level
            }
            // Before the first frame there was nothing to compare it with.
            if (frames == 0) rise = 0.0
            onsets[band].add((rise / (edges[band + 1] - edges[band]).coerceAtLeast(1)).toFloat())
        }
        frames++
    }

    /** Null for sounds too short to repeat anything. */
    fun finish(): SoundProfile? {
        if (waiting) {
            // The last frame found no partner, so it is transformed with silence, which is not a frame of the song.
            imaginary.fill(0.0)
            waiting = false
            fourier.transform(real, imaginary)
            for (bin in 0 until WINDOW / 2) powers[bin] = real[bin] * real[bin] + imaginary[bin] * imaginary[bin]
            measure()
        }
        if (frames * hop / rate < MIN_SECONDS) return null
        // The cosine transform keeps the coarse shape of the spectrum; its first value, the loudness, says nothing about the style.
        val tone = FloatArray(SoundProfile.TONES) { order ->
            (0 until TONE_BANDS).sumOf { toneSums[it] / frames * cos(PI * (order + 1) * (it + 0.5) / TONE_BANDS) }.toFloat()
        }
        return SoundProfile(tone, rhythm())
    }

    private fun rhythm(): FloatArray {
        val pattern = FloatArray(SoundProfile.RHYTHMS)
        val step = (LONGEST_SECONDS / SHORTEST_SECONDS).pow(1.0 / SoundProfile.RHYTHM_STEPS)
        val lags = IntArray(SoundProfile.RHYTHM_STEPS + 1) { (SHORTEST_SECONDS * step.pow(it) * rate / hop).toInt() }
        for (band in 0..2) {
            val values = onsets[band].toDoubles()
            val mean = movingMean(values, (0.25 * rate / hop).roundToInt())
            for (index in values.indices) values[index] -= mean[index]
            val energy = values.sumOf { it * it } + 1e-9
            for (place in 0 until SoundProfile.RHYTHM_STEPS) {
                val strongest = (lags[place] until maxOf(lags[place + 1], lags[place] + 1)).maxOf { lag ->
                    var sum = 0.0
                    for (index in lag until values.size) sum += values[index] * values[index - lag]
                    sum / energy
                }
                pattern[band * SoundProfile.RHYTHM_STEPS + place] = strongest.coerceAtLeast(0.0).toFloat()
            }
        }
        val length = sqrt(pattern.sumOf { (it * it).toDouble() }).toFloat()
        if (length > 1e-6f) for (index in pattern.indices) pattern[index] /= length
        return pattern
    }

    /** Overlapping bands that are narrow in the bass and wide in the treble, as hearing is; each adds up to one. Fills [toneStarts] with where they begin. */
    private fun toneBands(): Array<DoubleArray> {
        fun pitch(hz: Double) = 2_595 * log10(1 + hz / 700)
        val places = DoubleArray(TONE_BANDS + 2) { place ->
            val at = pitch(LOWEST_HZ) + (pitch(HIGHEST_HZ) - pitch(LOWEST_HZ)) * place / (TONE_BANDS + 1)
            700 * (10.0.pow(at / 2_595) - 1) * WINDOW / rate
        }
        return Array(TONE_BANDS) { band ->
            val (from, center, to) = places.slice(band..band + 2)
            val weights = (0 until WINDOW / 2).map { it to minOf((it - from) / (center - from), (to - it) / (to - center)) }.filter { it.second > 0 }
                .ifEmpty { listOf(center.roundToInt() to 1.0) }
            val sum = weights.sumOf { it.second }
            toneStarts[band] = weights.first().first
            DoubleArray(weights.size) { weights[it].second / sum }
        }
    }

    private companion object {
        const val WINDOW = 256
        const val HOP_SECONDS = 0.012
        const val TONE_BANDS = 20
        const val LOWEST_HZ = 30.0
        const val HIGHEST_HZ = 3_600.0
        val ONSET_EDGES_HZ = listOf(0.0, 172.0, 1_033.0, 3_675.0)
        const val LOUDNESS = 100.0
        const val SILENCE = 1e-8
        const val MIN_SECONDS = 15
        const val SHORTEST_SECONDS = 0.093
        const val LONGEST_SECONDS = 2.09
    }
}

/** The natural logarithm of a normal, positive [value], within a millionth and several times faster than `ln`. */
internal fun quickLn(value: Double): Double {
    val bits = value.toRawBits()
    val place = (bits shr 44).toInt() and 255
    // How far the value lies from the nearest one in the table, as a part of that.
    val rest = Double.fromBits(bits and 0xF_FFFF_FFFF_FFFFL or ONE_BITS) * LOG_PARTS[place] - 1
    return ((bits shr 52) - 1_023) * LN_2 + LOGS[place] + rest * (1 - rest * (0.5 - rest / 3))
}

private const val ONE_BITS = 0x3FF0_0000_0000_0000L
private const val LN_2 = 0.6931471805599453
private val LOG_PARTS = DoubleArray(256) { 256 / (256.5 + it) }
private val LOGS = DoubleArray(256) { ln((256.5 + it) / 256) }

/** Compares the sound of songs, by any ID, with each other. */
internal class SoundSpace(profiles: Map<String, SoundProfile>) {
    private val ids = profiles.keys.toTypedArray()
    private val places: Array<FloatArray>
    private val indices = HashMap<String, Int>(ids.size * 2).also { for (index in ids.indices) it[ids[index]] = index }
    /** Songs spread over the library, against which [reach] measures how crowded a song's surroundings are. */
    private val sample: IntArray

    init {
        val all = profiles.values.toList()
        // Tone values differ in range, so each is measured in how much songs of this library differ in it.
        val scales = (0 until SoundProfile.TONES).map { index ->
            val sorted = FloatArray(all.size) { all[it].tone[index] }.also { it.sort() }
            if (sorted.isEmpty()) 0f to 1f else sorted[sorted.size / 2] to (sorted[sorted.size * 3 / 4] - sorted[sorted.size / 4]).coerceAtLeast(1e-3f)
        }
        places = Array(all.size) { song ->
            FloatArray(SoundProfile.TONES + SoundProfile.RHYTHMS) { index ->
                if (index < SoundProfile.TONES) ((all[song].tone[index] - scales[index].first) / scales[index].second).coerceIn(-4f, 4f) * TONE_WEIGHT
                else all[song].rhythm[index - SoundProfile.TONES] * RHYTHM_WEIGHT
            }
        }
        val count = minOf(SAMPLE, ids.size)
        sample = IntArray(count) { (it.toLong() * ids.size / count).toInt() }
    }

    val size: Int get() = ids.size

    /** Up to [count] songs that [fits] and that sound most like [id], the closest first; empty when its sound is not known. */
    fun closest(id: String, count: Int, fits: (String) -> Boolean): List<String> {
        val seed = indices[id] ?: return emptyList()
        val distances = FloatArray(places.size) { distance(seed, it) }
        // Some songs lie close to everything. Measured by how close their other neighbors are, they stop appearing in every list.
        return places.indices.filter { it != seed && fits(ids[it]) }.sortedBy { distances[it] }.take(count * 2)
            .map { it to distances[it] / sqrt(reach(it)) }.sortedBy { it.second }.take(count).map { ids[it.first] }
    }

    private fun reach(song: Int): Float {
        val near = FloatArray(sample.size) { distance(song, sample[it]) }.also { it.sort() }
        return near[(near.size * NEAR).toInt().coerceAtMost(near.size - 1)].coerceAtLeast(1e-3f)
    }

    private fun distance(a: Int, b: Int): Float {
        val left = places[a]
        val right = places[b]
        var sum = 0f
        for (index in left.indices) { val difference = left[index] - right[index]; sum += difference * difference }
        return sqrt(sum)
    }

    private companion object {
        /** Groove tells styles apart far better than tone color does. */
        const val RHYTHM_WEIGHT = 3f
        const val TONE_WEIGHT = 0.18f
        const val SAMPLE = 400
        const val NEAR = 0.02
    }
}
