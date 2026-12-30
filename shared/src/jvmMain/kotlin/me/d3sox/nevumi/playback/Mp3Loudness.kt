package me.d3sox.nevumi.playback

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.InputStream
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Measures the waveform and the sound edges of an MP3 many times faster than decoding it. An MP3 stores the spectrum of its
 * sound, whose energy is that of the sound itself, so the values below [HIGHEST_HZ] are summed up without turning them into
 * audio. A long song only needs some of its frames for that, except where it starts and ends.
 *
 * Returns null for files that need a real decoder, such as other formats, MPEG-2, intensity stereo, damaged files and those
 * shorter than [SHORTEST_MS].
 */
internal suspend fun mp3Loudness(file: InputStream, durationMs: Long): AudioAnalysis? {
    if (durationMs < SHORTEST_MS) return null
    val input = Mp3Input(file, currentCoroutineContext()::ensureActive)
    val first = input.firstFrame() ?: return null
    val rate = first.rate
    val granules = Mp3Granules(first, HIGHEST_HZ * FRAME_SAMPLES / rate / 2 * 2)
    val curve = LoudnessCurve(durationMs)
    val step = (durationMs * rate / (FRAME_SAMPLES * 1_000L * 128 * FRAMES_PER_BAR)).coerceAtLeast(1)
    // Sound comes out of a decoder half a frame after the frame that holds it. Encoders that delay it further say so in a first
    // frame without sound, and players then skip both delays.
    val described = input.describesSong(first)
    if (described) input.read(first.length)
    var samples = if (described) -FRAME_SAMPLES / 2L else FRAME_SAMPLES / 2L
    var frame = 0L
    while (true) {
        val header = input.nextFrame(rate) ?: break
        if (header.intensityStereo) return null
        val position = samples * 1_000 / rate
        if (frame++ % step == 0L || position < EDGE_MS || position > durationMs - EDGE_MS) {
            curve.add(position, granules.read(input.bytes, input.start, header), FRAME_SAMPLES / 2L * header.channels)
        } else granules.skip(input.bytes, input.start, header)
        samples += FRAME_SAMPLES
    }
    return curve.finish()
}

internal const val FRAME_SAMPLES = 1_152
/** How many samples late sound comes out of a decoder. */
internal const val DECODER_DELAY = 529
/** How many frames tell how loud one of the 128 bars of the waveform is. */
private const val FRAMES_PER_BAR = 32
/** Shorter songs have only a few frames for each bar, or none, and take a decoder no time. */
private const val SHORTEST_MS = 15_000
/** How much of the start and the end is read completely, as silence usually ends and starts there. */
private const val EDGE_MS = 10_000L

/** Only this part of the spectrum counts. It holds nearly all the energy of music, and the decoders on desktop listen no higher. */
private const val HIGHEST_HZ = 4_000

/** A frame header of MPEG-1 Layer III, which nearly all MP3s use. */
internal class Mp3Header(val bits: Int) {
    val rateIndex get() = bits shr 10 and 3
    val rate get() = RATES[rateIndex]
    val channels get() = if (bits shr 6 and 3 == 3) 1 else 2
    /** Whether the first channel holds the sum of both. */
    val sumStereo get() = bits shr 6 and 3 == 1 && bits shr 5 and 1 == 1
    val intensityStereo get() = bits shr 6 and 3 == 1 && bits shr 4 and 1 == 1
    val length get() = 144_000 * KILOBITS[bits shr 12 and 15] / rate + (bits shr 9 and 1)
    /** Where the side information starts, after the header and its optional checksum. */
    val sideStart get() = if (bits shr 16 and 1 == 0) 6 else 4
    val sideSize get() = if (channels == 1) 17 else 32
    /** Where encoders write their notes on the song, which they place as if there was no checksum. */
    val notesStart get() = 4 + sideSize

    companion object {
        private val RATES = intArrayOf(44_100, 48_000, 32_000)
        private val KILOBITS = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0)

        fun of(bits: Int): Mp3Header? {
            // The last bit of FFFB only tells that there is no checksum.
            val layer3 = bits ushr 17 == 0xFFFB ushr 1
            return if (layer3 && KILOBITS[bits shr 12 and 15] > 0 && bits shr 10 and 3 != 3) Mp3Header(bits) else null
        }
    }
}

/** Reads a file front to back, frame by frame, and calls [ensureActive] before each piece so that it can be cancelled. */
internal class Mp3Input(private val file: InputStream, private val ensureActive: () -> Unit) {
    private val size = 128 * 1024
    /** With room for the bits that [BitReader] reads ahead. */
    val bytes = ByteArray(size + 8)
    /** Where the bytes that [read] returned last start. */
    var start = 0
        private set
    private var next = 0
    private var end = 0

    private fun require(count: Int): Boolean {
        if (end - next >= count) return true
        ensureActive()
        bytes.copyInto(bytes, 0, next, end)
        end -= next
        next = 0
        while (end < size) {
            val read = file.read(bytes, end, size - end)
            if (read < 0) break
            end += read
        }
        return end >= count
    }

    fun read(count: Int): Boolean {
        if (!require(count)) return false
        start = next
        next += count
        return true
    }

    /** The next four bytes, or 0 at the end. */
    private fun peek(offset: Int = 0): Int {
        if (!require(offset + 4)) return 0
        return (0..3).fold(0) { bits, index -> bits shl 8 or (bytes[next + offset + index].toInt() and 255) }
    }

    /** The header of the first frame, which has to follow the ID3 tag or start the file. */
    fun firstFrame(): Mp3Header? {
        if (peek() ushr 8 == 0x494433) {
            if (!read(10)) return null
            var rest = (6..9).fold(0) { size, index -> size shl 7 or (bytes[start + index].toInt() and 127) }
            while (rest > 0) {
                val part = minOf(rest, size)
                if (!read(part)) return null
                rest -= part
            }
        }
        return Mp3Header.of(peek())?.takeIf { Mp3Header.of(peek(it.length)) != null }
    }

    /** Reads the next frame, or returns null at the end. */
    fun nextFrame(rate: Int): Mp3Header? = (Mp3Header.of(peek())?.takeIf { it.rate == rate } ?: findFrame(rate))?.takeIf { read(it.length) }

    /** Whether the next frame holds an encoder's notes on the song (Xing, Info or VBRI) instead of sound. */
    fun describesSong(header: Mp3Header): Boolean =
        peek(header.notesStart).let { it == 0x58696E67 || it == 0x496E666F } || peek(36) == 0x56425249

    /** How many samples players skip before the song starts, or null if the next frame does not hold the notes of an encoder that tells. */
    fun skippedSamples(header: Mp3Header): Int? {
        val notes = header.notesStart
        if (peek(notes).let { it != 0x58696E67 && it != 0x496E666F }) return null
        // Four parts that can be left out come before the name of the encoder: the number of frames and of bytes, a table and the quality.
        val parts = peek(notes + 4)
        val encoder = notes + 8 + listOf(4, 4, 100, 4).withIndex().sumOf { (part, size) -> if (parts shr part and 1 == 1) size else 0 }
        // LAME, Lavf and Lavc
        if (peek(encoder).let { it != 0x4C414D45 && it != 0x4C617666 && it != 0x4C617663 }) return null
        return DECODER_DELAY + (peek(encoder + 21) ushr 20)
    }

    /** Looks for the next two frames in a row after damaged or foreign bytes. */
    private fun findFrame(rate: Int): Mp3Header? {
        while (read(1)) {
            val header = Mp3Header.of(peek())?.takeIf { it.rate == rate } ?: continue
            if (Mp3Header.of(peek(header.length))?.rate == rate) return header
        }
        return null
    }
}

/** Where each scale factor band ends. The first [long] belong to long blocks, the others to one of three short ones. */
internal class Mp3Bands(val ends: IntArray, val long: Int) {
    /** Where each value belongs in a spectrum in which the three windows of short blocks take turns. */
    val places = IntArray(ends.last()) { it }
    init {
        for (band in long until ends.size) {
            val window = (band - long) % 3
            val start = ends.getOrElse(band - 1) { 0 }
            val first = ends.getOrElse(band - window - 1) { 0 }
            for (line in start until ends[band]) places[line] = first + 3 * (line - start) + window
        }
    }
}

/** A spectrum while its values are read one after the other and stored at their [places]. */
internal class Mp3Lines {
    val values = FloatArray(576)
    var places = IntArray(0)
        private set
    var next = 0

    fun open(bands: Mp3Bands) {
        places = bands.places
        next = 0
        values.fill(0f, 0, places.size)
    }
}

/** Reads the spectrum of frames like [header], up to the [limit]th of its 576 values, as higher ones follow the lower ones. */
internal class Mp3Granules(header: Mp3Header, private val limit: Int) {
    private val longEdges = LONG_WIDTHS[header.rateIndex].runningFold(0, Int::plus).toIntArray()
    private val shortWidths = SHORT_WIDTHS[header.rateIndex]
    private val longBands = longEdges.drop(1).takeUntil { it >= limit }.map { minOf(it, limit) }.let { Mp3Bands(it.toIntArray(), it.size) }
    private val shortBands = Mp3Bands(shortEnds(0, 0), 0)
    private val mixedBands = Mp3Bands(longEdges.sliceArray(1..8) + shortEnds(3, 36), 8)

    /** The frames' main data. A frame's own can start up to 511 bytes before it, in the space earlier frames left. */
    private val main = ByteArray(4_096)
    private var mainSize = 0
    private val side = BitReader()
    private val bits = BitReader()
    private var factors = IntArray(40)
    private val gains = DoubleArray(40)
    private val lines = Mp3Lines()

    /** Short blocks hold three windows, one after the other in each band. */
    private fun shortEnds(first: Int, start: Int): IntArray {
        val ends = shortWidths.drop(first).runningFold(start) { line, width -> line + 3 * width }
        val bands = ends.drop(1).takeUntil { it >= limit }.size
        return (0 until bands * 3).map { ends[it / 3] + (it % 3 + 1) * shortWidths[first + it / 3] }.toIntArray()
    }

    /** Keeps what later frames need of the one at [start], and returns how much of the main data comes from earlier ones. */
    fun skip(bytes: ByteArray, start: Int, header: Mp3Header): Int {
        val from = start + header.sideStart + header.sideSize
        val own = (start + header.length - from).coerceAtLeast(0)
        val kept = minOf(mainSize, 511)
        main.copyInto(main, 0, mainSize - kept, mainSize)
        bytes.copyInto(main, kept, from, from + own)
        mainSize = kept + own
        return kept
    }

    private val channelFactors = Array(2) { IntArray(40) }
    /**
     * Reads both halves of a frame and calls [take] with the block and the spectrum of each channel, which only stays valid during the
     * call. Of channels stored as their sum and difference it only reads the sum. Returns false when parts of the frame are missing.
     */
    fun spectra(bytes: ByteArray, start: Int, header: Mp3Header, take: (half: Int, block: Block, lines: FloatArray) -> Unit): Boolean {
        val channels = header.channels
        val kept = skip(bytes, start, header)
        side.open(bytes, start + header.sideStart)
        val before = side.read(9)
        if (before > kept) return false
        side.read(if (channels == 1) 5 else 3)
        val shared = side.read(4 * channels)
        var position = (kept - before) * 8
        for (index in 0 until 2 * channels) {
            val half = index / channels
            val channel = index % channels
            val block = Block(side, longEdges)
            val end = position + block.length
            if (block.bigValues > 288 || end > mainSize * 8) return false
            if (channel == 0 || !header.sumStereo) {
                bits.open(main, position shr 3)
                bits.read(position and 7)
                factors = channelFactors[channel]
                readFactors(block, if (half == 0) 0 else shared shr 4 * (channels - 1 - channel) and 15)
                val complete = spectrum(block, end)
                if (complete) take(half, block, lines.values) else return false
            }
            position = end
        }
        return true
    }

    private fun bands(block: Block) = if (!block.short) longBands else if (block.mixed) mixedBands else shortBands

    /** Reads the [lines] of a block, or returns false when it is damaged and reads on past its [end]. */
    private fun spectrum(block: Block, end: Int): Boolean {
        val bands = bands(block)
        readGains(block, bands) { AMPLITUDES[it] }
        lines.open(bands)
        val bigEnd = minOf(block.bigValues * 2, bands.ends.last())
        var band = 0
        var region = 0
        while (lines.next < bigEnd) {
            while (lines.next >= block.regions[region]) region++
            val stop = minOf(bands.ends[band], block.regions[region], bigEnd)
            bits.pairs(block.tables[region], stop, gains[band].toFloat(), lines)
            if (stop == bands.ends[band]) band++
        }
        if (bits.position > end) return false
        eachSmall(block, lines.next, band, end) { line, itsBand, negative ->
            lines.values[lines.places[line]] = (if (negative) -gains[itsBand] else gains[itsBand]).toFloat()
        }
        return true
    }

    /** Calls [take] for the values from [start] on that are 1 or -1. The others there are 0, and all stop at the [end] of the block. */
    private inline fun eachSmall(block: Block, start: Int, startBand: Int, end: Int, take: (line: Int, band: Int, negative: Boolean) -> Unit) {
        val ends = bands(block).ends
        val last = ends.last()
        var line = start
        var band = startBand
        while (line < last) {
            val values = bits.quad(block.smallTable)
            if (bits.position > end) break
            for (index in 0 until minOf(4, last - line)) {
                if (values shl index and 8 != 0) take(line, band, values shl index and 128 != 0)
                if (++line == ends[band]) band++
            }
        }
    }

    /** The summed squares of the samples in the frame's first half, or null when parts of it are missing. */
    fun read(bytes: ByteArray, start: Int, header: Mp3Header): Double? {
        val channels = header.channels
        val kept = skip(bytes, start, header)
        side.open(bytes, start + header.sideStart)
        val before = side.read(9)
        if (before > kept) return null
        // Private bits, and which scale factors the second half shares with the first.
        side.read(if (channels == 1) 9 else 11)
        var position = (kept - before) * 8
        var energy = 0.0
        repeat(channels) {
            val block = Block(side, longEdges)
            val end = position + block.length
            if (block.bigValues > 288 || end > mainSize * 8) return null
            bits.open(main, position shr 3)
            bits.read(position and 7)
            readFactors(block)
            energy += energy(block, bands(block), end) ?: return null
            position = end
        }
        return energy
    }

    class Block(side: BitReader, longEdges: IntArray) {
        val length = side.read(12)
        val bigValues = side.read(9)
        val gain = side.read(8)
        val factorBits = FACTOR_BITS[side.read(4)]
        val switched = side.read(1) == 1
        val type: Int
        val short get() = type == 2
        val mixed: Boolean
        val tables = IntArray(3)
        val windowGains = IntArray(3)
        /** Where the values of each table end. */
        val regions = intArrayOf(36, 576, 576)
        val raised: Boolean
        val factorStep: Int
        val smallTable: Int
        init {
            if (switched) {
                type = side.read(2)
                mixed = side.read(1) == 1
                for (index in 0..1) tables[index] = side.read(5)
                for (index in 0..2) windowGains[index] = side.read(3)
            } else {
                type = 0
                mixed = false
                for (index in 0..2) tables[index] = side.read(5)
                val first = side.read(4) + 1
                regions[0] = longEdges[first]
                regions[1] = longEdges[minOf(first + side.read(3) + 1, 22)]
            }
            raised = side.read(1) == 1
            factorStep = 1 + side.read(1)
            smallTable = side.read(1)
        }
    }

    /** Leaves the factors that are [shared] with the first half of the frame as they are, for which each group of bands has a bit. */
    private fun readFactors(block: Block, shared: Int = 0) {
        val (low, high) = block.factorBits
        val lows = if (!block.short) 11 else if (block.mixed) 17 else 18
        val count = if (block.short) lows + 18 else 21
        for (band in factors.indices) {
            if (shared != 0 && band < 21 && shared shl (if (band < 6) 0 else (band - 1) / 5) and 8 != 0) continue
            factors[band] = if (band < lows) bits.read(low) else if (band < count) bits.read(high) else 0
        }
    }

    private inline fun readGains(block: Block, bands: Mp3Bands, power: (Int) -> Double) {
        for (band in bands.ends.indices) {
            val raise = if (block.raised && !block.short) RAISED[band] else 0
            val gain = block.gain + 200 - 2 * block.factorStep * (factors[band] + raise)
            gains[band] = power(if (band < bands.long) gain else gain - 8 * block.windowGains[(band - bands.long) % 3])
        }
    }

    /** The energy of a block, or null when it is damaged and reads on past its [end]. */
    private fun energy(block: Block, bands: Mp3Bands, end: Int): Double? {
        readGains(block, bands) { HALF_POWERS[it] }
        for (index in bands.ends.indices) gains[index] *= if (index < bands.long) LONG_ENERGY else SHORT_ENERGY
        val bigEnd = minOf(block.bigValues * 2, bands.ends.last())
        var total = 0.0
        var line = 0
        var band = 0
        var region = 0
        while (line < bigEnd) {
            while (line >= block.regions[region]) region++
            val stop = minOf(bands.ends[band], block.regions[region], bigEnd)
            total += gains[band] * bits.pairs(block.tables[region], (stop - line) / 2)
            line = stop
            if (line == bands.ends[band]) band++
        }
        if (bits.position > end) return null
        eachSmall(block, line, band, end) { _, itsBand, _ -> total += gains[itsBand] }
        return total
    }

    private companion object {
        /** How many values each scale factor band holds, for 44.1, 48 and 32 kHz. */
        val LONG_WIDTHS = listOf(
            listOf(4, 4, 4, 4, 4, 4, 6, 6, 8, 8, 10, 12, 16, 20, 24, 28, 34, 42, 50, 54, 76, 158),
            listOf(4, 4, 4, 4, 4, 4, 6, 6, 6, 8, 10, 12, 16, 18, 22, 28, 34, 40, 46, 54, 54, 192),
            listOf(4, 4, 4, 4, 4, 4, 6, 6, 8, 10, 12, 16, 20, 24, 30, 38, 46, 56, 68, 84, 102, 26))
        val SHORT_WIDTHS = listOf(
            listOf(4, 4, 4, 4, 6, 8, 10, 12, 14, 18, 22, 30, 56),
            listOf(4, 4, 4, 4, 6, 6, 10, 12, 14, 16, 20, 26, 66),
            listOf(4, 4, 4, 4, 6, 8, 12, 16, 20, 26, 34, 42, 12))
        val FACTOR_BITS = listOf(0 to 0, 0 to 1, 0 to 2, 0 to 3, 3 to 0, 1 to 1, 1 to 2, 1 to 3,
            2 to 1, 2 to 2, 2 to 3, 3 to 1, 3 to 2, 3 to 3, 4 to 2, 4 to 3)
        val RAISED = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 3, 3, 3, 2, 0)
        /** Powers of √2, which the gains count in, from the smallest a gain can reach. 210 means a gain of 1. */
        val HALF_POWERS = DoubleArray(460) { 2.0.pow((it - 410) / 2.0) }
        /** The same for the values themselves instead of their energy. */
        val AMPLITUDES = DoubleArray(460) { 2.0.pow((it - 410) / 4.0) }
        /** Turns the energy of the values of a long and of a short block into that of the samples they become. */
        const val LONG_ENERGY = 288.0
        const val SHORT_ENERGY = 96.0
    }
}

internal inline fun <T> List<T>.takeUntil(last: (T) -> Boolean): List<T> = indexOfFirst(last).let { if (it < 0) this else take(it + 1) }

/** Collects the energy of a song piece by piece, for its waveform and its sound edges. */
private class LoudnessCurve(private val durationMs: Long) {
    private val energy = DoubleArray(128)
    private val counts = LongArray(128)
    private val envelope = SoundEnvelope()
    private var read = 0
    private var unreadable = 0
    private var endMs = 0L
    private var lastReadMs = 0L
    /** The longest time between two pieces that could be read, outside the start and the end where all are. */
    private var widestGapMs = 0L

    /** Adds the summed [squares] of [count] samples that play from [positionMs] on, or null when they cannot be read. */
    fun add(positionMs: Long, squares: Double?, count: Long) {
        endMs = positionMs
        if (squares == null) { unreadable++; return }
        if (read++ > 0) widestGapMs = maxOf(widestGapMs, positionMs - lastReadMs)
        lastReadMs = positionMs
        val bar = (positionMs * 128 / durationMs).coerceIn(0, 127).toInt()
        energy[bar] += squares
        counts[bar] += count
        envelope.add(positionMs / SOUND_WINDOW_MS, squares, count)
    }

    /**
     * The result, or null when too much of the song is damaged or missing. Sound may begin or stop in a gap between two pieces,
     * so edges outside the start and the end move outwards to never cut it.
     */
    fun finish(): AudioAnalysis? {
        if (endMs < durationMs * 9 / 10 || unreadable * 10 >= read) return null
        return AudioAnalysis(energy.indices.map { sqrt(energy[it] / counts[it].coerceAtLeast(1)).toFloat().coerceIn(0f, 1f) },
            envelope.edges()?.let { edges ->
                val lastMs = durationMs - EDGE_MS
                SoundEdges(if (edges.startMs > EDGE_MS) (edges.startMs - widestGapMs).coerceAtLeast(EDGE_MS) else edges.startMs,
                    if (edges.endMs < lastMs) (edges.endMs + widestGapMs).coerceAtMost(lastMs) else edges.endMs)
            })
    }
}

internal class BitReader {
    private var bytes = ByteArray(0)
    private var next = 0
    private var cache = 0L
    private var cached = 0
    val position get() = next * 8 - cached

    fun open(bytes: ByteArray, start: Int) {
        this.bytes = bytes
        next = start
        cache = 0
        cached = 0
    }

    /** Leaves more than 32 bits in the cache, enough for the code of any pair of values with their signs. */
    private fun fill() {
        if (cached > 32) return
        val more = (bytes[next].toInt() shl 24) or (bytes[next + 1].toInt() and 255 shl 16) or
            (bytes[next + 2].toInt() and 255 shl 8) or (bytes[next + 3].toInt() and 255)
        cache = cache or (more.toLong() and 0xFFFFFFFF shl (32 - cached))
        next += 4
        cached += 32
    }
    private fun peek(count: Int) = (cache ushr (64 - count)).toInt()
    private fun skip(count: Int) { cache = cache shl count; cached -= count }

    fun read(count: Int): Int {
        if (count == 0) return 0
        fill()
        return peek(count).also { skip(count) }
    }

    /** Reads [count] pairs of values and returns the sum of their squares, for values that are stored to the power of ¾. */
    fun pairs(table: Int, count: Int): Double {
        val start = MP3_CODE_STARTS[table]
        val extra = MP3_EXTRA_BITS[table]
        var sum = 0.0
        repeat(count) {
            fill()
            var width = 5
            var leaf = MP3_CODES[start + peek(width)].toInt()
            while (leaf < 0) {
                skip(width)
                width = leaf and 7
                leaf = MP3_CODES[start + peek(width) - (leaf shr 3)].toInt()
            }
            skip(leaf shr 8)
            sum += square(leaf and 15, extra) + square(leaf shr 4 and 15, extra)
        }
        return sum
    }

    /** Reads pairs of values until [stop] into [lines], each raised to the power of 4/3 and times [gain]. */
    fun pairs(table: Int, stop: Int, gain: Float, lines: Mp3Lines) {
        val start = MP3_CODE_STARTS[table]
        val extra = MP3_EXTRA_BITS[table]
        val values = lines.values
        val places = lines.places
        var at = lines.next
        lines.next = stop
        while (at < stop) {
            fill()
            var width = 5
            var leaf = MP3_CODES[start + peek(width)].toInt()
            while (leaf < 0) {
                skip(width)
                width = leaf and 7
                leaf = MP3_CODES[start + peek(width) - (leaf shr 3)].toInt()
            }
            skip(leaf shr 8)
            if (leaf and 15 != 0) values[places[at]] = gain * value(leaf and 15, extra)
            if (leaf shr 4 and 15 != 0) values[places[at + 1]] = gain * value(leaf shr 4 and 15, extra)
            at += 2
        }
    }

    private fun value(small: Int, extra: Int): Float {
        var value = small
        if (small == 15 && extra > 0) {
            fill()
            value += peek(extra)
            skip(extra)
        }
        val negative = cache < 0
        skip(1)
        return if (negative) -VALUES[value] else VALUES[value]
    }

    private fun square(small: Int, extra: Int): Double {
        if (small == 0) return 0.0
        var value = small
        if (small == 15 && extra > 0) {
            fill()
            value += peek(extra)
            skip(extra)
        }
        // The sign makes no difference to the energy.
        skip(1)
        return SQUARES[value]
    }

    /** Reads which of four values are 1 instead of 0, the first in the highest of the lower four bits, and which are negative in the next four. */
    fun quad(table: Int): Int {
        fill()
        val codes = if (table == 1) MP3_QUADS_B else MP3_QUADS_A
        var leaf = codes[peek(4)].toInt()
        if (leaf and 8 == 0) leaf = codes[(leaf shr 3) + (if (leaf and 3 == 0) 0 else (cache shl 4 ushr (64 - (leaf and 3))).toInt())].toInt()
        skip(leaf and 7)
        val values = leaf shr 4 and 15
        var negative = 0
        for (bit in 3 downTo 0) if (values shr bit and 1 != 0) {
            if (cache < 0) negative = negative or (1 shl bit)
            skip(1)
        }
        return values or (negative shl 4)
    }

    private companion object {
        val VALUES = FloatArray(15 + (1 shl 13)) { it.toDouble().pow(4.0 / 3).toFloat() }
        val SQUARES = DoubleArray(15 + (1 shl 13)) { it.toDouble().pow(8.0 / 3) }
    }
}
