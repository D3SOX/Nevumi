package me.d3sox.nevumi.playback

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Listens to a song while a decoder reads it and finds its [SongRhythm]. Samples arrive in mono at [sourceRate] from the
 * start of the song. It keeps a few numbers per 5 ms instead of the audio, so a long song needs little memory.
 */
internal class RhythmAnalyzer(sourceRate: Int) {
    private val decimator = Decimator((sourceRate / ANALYSIS_RATE).roundToInt().coerceAtLeast(1))
    private val rate = sourceRate.toDouble() / decimator.factor
    private val hop = (rate * FRAME_SECONDS).roundToInt()
    private val frameMs = 1_000 * hop / rate
    /** A sound shows as a rise once it reaches the loud middle of the window, so a frame stands for that moment. */
    private val frameOffsetMs = 1_000 * ONSET_IN_WINDOW * WINDOW / rate - 1_000.0 * decimator.delay / sourceRate

    private val window = DoubleArray(WINDOW) { 0.5 - 0.5 * cos(2 * PI * it / (WINDOW - 1)) }
    private val fourier = Fourier(WINDOW)
    private val recent = FloatArray(WINDOW)
    private var received = 0L
    private val real = DoubleArray(WINDOW)
    private val imaginary = DoubleArray(WINDOW)
    private var pending = false
    private val edges = ONSET_EDGES_HZ.map { (it * WINDOW / rate).roundToInt().coerceAtMost(WINDOW / 2) }
    private val energyEdges = ENERGY_EDGES_HZ.map { (it * WINDOW / rate).roundToInt().coerceAtMost(WINDOW / 2) }
    /** The logarithmic spectra of the last two frames; a rise is measured against the one before the last. */
    private val history = Array(2) { DoubleArray(WINDOW / 2) }
    private var frames = 0
    private val onsets = Array(3) { GrowingFloats() }
    private val energies = Array(ENERGY_BANDS) { GrowingFloats() }
    private val harmony = KeyListener(rate)
    private var tooLong = false

    fun add(samples: FloatArray, count: Int = samples.size) {
        if (tooLong) return
        for (index in 0 until count) if (decimator.add(samples[index])) listen(decimator.value)
        if (frames * frameMs > MAX_SONG_MS) tooLong = true
    }

    private fun listen(sample: Float) {
        harmony.add(sample)
        recent[(received % WINDOW).toInt()] = sample
        received++
        if (received < WINDOW || (received - WINDOW) % hop != 0L) return
        // A complex transform takes two real frames at once.
        val target = if (pending) imaginary else real
        val oldest = (received % WINDOW).toInt()
        for (index in 0 until WINDOW) target[index] = recent[(oldest + index) % WINDOW] * window[index]
        if (pending) transformPair(both = true)
        pending = !pending
    }

    private fun transformPair(both: Boolean) {
        if (!both) imaginary.fill(0.0)
        fourier.transform(real, imaginary)
        frame { bin -> square(real[bin] + real[(WINDOW - bin) % WINDOW], imaginary[bin] - imaginary[(WINDOW - bin) % WINDOW]) }
        if (both) frame { bin -> square(imaginary[bin] + imaginary[(WINDOW - bin) % WINDOW], real[(WINDOW - bin) % WINDOW] - real[bin]) }
    }

    /** The power of one of the two packed frames, whose parts are sums of mirrored bins and so twice too large. */
    private fun square(a: Double, b: Double) = (a * a + b * b) / 4

    private inline fun frame(power: (Int) -> Double) {
        val past = history[frames % 2]
        val energy = DoubleArray(ENERGY_BANDS)
        val rise = DoubleArray(3)
        var band = 0
        var energyBand = 0
        for (bin in edges.first() until WINDOW / 2) {
            while (band < 2 && bin >= edges[band + 1]) band++
            while (energyBand < ENERGY_BANDS - 1 && bin >= energyEdges[energyBand + 1]) energyBand++
            val value = power(bin)
            energy[energyBand] += value
            val level = ln1p(LOUDNESS * 2 / WINDOW * sqrt(value))
            if (frames >= 2 && level > past[bin]) rise[band] += level - past[bin]
            past[bin] = level
        }
        for (index in 0..2) onsets[index].add((rise[index] / (edges[index + 1] - edges[index]).coerceAtLeast(1)).toFloat())
        if (frames % 2 == 0) for (index in 0 until ENERGY_BANDS) energies[index].add(energy[index].toFloat())
        frames++
    }

    fun finish(): SongRhythm {
        if (pending) { transformPair(both = false); pending = false }
        if (tooLong || frames * frameMs < MIN_SONG_MS) return SongRhythm()
        return SongRhythm(harmony.key(), beats())
    }

    private fun beats(): BeatGrid? {
        val parts = onsets.map { evenedOut(it.toDoubles()) }
        val pulse = DoubleArray(frames) { parts[0][it] / 2 + parts[1][it] + parts[2][it] }
        val tempo = TempoSearch(pulse, 1_000 / frameMs).best() ?: return null
        if (tempo.steadiness < MIN_STEADINESS) return null
        val beatFrames = 60_000 / tempo.bpm / frameMs
        val sections = SongSections(energies.map { it.toDoubles() }, beatFrames / 2)
        val phase = BeatPhase(parts, beatFrames).find(sections) ?: return null
        return sections.grid(phase, frameMs, frameOffsetMs, parts)
    }

    /** Removes slow loudness changes, so quiet and loud parts count the same. */
    private fun evenedOut(values: DoubleArray): DoubleArray {
        val second = 1_000 / frameMs
        val mean = movingMean(values, (second / 2).toInt())
        val spread = movingMean(DoubleArray(values.size) { (values[it] - mean[it]).pow(2) }, (2 * second).toInt())
        for (index in spread.indices) spread[index] = sqrt(spread[index])
        val floor = spread.average() / 10 + 1e-9
        return DoubleArray(values.size) { (values[it] - mean[it]) / (spread[it] + floor) }
    }

    private companion object {
        const val ANALYSIS_RATE = 8_000.0
        const val FRAME_SECONDS = 0.005
        const val WINDOW = 256
        const val ONSET_IN_WINDOW = 0.65
        const val LOUDNESS = 200.0
        val ONSET_EDGES_HZ = listOf(31.25, 156.25, 1_031.25, 4_000.0)
        val ENERGY_EDGES_HZ = listOf(31.25, 156.25, 500.0, 2_000.0, 4_000.0)
        const val MIN_SONG_MS = 30_000.0
        /** Longer files are mixes or recordings of a whole show, which end by themselves. */
        const val MAX_SONG_MS = 20 * 60_000.0
        /** How much of a song's rhythm has to follow one unchanging tempo before its beat counts as steady. */
        const val MIN_STEADINESS = 0.085
    }
}

internal const val ENERGY_BANDS = 4

internal class GrowingFloats {
    private var values = FloatArray(4_096)
    var size = 0
        private set
    fun add(value: Float) {
        if (size == values.size) values = values.copyOf(size * 2)
        values[size++] = value
    }
    fun toDoubles() = DoubleArray(size) { values[it].toDouble() }
}

/** The mean of the values up to [reach] places away on both sides. */
internal fun movingMean(values: DoubleArray, reach: Int): DoubleArray {
    val sums = DoubleArray(values.size + 1)
    for (index in values.indices) sums[index + 1] = sums[index] + values[index]
    return DoubleArray(values.size) { index ->
        val from = (index - reach).coerceAtLeast(0)
        val to = (index + reach + 1).coerceAtMost(values.size)
        (sums[to] - sums[from]) / (to - from)
    }
}

/** Keeps every [factor]th sample after a low-pass filter that removes what the lower rate cannot hold. */
internal class Decimator(val factor: Int) {
    private val taps = if (factor == 1) floatArrayOf(1f) else FloatArray(8 * factor + 1).also { filter ->
        val middle = filter.size / 2
        for (index in filter.indices) {
            val x = (index - middle).toDouble()
            val cutoff = 0.9 / factor
            val sinc = if (x == 0.0) cutoff else sin(PI * cutoff * x) / (PI * x)
            filter[index] = (sinc * (0.5 + 0.5 * cos(PI * x / (middle + 1)))).toFloat()
        }
        val sum = filter.sum()
        for (index in filter.indices) filter[index] /= sum
    }
    /** How many incoming samples a sound comes out late. */
    val delay = taps.size / 2
    private val recent = FloatArray(taps.size)
    private var next = 0
    private var skipped = factor - 1
    var value = 0f
        private set

    /** Takes one sample and tells whether [value] holds a new one. */
    fun add(sample: Float): Boolean {
        recent[next] = if (sample.isFinite()) sample else 0f
        next = if (next == recent.lastIndex) 0 else next + 1
        if (++skipped < factor) return false
        skipped = 0
        var sum = 0f
        var from = next
        for (tap in taps) {
            sum += tap * recent[from]
            from = if (from == recent.lastIndex) 0 else from + 1
        }
        value = sum
        return true
    }
}

internal data class Tempo(val bpm: Double, val steadiness: Double)

/** Finds the one tempo whose beats line up best over the whole song. [pulse] holds the strength of new sounds per frame. */
internal class TempoSearch(private val pulse: DoubleArray, private val framesPerSecond: Double) {
    fun best(): Tempo? {
        val strength = sqrt(pulse.sumOf { it * it } / pulse.size)
        if (strength < 1e-6) return null
        val candidates = candidates()
        return candidates.map { refine(it, strength) }.maxByOrNull { it.steadiness * exp(-0.5 * (log2(it.bpm / USUAL_BPM) / 0.55).pow(2)) }
    }

    /** Tempos at which the song resembles itself, with their simple multiples, as a repeating pattern can span more or less than a beat. */
    private fun candidates(): List<Double> {
        val similarity = autocorrelation()
        val tempos = DoubleArray(STEPS) { SLOWEST * exp(ln(FASTEST / SLOWEST) * it / (STEPS - 1)) }
        val scores = DoubleArray(STEPS) { step ->
            val lag = framesPerSecond * 60 / tempos[step]
            var score = 0.0
            for ((beats, weight) in listOf(1 to 1.0, 2 to 1.0, 3 to 0.25, 4 to 1.0, 8 to 0.5)) {
                val place = lag * beats
                val below = place.toInt()
                if (below + 1 < similarity.size)
                    score += weight * (similarity[below] * (1 - (place - below)) + similarity[below + 1] * (place - below))
            }
            score * exp(-0.5 * (log2(tempos[step] / 125) / 0.45).pow(2))
        }
        val peaks = (2 until STEPS - 2).filter { step ->
            (maxOf(0, step - 15)..minOf(STEPS - 1, step + 15)).all { scores[it] <= scores[step] }
        }.sortedByDescending { scores[it] }.take(5)
        val related = peaks.flatMap { step -> listOf(1.0, 1.5, 2.0, 0.75, 4.0 / 3, 2.0 / 3, 0.5).map { tempos[step] * it } }
            .filter { it in 70.0..190.0 }.sorted()
        return buildList { for (tempo in related) if (isEmpty() || tempo / last() > 1.008) add(tempo) }
    }

    private fun autocorrelation(): DoubleArray {
        val longest = (framesPerSecond * 8.1).toInt()
        var size = 2
        while (size < pulse.size + longest) size *= 2
        val real = pulse.copyOf(size)
        val imaginary = DoubleArray(size)
        val fourier = Fourier(size)
        fourier.transform(real, imaginary)
        for (index in 0 until size) { real[index] = real[index] * real[index] + imaginary[index] * imaginary[index]; imaginary[index] = 0.0 }
        fourier.transform(real, imaginary)
        return DoubleArray(minOf(longest, pulse.size)) { real[it] / real[0].coerceAtLeast(1e-12) }
    }

    /**
     * The exact tempo near [bpm]. Over a whole song, beats of a slightly wrong tempo drift apart and cancel out, so the sum
     * peaks sharply at the right one.
     */
    private fun refine(bpm: Double, strength: Double): Tempo {
        val seconds = pulse.size / framesPerSecond
        val step = 10 / seconds
        val steps = (bpm * 0.024 / step).toInt() + 1
        val tempos = DoubleArray(steps) { bpm * 0.988 + it * step }
        val sums = DoubleArray(steps)
        for ((harmonic, weight) in listOf(1 to 1.0, 2 to 1.0, 4 to 0.5)) {
            val blocks = (pulse.size + BLOCK - 1) / BLOCK
            val real = DoubleArray(blocks)
            val imaginary = DoubleArray(blocks)
            val inner = 2 * PI * bpm / 60 * harmonic / framesPerSecond
            val cosines = DoubleArray(BLOCK) { cos(inner * it) }
            val sines = DoubleArray(BLOCK) { -sin(inner * it) }
            for (index in pulse.indices) {
                real[index / BLOCK] += pulse[index] * cosines[index % BLOCK]
                imaginary[index / BLOCK] += pulse[index] * sines[index % BLOCK]
            }
            for (tempo in 0 until steps) {
                // Rotates from block to block instead of computing a sine each time.
                val angle = -2 * PI * tempos[tempo] / 60 * harmonic * BLOCK / framesPerSecond
                val turnReal = cos(angle)
                val turnImaginary = sin(angle)
                var c = 1.0
                var s = 0.0
                var sumReal = 0.0
                var sumImaginary = 0.0
                for (block in 0 until blocks) {
                    sumReal += real[block] * c - imaginary[block] * s
                    sumImaginary += real[block] * s + imaginary[block] * c
                    val turned = c * turnReal - s * turnImaginary
                    s = c * turnImaginary + s * turnReal
                    c = turned
                }
                sums[tempo] += weight * sqrt(sumReal * sumReal + sumImaginary * sumImaginary)
            }
        }
        val peak = sums.indices.maxBy { sums[it] }
        return Tempo(tempos[peak] + step * peakOffset(sums, peak, wraps = false), sums[peak] / (pulse.size * strength * 2.5))
    }

    private companion object {
        const val SLOWEST = 60.0
        const val FASTEST = 200.0
        const val STEPS = 1_200
        const val BLOCK = 100
        const val USUAL_BPM = 130.0
    }
}

/** Where between the samples around [peak] the curve really peaks, from -0.5 to 0.5. */
internal fun peakOffset(values: DoubleArray, peak: Int, wraps: Boolean): Double {
    if (!wraps && (peak == 0 || peak == values.lastIndex)) return 0.0
    val before = values[(peak - 1).mod(values.size)]
    val after = values[(peak + 1).mod(values.size)]
    val curve = before - 2 * values[peak] + after
    return if (curve >= 0) 0.0 else (0.5 * (before - after) / curve).coerceIn(-0.5, 0.5)
}

/** Listens for the notes of a song and names its key. */
internal class KeyListener(rate: Double) {
    private val decimator = Decimator(2)
    private val halfRate = rate / 2
    private val fourier = Fourier(SIZE)
    private val window = DoubleArray(SIZE) { 0.42 - 0.5 * cos(2 * PI * it / (SIZE - 1)) + 0.08 * cos(4 * PI * it / (SIZE - 1)) }
    private val recent = FloatArray(SIZE)
    private var received = 0L
    /** Three places per semitone over six octaves from C1, so a song tuned a little high or low still lands on its notes. */
    private val sums = DoubleArray(PLACES)
    private val bins = List(PLACES) { place ->
        val center = LOWEST_HZ * 2.0.pow((place - 1) / 36.0)
        val from = (center * 2.0.pow(-1 / 36.0) * SIZE / halfRate).let { kotlin.math.ceil(it).toInt() }
        val to = (center * 2.0.pow(1 / 36.0) * SIZE / halfRate).let { kotlin.math.ceil(it).toInt() }
        // The highest notes only where the lowered sample rate still holds them.
        if (center < minOf(1_900.0, 0.47 * halfRate)) from until maxOf(to, from + 1) else IntRange.EMPTY
    }

    fun add(sample: Float) {
        if (!decimator.add(sample)) return
        recent[(received % SIZE).toInt()] = decimator.value
        received++
        if (received < SIZE || received % (SIZE / 2) != 0L) return
        val oldest = (received % SIZE).toInt()
        val real = DoubleArray(SIZE) { recent[(oldest + it) % SIZE] * window[it] }
        val imaginary = DoubleArray(SIZE)
        fourier.transform(real, imaginary)
        val levels = DoubleArray(PLACES) { place -> bins[place].maxOfOrNull { sqrt(real[it] * real[it] + imaginary[it] * imaginary[it]) } ?: 0.0 }
        // A note stands out from its surroundings, while drums and noise fill them evenly.
        val notes = DoubleArray(PLACES) { place ->
            val around = levels.copyOfRange(maxOf(0, place - 9), minOf(PLACES, place + 10)).also { it.sort() }
            (levels[place] - around[around.size / 2]).coerceAtLeast(0.0)
        }
        val length = sqrt(notes.sumOf { it * it })
        if (length > 1e-6) for (place in notes.indices) sums[place] += notes[place] / length
    }

    fun key(): MusicalKey? {
        val tuning = (0..2).maxBy { place -> (place until PLACES step 3).sumOf { sums[it] } }
        val classes = DoubleArray(12)
        for (note in 0 until PLACES / 3) classes[note % 12] += sums[note * 3 + tuning] * OCTAVE_WEIGHTS[note / 12]
        if (classes.all { it <= 0 }) return null
        return listOf(false, true).flatMap { minor -> (0..11).map { MusicalKey(it, minor) } }
            .maxBy { key -> similarity(classes, if (key.minor) MINOR else MAJOR, key.tonic) }
    }

    private fun similarity(classes: DoubleArray, profile: DoubleArray, tonic: Int): Double {
        val mean = classes.average()
        val profileMean = profile.average()
        val spread = sqrt(profile.sumOf { (it - profileMean).pow(2) })
        return classes.indices.sumOf { (classes[it] - mean) * (profile[(it - tonic).mod(12)] - profileMean) } / spread
    }

    private companion object {
        const val SIZE = 4_096
        const val PLACES = 216
        const val LOWEST_HZ = 32.7032
        val OCTAVE_WEIGHTS = doubleArrayOf(0.4, 0.55, 1.0, 0.9, 0.6, 0.4)
        // How strongly each note above the tonic sounds in a key, from Ibrahim Sha'ath's work on keys in electronic music.
        val MAJOR = doubleArrayOf(6.6, 2.0, 3.5, 2.3, 4.6, 4.0, 2.5, 5.2, 2.4, 3.7, 2.3, 3.4)
        val MINOR = doubleArrayOf(6.5, 2.7, 3.5, 5.4, 2.6, 3.5, 2.5, 5.2, 4.0, 2.7, 4.3, 3.2)
    }
}
