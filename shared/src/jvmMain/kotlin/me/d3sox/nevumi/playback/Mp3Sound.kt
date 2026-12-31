package me.d3sox.nevumi.playback

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.InputStream
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Learns what [AudioAnalysis] holds of an MP3 many times faster than decoding it, with the [rhythm] when asked for. [open] opens the file,
 * once for each of the two. Returns null for files that need a real decoder, which are those that [mp3Loudness] cannot measure.
 *
 * Players skip [usualDelay] samples of files that do not tell what their encoder added before the song.
 */
internal suspend fun mp3Analysis(durationMs: Long, rhythm: Boolean, usualDelay: Int, open: () -> InputStream?): AudioAnalysis? {
    val measured = open()?.use { mp3Loudness(it, durationMs) } ?: return null
    if (!rhythm) return measured
    return open()?.use { mp3Rhythm(it, durationMs, usualDelay) }?.let { measured.copy(rhythm = it) }
}

/**
 * Listens to the excerpt of an MP3 many times faster than a decoder for the whole sound. A [SoundListener] hears nothing above 4 kHz, which
 * is the first sixth of an MP3's spectrum, so only that part is read and turned into a sound with a low sample rate.
 *
 * Returns null for files that need a real decoder, which are the same as for [mp3Loudness], and for those with too little sound.
 */
internal suspend fun mp3Sound(file: InputStream, durationMs: Long): SoundProfile? {
    if (durationMs <= 0) return null
    val input = Mp3Input(file, currentCoroutineContext()::ensureActive)
    val first = input.firstFrame() ?: return null
    val rate = first.rate
    // Frames differ in size when the bitrate varies, so only counting them leads to the middle of the song.
    repeat(((durationMs - SOUND_EXCERPT_MS).coerceAtLeast(0) / 2 * rate / 1_000 / FRAME_SAMPLES).toInt()) { input.nextFrame(rate) ?: return null }
    val listener = SoundListener(first.lowRate.roundToInt())
    val wanted = (minOf(durationMs, SOUND_EXCERPT_MS) * rate / 1_000 / FRAME_SAMPLES).toInt()
    return if (input.listen(first, wanted, wanted * 9 / 10, excerpt = true, listener::add)) listener.finish() else null
}

/** Finds the rhythm of an MP3 from the same part of its spectrum as [mp3Sound], but of the whole song. Returns null for the same files. */
private suspend fun mp3Rhythm(file: InputStream, durationMs: Long, usualDelay: Int): SongRhythm? {
    // Nothing is mixed into or out of a recording this long, so there is no need to read it.
    if (durationMs > MAX_RHYTHM_MS) return SongRhythm()
    val input = Mp3Input(file, currentCoroutineContext()::ensureActive)
    val first = input.firstFrame() ?: return null
    // Beats have to lie where players hear them, and those skip what the encoder added before the song.
    var skipped = ((input.skippedSamples(first) ?: usualDelay) * first.lowRate / first.rate).roundToInt()
    if (input.describesSong(first)) input.read(first.length)
    val analyzer = RhythmAnalyzer(first.lowRate)
    val needed = (durationMs * first.rate / 1_000 / FRAME_SAMPLES * 9 / 10).toInt()
    val complete = input.listen(first, Int.MAX_VALUE, needed, excerpt = false) { samples, count ->
        val from = minOf(skipped, count)
        skipped -= from
        analyzer.add(samples, count, from)
    }
    return if (complete) analyzer.finish() else null
}

/** How many of the 32 bands of the spectrum hold what lies below 4 kHz. */
private val Mp3Header.lowBands get() = (32 * 8_000.0 / rate).roundToInt()
/** The sample rate of the sound that only these bands make up. */
private val Mp3Header.lowRate get() = rate * lowBands / 32.0

/**
 * Turns the next frames, at most [wanted], into sound with the [lowRate] and hands it to [take]. Returns whether at least [needed] of them were
 * there and nearly all could be read. An [excerpt] begins with the first frame that can be read, while a whole song keeps its time.
 */
private fun Mp3Input.listen(first: Mp3Header, wanted: Int, needed: Int, excerpt: Boolean, take: (samples: FloatArray, count: Int) -> Unit): Boolean {
    val granules = Mp3Granules(first, first.lowBands * 18)
    val synthesis = LowSynthesis(first.lowBands)
    var read = 0
    var unreadable = 0
    while (read < wanted) {
        val header = nextFrame(first.rate) ?: break
        if (header.intensityStereo) return false
        val scale = if (header.sumStereo) SUM_SCALE else 1f / header.channels
        if (!granules.spectra(bytes, start, header) { half, block, lines -> synthesis.add(half, block, lines, scale) }) {
            synthesis.silence()
            // The first frames may lack the data that earlier ones hold for them.
            if (excerpt && read == 0) continue
            unreadable++
        }
        read++
        synthesis.finish(take)
    }
    return read >= needed && unreadable * 10 < read
}

/** Half the sum of both channels, which an MP3 stores divided by √2. */
private val SUM_SCALE = sqrt(0.5f)

/** Turns the lowest [bands] of the 32 bands of an MP3's spectrum back into sound, with [bands] samples for every 32 of the song. */
private class LowSynthesis(private val bands: Int) {
    /** The sound of each band in the two halves of a frame, 18 samples per band, followed by what continues into the next frame. */
    private val sound = Array(3) { FloatArray(bands * 18) }
    /** The spectrum that was added but not turned into sound yet, and the half and kind of block it belongs to. */
    private val lines = FloatArray(bands * 18)
    private var pending = false
    private var half = 0
    private var type = 0
    private var mixedBlock = false
    private val sums = FloatArray(18)
    private val part = FloatArray(36)
    /** For each output sample of a step, the sound of the last 16 steps mixed in two ways, stored twice so that it is always in one piece. */
    private val mixed = FloatArray(bands * 2 * 32)
    private var step = 0
    private val slotBands = FloatArray(bands)
    private val output = FloatArray(bands * 36)
    /** Places that hold the same as an earlier one, or its opposite, so that only half of them need [mixing]. */
    private val mirrors = IntArray(bands * 2) { place ->
        val sample = place / 2
        if (sample == 0) 1 - place else 2 * (bands - sample) + place % 2
    }
    private val mixing = FloatArray(bands * 2 * bands) { index ->
        val place = index / bands
        val offset = 16 + 32 * (place % 2) + place / 2 * 32.0 / bands
        cos((2 * (index % bands) + 1) * offset * PI / 64).toFloat()
    }
    private val filter = FloatArray(bands * 16) { index ->
        val tap = index % 16
        val sample = window(32 * tap + index / 16 * 32.0 / bands)
        (if (tap and 2 == 0) sample else -sample).toFloat()
    }

    /** Adds the spectrum [values] of one channel to the first or second [half] of the frame. */
    fun add(half: Int, block: Mp3Granules.Block, values: FloatArray, scale: Float) {
        // Channels with the same kind of block become sound together, which takes half the time.
        val same = half == this.half && block.type == type && block.mixed == mixedBlock
        if (pending && !same) transform()
        if (!pending) { lines.fill(0f); pending = true; this.half = half; type = block.type; mixedBlock = block.mixed }
        for (index in lines.indices) lines[index] += values[index] * scale
    }

    /** Drops the sound of a frame that turned out to be damaged after parts of it were added. */
    fun silence() {
        pending = false
        for (part in sound) part.fill(0f)
    }

    private fun transform() {
        if (!pending) return
        pending = false
        val longBands = if (type != 2) bands else if (mixedBlock) 2 else 0
        for (band in 1 until longBands) for (index in 0 until 8) {
            val low = lines[18 * band - 1 - index]
            val high = lines[18 * band + index]
            lines[18 * band - 1 - index] = low * OVERLAP_KEPT[index] - high * OVERLAP_MOVED[index]
            lines[18 * band + index] = high * OVERLAP_KEPT[index] + low * OVERLAP_MOVED[index]
        }
        val now = sound[half]
        val later = sound[half + 1]
        for (band in 0 until bands) {
            val at = band * 18
            if (band < longBands) long(at, LONG_WINDOWS[if (type == 2) 0 else type]) else short(at)
            for (index in 0 until 18) { now[at + index] += part[index]; later[at + index] += part[18 + index] }
        }
    }

    /** The inverse transform of 18 values, whose even and odd ones are summed up apart, since each sum serves two results. */
    private fun long(from: Int, window: FloatArray) {
        // Android reads fields and starts loops with a step slowly, so the busiest code here avoids both.
        val lines = lines
        val sums = sums
        val part = part
        val waves = LONG_WAVES
        val scales = LONG_SCALES
        sums[0] = lines[from]
        for (index in 1 until 18) sums[index] = lines[from + index] + lines[from + index - 1]
        for (row in 0 until 9) {
            var even = 0f
            var odd = 0f
            val at = row * 18
            for (pair in 0 until 9) {
                even += waves[at + 2 * pair] * sums[2 * pair]
                odd += waves[at + 2 * pair + 1] * sums[2 * pair + 1]
            }
            val first = (even + odd) * scales[row]
            val last = (even - odd) * scales[17 - row]
            // The wave mirrors itself in its first half, and upside down in its second.
            part[8 - row] = last * window[8 - row]
            part[9 + row] = -last * window[9 + row]
            part[26 - row] = -first * window[26 - row]
            part[27 + row] = -first * window[27 + row]
        }
    }

    private fun short(from: Int) {
        part.fill(0f)
        for (window in 0..2) for (row in 0 until 12) {
            var sum = 0f
            for (index in 0 until 6) sum += SHORT_WAVES[row * 6 + index] * lines[from + 3 * index + window]
            part[6 + 6 * window + row] += sum
        }
    }

    /** Hands the sound of the frame to [take]. */
    fun finish(take: (samples: FloatArray, count: Int) -> Unit) {
        transform()
        var written = 0
        for (part in 0..1) for (slot in 0 until 18) {
            step = step - 1 and 15
            mix(sound[part], slot)
            for (sample in 0 until bands) output[written++] = filtered(sample * 16, sample * 64 + step)
        }
        take(output, written)
        sound[2].copyInto(sound[0])
        sound[1].fill(0f)
        sound[2].fill(0f)
    }

    private fun filtered(taps: Int, even: Int): Float {
        val filter = filter
        val mixed = mixed
        var sum = 0f
        for (pair in 0 until 8) sum += filter[taps + 2 * pair] * mixed[even + 2 * pair] + filter[taps + 2 * pair + 1] * mixed[even + 33 + 2 * pair]
        return sum
    }

    private fun mix(sound: FloatArray, slot: Int) {
        val bands = bands
        val mixing = mixing
        val slotBands = slotBands
        // Every other sample of every other band is upside down.
        for (band in 0 until bands) slotBands[band] = if (band and slot and 1 == 1) -sound[band * 18 + slot] else sound[band * 18 + slot]
        for (place in 0 until 2 * bands) {
            val mirror = mirrors[place]
            if (mirror < place) continue
            var sum = 0f
            val at = place * bands
            for (band in 0 until bands) sum += slotBands[band] * mixing[at + band]
            store(place, sum)
            if (mirror != place) store(mirror, if (place and 1 == 0) -sum else sum)
        }
    }

    private fun store(place: Int, value: Float) {
        mixed[place * 32 + step] = value
        mixed[place * 32 + step + 16] = value
    }

    private companion object {
        /** How neighboring bands are mixed so that what one spilled into the other cancels out. */
        val OVERLAPS = doubleArrayOf(-0.6, -0.535, -0.33, -0.185, -0.095, -0.041, -0.0142, -0.0037)
        val OVERLAP_KEPT = FloatArray(8) { (1 / sqrt(1 + OVERLAPS[it] * OVERLAPS[it])).toFloat() }
        val OVERLAP_MOVED = FloatArray(8) { (OVERLAPS[it] / sqrt(1 + OVERLAPS[it] * OVERLAPS[it])).toFloat() }
        val LONG_WAVES = FloatArray(9 * 18) { cos(PI / 36 * (2 * (it / 18) + 1) * (it % 18)).toFloat() }
        val LONG_SCALES = FloatArray(18) { (0.5 / cos(PI / 72 * (2 * it + 1))).toFloat() }
        val SHORT_WAVES = FloatArray(12 * 6) { index ->
            val sample = index / 6
            (cos(PI / 24 * (2 * sample + 7) * (2 * (index % 6) + 1)) * sin(PI / 12 * (sample + 0.5))).toFloat()
        }
        /** The usual window, and the ones before and after short blocks, which are those of type 1 and 3. */
        val LONG_WINDOWS = List(4) { type ->
            FloatArray(36) { index ->
                val at = if (type == 3) 35 - index else index
                when {
                    type == 0 || type == 2 || at < 18 -> sin(PI / 36 * (at + 0.5))
                    at < 24 -> 1.0
                    at < 30 -> sin(PI / 12 * (at - 18 + 0.5))
                    else -> 0.0
                }.toFloat()
            }
        }
        /** The first half of the filter that the standard defines for turning the bands into sound; the second mirrors it. */
        val WINDOW = intArrayOf(
            0, -1, -1, -1, -1, -1, -1, -2, -2, -2, -2, -3, -3, -4, -4, -5, -5, -6, -7, -7, -8, -9, -10, -11, -13, -14, -16, -17, -19, -21, -24, -26,
            -29, -31, -35, -38, -41, -45, -49, -53, -58, -63, -68, -73, -79, -85, -91, -97, -104, -111, -117, -125, -132, -139, -147, -154, -161, -169, -176, -183, -190, -196, -202, -208,
            -213, -218, -222, -225, -227, -228, -228, -227, -224, -221, -215, -208, -200, -189, -177, -163, -146, -127, -106, -83, -57, -29, 2, 36, 72, 111, 153, 197, 244, 294, 347, 401,
            459, 519, 581, 645, 711, 779, 848, 919, 991, 1064, 1137, 1210, 1283, 1356, 1428, 1498, 1567, 1634, 1698, 1759, 1817, 1870, 1919, 1962, 2001, 2032, 2057, 2075, 2085, 2087, 2080, 2063,
            2037, 2000, 1952, 1893, 1822, 1739, 1644, 1535, 1414, 1280, 1131, 970, 794, 605, 402, 185, -45, -288, -545, -814, -1095, -1388, -1692, -2006, -2330, -2663, -3004, -3351, -3705, -4063, -4425, -4788,
            -5153, -5517, -5879, -6237, -6589, -6935, -7271, -7597, -7910, -8209, -8491, -8755, -8998, -9219, -9416, -9585, -9727, -9838, -9916, -9959, -9966, -9935, -9863, -9750, -9592, -9389, -9139, -8840, -8492, -8092, -7640, -7134,
            -6574, -5959, -5288, -4561, -3776, -2935, -2037, -1082, -70, 998, 2122, 3300, 4533, 5818, 7154, 8540, 9975, 11455, 12980, 14548, 16155, 17799, 19478, 21189, 22929, 24694, 26482, 28289, 30112, 31947, 33791, 35640,
            37489, 39336, 41176, 43006, 44821, 46617, 48390, 50137, 51853, 53534, 55178, 56778, 58333, 59838, 61289, 62684, 64019, 65290, 66494, 67629, 68692, 69679, 70590, 71420, 72169, 72835, 73415, 73908, 74313, 74630, 74856, 74992, 75038)

        /** The filter at [place], also between its values. */
        fun window(place: Double): Double {
            fun at(index: Int) = if (index >= 512) 0 else WINDOW[if (index > 256) 512 - index else index]
            val index = place.toInt()
            return (at(index) + (at(index + 1) - at(index)) * (place - index)) / 65_536
        }
    }
}
