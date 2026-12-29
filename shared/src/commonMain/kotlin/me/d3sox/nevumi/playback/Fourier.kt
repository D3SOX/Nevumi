package me.d3sox.nevumi.playback

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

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
