package me.d3sox.nevumi.playback

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

private const val BINS = 96

/** The average course of one beat in [BINS] steps, from the frames in [range]. */
private fun courseOfBeat(values: DoubleArray, beatFrames: Double, range: IntRange = values.indices): DoubleArray {
    val sums = DoubleArray(BINS)
    val counts = IntArray(BINS)
    for (index in range) {
        val place = index / beatFrames
        val bin = ((place - floor(place)) * BINS).toInt().coerceAtMost(BINS - 1)
        sums[bin] += values[index]
        counts[bin]++
    }
    val means = DoubleArray(BINS) { sums[it] / counts[it].coerceAtLeast(1) }
    return DoubleArray(BINS) { bin ->
        val smooth = SMOOTHING.indices.sumOf { means[(bin + it - 2).mod(BINS)] * SMOOTHING[it] }
        smooth.coerceAtLeast(0.0)
    }
}

private val SMOOTHING = doubleArrayOf(0.25 / 3, 0.75 / 3, 1.0 / 3, 0.75 / 3, 0.25 / 3)

/** How much [energy] repeats with each beat of [beatBlocks] values or half a beat, from 0 to 1. */
private fun pulse(energy: DoubleArray, beatBlocks: Double): Double {
    val levels = DoubleArray(energy.size) { log10(energy[it] + 1e-7) }
    val mean = levels.average()
    val spread = levels.sumOf { (it - mean).pow(2) }.coerceAtLeast(1e-9)
    return listOf(beatBlocks, beatBlocks / 2).map { it.roundToInt() }.maxOf { lag ->
        (lag until levels.size).sumOf { (levels[it] - mean) * (levels[it - lag] - mean) } / spread
    }
}

/** Finds where in the beat the kick drum falls. [parts] are the new sounds in the bass, the middle and the treble. */
internal class BeatPhase(private val parts: List<DoubleArray>, private val beatFrames: Double) {
    /** The frame of the first beat, or null when the beat could just as well lie half a beat later. */
    fun find(sections: SongSections): Double? {
        val (bass, middle, treble) = parts.map { courseOfBeat(it, beatFrames) }
        // A kick starts with a click in the middle and the treble, and its bass swells right after it.
        val clicks = DoubleArray(BINS) { sqrt(middle[it] * treble[it]) }
        val swells = DoubleArray(BINS) { bin -> (0 until BINS / 7 + 1).sumOf { bass[(bin + it) % BINS] } / (BINS / 7 + 1) }
        fun strength(bin: Int) = clicks[bin] + 0.35 * swells[bin]
        val first = (0 until BINS).maxBy(::strength)
        val second = (-4..4).map { (first + BINS / 2 + it).mod(BINS) }.maxBy(::strength)
        // Off-beat basses and hi-hats can be louder than the kick, but a new part of the song starts on a beat.
        val evidence = log2(clicks[first].coerceAtLeast(0.05) / clicks[second].coerceAtLeast(0.05)).coerceIn(-1.5, 1.5) +
            1.2 * (swells[first] - swells[second]) + 0.15 * sections.changesFavor(beatFrames * (first + 0.5) / BINS, beatFrames)
        if (abs(evidence) < CLEAR) return null
        val bin = if (evidence > 0) first else second
        return beatFrames * (bin + 0.5 + peakOffset(clicks, bin, wraps = true)) / BINS
    }

    private companion object {
        const val CLEAR = 0.2
    }
}

/**
 * Follows how loud the bass, the middle and the treble are through a song, to find its bars, phrases, intro and outro.
 * [energies] hold one value per two frames for each of [ENERGY_BANDS], and a beat spans [beatBlocks] of them.
 */
internal class SongSections(private val energies: List<DoubleArray>, private val beatBlocks: Double) {
    private val blocks = energies[0].size
    private val sums = energies.map { runningSum(it) }
    private val total = DoubleArray(blocks) { block -> energies.sumOf { it[block] } }

    private fun runningSum(values: DoubleArray) = DoubleArray(values.size + 1).also { for (index in values.indices) it[index + 1] = it[index] + values[index] }

    /** Loudness against the loud half of the song, where near silence stops counting, so a fade-out is no new part. */
    private fun levels(values: DoubleArray): DoubleArray {
        val loud = values.sortedArray().let { sorted -> (sorted.size / 2 until sorted.size).sumOf { sorted[it] } / (sorted.size - sorted.size / 2).coerceAtLeast(1) }
        return DoubleArray(values.size) { log10(values[it] / loud.coerceAtLeast(1e-12) + 0.03) }
    }

    /** How different the [reach] values before each place are from those after it. */
    private fun changes(levels: List<DoubleArray>, reach: Int, loudness: DoubleArray): DoubleArray {
        val changes = DoubleArray(loudness.size)
        val threshold = 0.01 * percentile(loudness, 0.75)
        val from = loudness.indexOfFirst { it > threshold } + reach
        val to = loudness.indexOfLast { it > threshold } - reach
        val running = levels.map(::runningSum)
        for (place in maxOf(from, reach)..minOf(to, loudness.size - reach))
            changes[place] = running.sumOf { abs(it[place + reach] - 2 * it[place] + it[place - reach]) } / reach
        return changes
    }

    /** Whether the parts of the song start on the beats at [firstBeatFrame] (1) or halfway between them (-1). */
    fun changesFavor(firstBeatFrame: Double, beatFrames: Double): Double {
        val reach = (8 * beatBlocks).toInt()
        val changes = changes(energies.map(::levels), reach, total)
        val threshold = percentile(changes, 0.8)
        val near = (2 * beatBlocks).toInt()
        var on = 0.0
        var between = 0.0
        for (place in changes.indices) {
            val change = changes[place]
            if (change <= threshold || (maxOf(0, place - near)..minOf(changes.lastIndex, place + near)).any { changes[it] > change }) continue
            val beats = (place * 2 - firstBeatFrame) / beatFrames
            val offset = beats - floor(beats)
            on += change * change * (1 - minOf(offset, 1 - offset) / 0.25).coerceAtLeast(0.0)
            between += change * change * (1 - abs(offset - 0.5) / 0.25).coerceAtLeast(0.0)
        }
        return if (on + between > 0) (on - between) / (on + between) else 0.0
    }

    private fun percentile(values: DoubleArray, share: Double) = if (values.isEmpty()) 0.0 else values.sortedArray()[(share * (values.size - 1)).toInt()]

    /** The energy of each beat from the first one at block [first] on. */
    private fun beatEnergies(first: Double): List<DoubleArray> {
        val beats = ((blocks - first) / beatBlocks).toInt().coerceAtLeast(0)
        fun edge(beat: Int) = (first + beat * beatBlocks).toInt().coerceIn(0, blocks)
        return sums.map { sum -> DoubleArray(beats) { beat -> (sum[edge(beat + 1)] - sum[edge(beat)]) / (edge(beat + 1) - edge(beat)).coerceAtLeast(1) } }
    }

    /**
     * The grid of a song whose first beat is at [firstBeatFrame], or null when the beat drifts away from it at either end. [strikes] tell
     * how strongly new sounds set in in the treble, where drums stand out most.
     */
    fun grid(firstBeatFrame: Double, frameMs: Double, frameOffsetMs: Double, parts: List<DoubleArray>, strikes: DoubleArray): BeatGrid? {
        val beatFrames = beatBlocks * 2
        val beats = beatEnergies(firstBeatFrame / 2)
        val count = beats[0].size
        if (count < 64) return null
        val loudness = DoubleArray(count) { beat -> beats.sumOf { it[beat] } }
        val soundStart = total.indexOfFirst { it > 1e-4 * total.average() }.coerceAtLeast(0)
        val firstSound = ceil((soundStart * 2 - firstBeatFrame) / beatFrames - 0.25).toInt()
        val bar = Bars(beats, loudness, firstBeatFrame / 2, firstSound)
        val firstBar = firstSound + (bar.first - firstSound).mod(4)
        // A beat of pickup may come before the phrase the song starts on.
        val intro = firstSound + 1 - (firstSound + 1 - bar.phrase).mod(PHRASE)
        val beatMs = beatFrames * frameMs
        val usual = percentile(loudness, 0.75)
        val lastLoud = loudness.indexOfLast { it > 0.04 * usual }
        val lastHeard = loudness.indexOfLast { it > 0.001 * usual }
        // The last notes may ring out under the next song, but a long quiet ending belongs to this one.
        val last = if ((lastHeard - lastLoud) * beatMs > LONGEST_FADE_OUT_MS) lastHeard else lastLoud
        val end = bar.first + 4 * ceil((last - bar.first) / 4.0).toInt()
        if (end - firstSound < 64) return null
        val calm = calm(beats, firstBar, end)
        val phrases = Phrases(beats, intro, end, usual, pulse = { beat ->
            val first = firstBeatFrame / 2 + beat * beatBlocks
            val from = first.toInt().coerceAtLeast(0)
            pulse(energies.last().copyOfRange(from, (first + PHRASE * beatBlocks).toInt().coerceIn(from, blocks)), beatBlocks)
        }) { beat ->
            val from = (firstBeatFrame + (beat - 0.125) * beatFrames).toInt().coerceAtLeast(0)
            (from until min(from + beatFrames.toInt(), strikes.size)).maxOfOrNull { strikes[it] } ?: 0.0
        }
        val pickup = firstBar - intro
        val introShift = shift(parts, beatFrames, frameRange(firstBeatFrame, beatFrames, firstSound, firstSound + 64)) ?: return null
        val outroShift = shift(parts, beatFrames, frameRange(firstBeatFrame, beatFrames, end - 64, end)) ?: return null
        fun time(beat: Int, shift: Double) = (firstBeatFrame + beat * beatFrames + shift) * frameMs + frameOffsetMs
        val edge = 0.1 * usual
        return BeatGrid(beatMs, time(intro, introShift), time(end, outroShift), max(calm.intro + pickup, phrases.thinIntro), max(calm.outro, phrases.thinOutro),
            calm.bassIn + pickup, calm.bassOut, outroPhraseBeats = (end - bar.phrase).mod(PHRASE),
            opensLoud = (0 until minOf(10, blocks)).sumOf { total[it] } / 10 > edge,
            endsLoud = (maxOf(0, blocks - 10) until blocks).sumOf { total[it] } / 10 > edge, bareBeats = phrases.bare, drumlessBeats = phrases.drumless).takeIf { it.valid() }
    }

    private fun frameRange(firstBeatFrame: Double, beatFrames: Double, from: Int, to: Int) =
        (firstBeatFrame + from * beatFrames).toInt().coerceAtLeast(0)..(firstBeatFrame + to * beatFrames).toInt().coerceAtMost(blocks * 2 - 2)

    /**
     * How many frames the beats in [range] fall after the grid. Songs without a drum there keep the grid; a song whose beat
     * has clearly moved returns null.
     */
    private fun shift(parts: List<DoubleArray>, beatFrames: Double, range: IntRange): Double? {
        fun course(range: IntRange) = courseOfBeat(parts[1], beatFrames, range).zip(courseOfBeat(parts[2], beatFrames, range)) { a, b -> a + b }.toDoubleArray()
        val whole = course(parts[0].indices)
        val here = course(range)
        val scale = sqrt(whole.sumOf { it * it } * here.sumOf { it * it })
        if (scale < 1e-9) return 0.0
        val matches = DoubleArray(2 * REACH + 1) { index -> whole.indices.sumOf { whole[it] * here[(it + index - REACH).mod(BINS)] } / scale }
        val best = matches.indices.maxBy { matches[it] }
        if (matches[best] < 0.6) return 0.0
        val bins = best - REACH + peakOffset(matches, best, wraps = false)
        return if (abs(bins) > MAX_SHIFT) null else bins / BINS * beatFrames
    }

    private class Calm(val intro: Int, val outro: Int, val bassIn: Int, val bassOut: Int)

    /** How many beats after [from] and before [to] pass without the full bass or melody of the main part. */
    private fun calm(beats: List<DoubleArray>, from: Int, to: Int): Calm {
        val bars = (to - from) / 4
        fun levels(bands: List<DoubleArray>): DoubleArray {
            val values = DoubleArray(bars) { bar -> (0..3).sumOf { beat -> bands.sumOf { it.getOrElse(from + bar * 4 + beat) { 0.0 } } } }
            val usual = percentile(values, 0.7).coerceAtLeast(1e-12)
            return DoubleArray(bars) { values[it] / usual }
        }
        val bass = levels(beats.subList(0, 1))
        val melody = levels(beats.subList(1, 3))
        /** The beats before the first and after the last bar where the song is [full]. */
        fun ends(full: (Int) -> Boolean): Pair<Int, Int> {
            // One loud bar, such as a fill, does not end the intro.
            fun lasting(bar: Int, step: Int) = full(bar) && (0..3).count { bar + it * step in 0 until bars && full(bar + it * step) } >= 3
            val first = (0 until bars).firstOrNull { lasting(it, 1) } ?: return 0 to 0
            val last = (bars - 1 downTo first).firstOrNull { lasting(it, -1) } ?: first
            return first * 4 to (bars - 1 - last) * 4
        }
        val (intro, outro) = ends { bass[it] > FULL_BASS && melody[it] > FULL_MELODY }
        val (bassIn, bassOut) = ends { bass[it] > FULL_BASS }
        return Calm(intro, outro, bassIn, bassOut)
    }

    /**
     * Compares the phrases from beat [from], on which one starts, to [to]. Extended mixes begin and end with parts for DJs, which
     * keep the bass and the drums but leave out a little of everything else, too little to tell from a single bar.
     */
    private class Phrases(beats: List<DoubleArray>, from: Int, to: Int, usual: Double, pulse: (Int) -> Double, strike: (Int) -> Double) {
        /** Where each phrase starts; a rest of at least half a phrase at the end counts as one. */
        private val starts = (from..to - PHRASE / 2 step PHRASE).toList()
        private val bands = beats.map { band -> DoubleArray(starts.size) { phrase ->
            val range = starts[phrase].coerceAtLeast(0) until min(starts[phrase] + PHRASE, to)
            10 * log10(range.sumOf { band.getOrElse(it) { 0.0 } } / range.count().coerceAtLeast(1) + 1e-5 * usual + 1e-12)
        } }
        private val hasBass = bands[0].let { bass -> bass.sortedArray()[(0.7 * bass.lastIndex).toInt()].let { usual -> BooleanArray(bass.size) { bass[it] > usual - 6 } } }
        /** The mean level of everything above the bass. */
        private val rest = DoubleArray(starts.size) { phrase -> bands.drop(1).sumOf { it[phrase] } / (bands.size - 1) }

        val thinIntro = thin(1..starts.lastIndex, step = 1) { starts[it] - from }
        val thinOutro = thin(starts.lastIndex downTo 1, step = -1) { to - starts[it] }
        /** How many beats pass before the first phrase that is less than 6 dB below the usual level, bass or not. */
        val bare = starts.indices.firstOrNull { hasBass[it] || rest[it] > rest.sortedArray()[(0.7 * rest.lastIndex).toInt()] - 6 }?.let { it * PHRASE } ?: 0
        /**
         * How many beats pass before the first phrase with drums or a bass. Hi-hats and claps strike far harder than voices and melodies.
         * Shakers and soft hi-hats do not, but they keep the beat.
         */
        val drumless = starts.map { start -> (start until start + PHRASE).sumOf(strike) }.let { struck ->
            val drums = struck.sorted()[(0.7 * struck.lastIndex).toInt()]
            val treble = bands.last().let { it.sortedArray()[(0.7 * it.lastIndex).toInt()] }
            starts.indices.takeWhile { !hasBass[it] && struck[it] < 0.4 * drums && (bands.last()[it] < treble - 10 || pulse(starts[it]) < 0.5) }.size * PHRASE
        }

        /**
         * The longest stretch at one end of the song in which the music never gets as full as next to it. The phrases just inside have
         * to keep the bass, or what follows a break would count as well.
         */
        private fun thin(borders: IntProgression, step: Int, length: (Int) -> Int): Int = borders.filter { length(it) <= LONGEST_THIN }.lastOrNull { border ->
            val inside = if (step > 0) border else border - 1
            val main = generateSequence(inside) { it + step }.take(4).takeWhile { it in starts.indices && hasBass[it] }.map { rest[it] }.sorted().toList()
            val outside = if (step > 0) 0 until border else border..starts.lastIndex
            main.size >= 2 && (main[main.size / 2] + main[(main.size - 1) / 2]) / 2 - outside.maxOf { rest[it] } >= if (length(border) <= LONGEST_THIN / 2) 1.5 else 2.0
        }?.let(length) ?: 0

        private companion object {
            const val LONGEST_THIN = 128
        }
    }

    /** Finds the first beat of the bars and of the phrases of four bars, counted from beat 0. */
    private inner class Bars(beats: List<DoubleArray>, loudness: DoubleArray, firstBlock: Double, firstSound: Int) {
        val first: Int
        val phrase: Int

        init {
            val changes = changes(beats.map(::levels), 8, loudness)
            val peaks = DoubleArray(changes.size) { beat ->
                if (changes[beat] >= changes.getOrElse(beat - 1) { 0.0 } && changes[beat] >= changes.getOrElse(beat + 1) { 0.0 }) changes[beat].pow(1.5) else 0.0
            }
            fun share(period: Int, place: Int) = (place until peaks.size step period).sumOf { peaks[it] }
            val all = peaks.sum().coerceAtLeast(1e-9)
            val claps = claps(firstBlock, changes.size)
            // Claps and snares fall on the second and fourth beat at dance tempos; slower songs often have one on the third.
            val dance = beatBlocks < 60_000.0 / 112 / BLOCK_MS
            val scores = DoubleArray(4) { place ->
                val backbeat = (claps[(place + 1) % 4] + claps[(place + 3) % 4] - claps[place] - claps[(place + 2) % 4]) / 2
                share(4, place) / all + (if (dance) 0.15 * (backbeat / 0.3).coerceIn(-1.0, 1.0) else 0.0) +
                    if (place == firstSound.mod(4)) STARTS_ON_BAR else 0.0
            }
            first = scores.indices.maxBy { scores[it] }
            val phrases = (0..3).map { first + 4 * it }.associateWith { share(PHRASE, it) }
            val inPhrases = phrases.values.sum().coerceAtLeast(1e-9)
            phrase = phrases.maxBy { (place, change) -> change / inPhrases + if ((place - firstSound).mod(PHRASE) < 4) STARTS_ON_BAR else 0.0 }.key
        }

        /** How loud the treble is at the start of each beat of a bar, compared to the other beats. */
        private fun claps(firstBlock: Double, count: Int): DoubleArray {
            val length = maxOf(3, (beatBlocks / 4).toInt())
            val levels = DoubleArray(count) { beat ->
                val from = (firstBlock + beat * beatBlocks).toInt() + 3
                (from until from + length).sumOf { log10(energies.last().getOrElse(it) { 0.0 } + 1e-6) } / length
            }
            val quiet = percentile(levels, 0.25)
            val means = DoubleArray(4) { place -> (place until count step 4).map { levels[it] }.filter { it > quiet }.let { if (it.isEmpty()) quiet else it.average() } }
            val mean = means.average()
            return DoubleArray(4) { means[it] - mean }
        }
    }

    private companion object {
        /** Nearly every song starts on the first beat of a bar and of a phrase, so other evidence has to be this much stronger. */
        const val STARTS_ON_BAR = 0.25
        const val BLOCK_MS = 10.0
        const val LONGEST_FADE_OUT_MS = 10_000.0
        const val REACH = 8
        /** Beats that moved further than this, a twentieth of a beat, come from a song that changes its tempo. */
        const val MAX_SHIFT = 5.0
        /** 8 dB below the usual bass and 4.5 dB below the usual melody. */
        const val FULL_BASS = 0.158
        const val FULL_MELODY = 0.355
    }
}
