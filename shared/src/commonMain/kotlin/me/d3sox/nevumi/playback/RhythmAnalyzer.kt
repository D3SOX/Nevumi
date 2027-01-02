package me.d3sox.nevumi.playback

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Listens to a song while a decoder reads it and finds its [SongRhythm]. Samples arrive in mono at [sourceRate] from the
 * start of the song. It keeps a few numbers per 5 ms instead of the audio, so a long song needs little memory.
 */
internal class RhythmAnalyzer(sourceRate: Double) {
    private val decimator = Decimator((sourceRate / ANALYSIS_RATE).roundToInt().coerceAtLeast(1))
    private val rate = sourceRate / decimator.factor
    private val hop = (rate * FRAME_SECONDS).roundToInt()
    private val frameMs = 1_000 * hop / rate
    /** A sound shows as a rise once it reaches the loud middle of the window, so a frame stands for that moment. */
    private val frameOffsetMs = 1_000 * ONSET_IN_WINDOW * WINDOW / rate - 1_000.0 * decimator.delay / sourceRate

    private val spectra = Spectra(softWindow(WINDOW), hop, ::measure)
    private val onsets = Onsets(ONSET_EDGES_HZ.map { (it * WINDOW / rate).roundToInt().coerceAtMost(WINDOW / 2) }, LOUDNESS * 2 / WINDOW, distance = 2)
    private val energyEdges = ENERGY_EDGES_HZ.map { (it * WINDOW / rate).roundToInt().coerceAtMost(WINDOW / 2) }
    private var frames = 0
    private val energies = Array(ENERGY_BANDS) { GrowingFloats() }
    private val harmony = KeyListener(rate)
    private var tooLong = false

    /** Takes the [samples] between [from] and [count]. */
    fun add(samples: FloatArray, count: Int = samples.size, from: Int = 0) {
        if (tooLong) return
        for (index in from until count) if (decimator.add(samples[index])) {
            harmony.add(decimator.value)
            spectra.add(decimator.value)
        }
        if (frames * frameMs > MAX_RHYTHM_MS) tooLong = true
    }

    /** Takes in the [powers] of one frame. */
    private fun measure(powers: DoubleArray) {
        onsets.add(powers)
        if (frames % 2 == 0) for (band in 0 until ENERGY_BANDS) {
            var energy = 0.0
            for (bin in energyEdges[band] until energyEdges[band + 1]) energy += powers[bin]
            energies[band].add(energy.toFloat())
        }
        frames++
    }

    fun finish(): SongRhythm {
        spectra.finish()
        if (tooLong || frames * frameMs < MIN_SONG_MS) return SongRhythm()
        return SongRhythm(harmony.key(), beats())
    }

    private fun beats(): BeatGrid? {
        val parts = onsets.bands.map { evenedOut(it.toDoubles()) }
        val pulse = DoubleArray(frames) { parts[0][it] / 2 + parts[1][it] + parts[2][it] }
        val tempo = TempoSearch(pulse, 1_000 / frameMs).best() ?: return null
        if (tempo.steadiness < MIN_STEADINESS) return null
        val beatFrames = 60_000 / tempo.bpm / frameMs
        val sections = SongSections(energies.map { it.toDoubles() }, beatFrames / 2)
        val phase = BeatPhase(parts, beatFrames).find(sections) ?: return null
        return sections.grid(phase, frameMs, frameOffsetMs, parts, onsets.bands.last().toDoubles())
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
        /** How much of a song's rhythm has to follow one unchanging tempo before its beat counts as steady. */
        const val MIN_STEADINESS = 0.085
    }
}

internal const val ENERGY_BANDS = 4
/** Longer files are mixes or recordings of a whole show, which end by themselves, so they get no rhythm. */
internal const val MAX_RHYTHM_MS = 20 * 60_000L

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

/** The median of the values up to [reach] places away on both sides, of which there are more than [reach]. */
internal fun movingMedian(values: DoubleArray, reach: Int): DoubleArray {
    val sorted = values.copyOf(2 * reach + 1)
    sorted.sort(0, reach)
    var count = reach
    return DoubleArray(values.size) { index ->
        if (index > reach) {
            var place = 0
            while (sorted[place] != values[index - reach - 1]) place++
            count--
            for (later in place until count) sorted[later] = sorted[later + 1]
        }
        if (index + reach < values.size) {
            val added = values[index + reach]
            var place = count++
            while (place > 0 && sorted[place - 1] > added) { sorted[place] = sorted[place - 1]; place-- }
            sorted[place] = added
        }
        sorted[count / 2]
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
    /** The last samples, as many as [taps], stored twice so that they are always in one piece. */
    private val recent = FloatArray(2 * taps.size)
    private var next = 0
    private var skipped = factor - 1
    var value = 0f
        private set

    /** Takes one sample and tells whether [value] holds a new one. */
    fun add(sample: Float): Boolean {
        val heard = if (sample.isFinite()) sample else 0f
        val taps = taps
        val recent = recent
        val size = taps.size
        recent[next] = heard
        recent[next + size] = heard
        next = if (next == size - 1) 0 else next + 1
        if (++skipped < factor) return false
        skipped = 0
        // The filter mirrors itself, so each half needs only one multiplication for two samples.
        val from = next
        val middle = size / 2
        var sum = taps[middle] * recent[from + middle]
        for (index in 0 until middle) sum += taps[index] * (recent[from + index] + recent[from + size - 1 - index])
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

    /** Compares the song with itself piece by piece, as only short distances matter and small transforms are much faster than one of the whole song. */
    private fun autocorrelation(): DoubleArray {
        val longest = (framesPerSecond * 8.1).toInt()
        var size = 2
        while (size < 2 * longest) size *= 2
        val piece = size - longest
        val fourier = Fourier(size)
        val real = DoubleArray(size)
        val imaginary = DoubleArray(size)
        val sumReal = DoubleArray(size)
        val sumImaginary = DoubleArray(size)
        for (start in pulse.indices step piece) {
            // A piece and the same with what follows it, which share one transform.
            real.fill(0.0)
            imaginary.fill(0.0)
            pulse.copyInto(real, 0, start, minOf(start + piece, pulse.size))
            pulse.copyInto(imaginary, 0, start, minOf(start + size, pulse.size))
            fourier.transform(real, imaginary)
            for (index in 0 until size) {
                val mirror = -index and size - 1
                val pieceReal = real[index] + real[mirror]
                val pieceImaginary = imaginary[index] - imaginary[mirror]
                val longReal = imaginary[index] + imaginary[mirror]
                val longImaginary = real[mirror] - real[index]
                sumReal[index] += pieceReal * longReal + pieceImaginary * longImaginary
                sumImaginary[index] += pieceImaginary * longReal - pieceReal * longImaginary
            }
        }
        fourier.transform(sumReal, sumImaginary)
        return DoubleArray(minOf(longest, pulse.size)) { sumReal[it] / sumReal[0].coerceAtLeast(1e-12) }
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
            for (block in 0 until blocks) {
                val start = block * BLOCK
                var blockReal = 0.0
                var blockImaginary = 0.0
                for (index in 0 until minOf(BLOCK, pulse.size - start)) {
                    blockReal += pulse[start + index] * cosines[index]
                    blockImaginary += pulse[start + index] * sines[index]
                }
                real[block] = blockReal
                imaginary[block] = blockImaginary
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
    private val spectra = Spectra(DoubleArray(SIZE) { 0.42 - 0.5 * cos(2 * PI * it / (SIZE - 1)) + 0.08 * cos(4 * PI * it / (SIZE - 1)) }, SIZE / 2, ::measure)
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
        if (decimator.add(sample)) spectra.add(decimator.value)
    }

    private fun measure(powers: DoubleArray) {
        val levels = DoubleArray(PLACES) { place -> sqrt(bins[place].maxOfOrNull { powers[it] } ?: 0.0) }
        // A note stands out from its surroundings, while drums and noise fill them evenly.
        val around = movingMedian(levels, 9)
        val notes = DoubleArray(PLACES) { place -> (levels[place] - around[place]).coerceAtLeast(0.0) }
        val length = sqrt(notes.sumOf { it * it })
        if (length > 1e-6) for (place in notes.indices) sums[place] += notes[place] / length
    }

    fun key(): MusicalKey? {
        spectra.finish()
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
