package me.d3sox.nevumi.playback

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** An in-place Fourier transform of [size] complex values, a power of two. */
internal class Fourier(private val size: Int) {
    init { require(size >= 2 && size and (size - 1) == 0) { "The size must be a power of two" } }
    private val steps = size.countTrailingZeroBits()
    private val cosines = DoubleArray(size) { cos(2 * PI * it / size) }
    private val sines = DoubleArray(size) { -sin(2 * PI * it / size) }
    private val reversed = IntArray(size).also { order ->
        for (index in 1 until size) order[index] = order[index shr 1] shr 1 or if (index and 1 != 0) size shr 1 else 0
    }

    fun transform(real: DoubleArray, imaginary: DoubleArray) {
        val cosines = cosines
        val sines = sines
        for (index in 0 until size) {
            val other = reversed[index]
            if (index < other) {
                val r = real[index]; real[index] = real[other]; real[other] = r
                val i = imaginary[index]; imaginary[index] = imaginary[other]; imaginary[other] = i
            }
        }
        // Two steps at once, as that reads and writes every value half as often. A size with an odd number of steps starts with a single one.
        var quarter = 1
        if (steps and 1 == 1) {
            for (pair in 0 until size / 2) {
                val low = 2 * pair
                val r = real[low + 1]; val i = imaginary[low + 1]
                real[low + 1] = real[low] - r; imaginary[low + 1] = imaginary[low] - i
                real[low] += r; imaginary[low] += i
            }
            quarter = 2
        }
        while (quarter < size) {
            val stride = size / (4 * quarter)
            for (place in 0 until quarter) {
                val cos1 = cosines[2 * place * stride]; val sin1 = sines[2 * place * stride]
                val cos2 = cosines[place * stride]; val sin2 = sines[place * stride]
                val cos3 = cosines[3 * place * stride]; val sin3 = sines[3 * place * stride]
                // Android starts a loop with a step slowly.
                for (group in 0 until stride) {
                    val first = place + 4 * quarter * group
                    val second = first + quarter; val third = second + quarter; val fourth = third + quarter
                    val br = real[second] * cos1 - imaginary[second] * sin1; val bi = real[second] * sin1 + imaginary[second] * cos1
                    val cr = real[third] * cos2 - imaginary[third] * sin2; val ci = real[third] * sin2 + imaginary[third] * cos2
                    val dr = real[fourth] * cos3 - imaginary[fourth] * sin3; val di = real[fourth] * sin3 + imaginary[fourth] * cos3
                    val ar = real[first]; val ai = imaginary[first]
                    val sumR = ar + br; val sumI = ai + bi
                    val gapR = ar - br; val gapI = ai - bi
                    val farSumR = cr + dr; val farSumI = ci + di
                    val farGapR = cr - dr; val farGapI = ci - di
                    real[first] = sumR + farSumR; imaginary[first] = sumI + farSumI
                    real[second] = gapR + farGapI; imaginary[second] = gapI - farGapR
                    real[third] = sumR - farSumR; imaginary[third] = sumI - farSumI
                    real[fourth] = gapR - farGapI; imaginary[fourth] = gapI + farGapR
                }
            }
            quarter *= 4
        }
    }
}

/**
 * Hands the powers in every [hop]th stretch of a sound to [take], once per frequency. A stretch is as long as the [window] that weighs it.
 * Two stretches share one transform, as each on its own would leave half of it empty.
 */
internal class Spectra(private val window: DoubleArray, private val hop: Int, private val take: (powers: DoubleArray) -> Unit) {
    private val size = window.size
    private val fourier = Fourier(size)
    /** The last [size] samples, stored twice so that they are always in one piece. */
    private val recent = FloatArray(2 * size)
    private var oldest = 0
    private var missing = size
    private val real = DoubleArray(size)
    private val imaginary = DoubleArray(size)
    /** Whether [real] holds a stretch that still needs a second one next to it. */
    private var waiting = false
    private val powers = DoubleArray(size / 2)

    fun add(sample: Float) {
        recent[oldest] = sample
        recent[oldest + size] = sample
        oldest = oldest + 1 and size - 1
        if (--missing > 0) return
        missing = hop
        val target = if (waiting) imaginary else real
        val from = oldest
        val recent = recent
        val window = window
        for (index in window.indices) target[index] = recent[from + index] * window[index]
        waiting = !waiting
        if (!waiting) transform(both = true)
    }

    /** The last stretch may have found no partner, so it is transformed with silence. */
    fun finish() {
        if (!waiting) return
        waiting = false
        imaginary.fill(0.0)
        transform(both = false)
    }

    private fun transform(both: Boolean) {
        val real = real
        val imaginary = imaginary
        val powers = powers
        val last = size - 1
        fourier.transform(real, imaginary)
        for (bin in powers.indices) powers[bin] = power(real[bin] + real[-bin and last], imaginary[bin] - imaginary[-bin and last])
        take(powers)
        if (!both) return
        for (bin in powers.indices) powers[bin] = power(imaginary[bin] + imaginary[-bin and last], real[bin] - real[-bin and last])
        take(powers)
    }

    /** The parts of each stretch are sums of mirrored values and so twice too large. */
    private fun power(real: Double, imaginary: Double) = (real * real + imaginary * imaginary) / 4
}

/** The window that lets a stretch of [size] samples begin and end softly. */
internal fun softWindow(size: Int) = DoubleArray(size) { 0.5 - 0.5 * cos(2 * PI * it / (size - 1)) }

/**
 * Tells how strongly new sounds set in, from the powers that [Spectra] finds. That is how much louder each frequency gets between two stretches
 * that lie [distance] apart, on average in the bands between the [edges]. A higher [loudness] lets quiet sounds count more.
 */
internal class Onsets(private val edges: List<Int>, private val loudness: Double, private val distance: Int) {
    private val history = Array(distance) { DoubleArray(edges.last()) }
    private val rises = DoubleArray(edges.last())
    private var count = 0
    val bands = List(edges.size - 1) { GrowingFloats() }

    fun add(powers: DoubleArray) {
        val past = history[count % distance]
        val rises = rises
        val loudness = loudness
        for (bin in rises.indices) {
            val level = 1 + loudness * sqrt(powers[bin])
            rises[bin] = max(1.0, level / past[bin])
            past[bin] = level
        }
        for (band in bands.indices) {
            // The logarithm of a product is the sum of the logarithms, which take far longer than anything else here.
            var product = 1.0
            for (bin in edges[band] until edges[band + 1]) product *= rises[bin]
            // At first there is nothing to compare with.
            bands[band].add(if (count < distance) 0f else (ln(min(product, Double.MAX_VALUE)) / (edges[band + 1] - edges[band]).coerceAtLeast(1)).toFloat())
        }
        count++
    }
}
