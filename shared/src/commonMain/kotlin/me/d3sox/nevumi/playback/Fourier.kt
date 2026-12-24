package me.d3sox.nevumi.playback

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** An in-place Fourier transform of [size] complex values, a power of two. */
internal class Fourier(private val size: Int) {
    init { require(size >= 2 && size and (size - 1) == 0) { "The size must be a power of two" } }
    private val cosines = DoubleArray(size / 2) { cos(2 * PI * it / size) }
    private val sines = DoubleArray(size / 2) { -sin(2 * PI * it / size) }
    private val reversed = IntArray(size).also { order ->
        for (index in 1 until size) order[index] = order[index shr 1] shr 1 or if (index and 1 != 0) size shr 1 else 0
    }

    fun transform(real: DoubleArray, imaginary: DoubleArray) {
        for (index in 0 until size) {
            val other = reversed[index]
            if (index < other) {
                val r = real[index]; real[index] = real[other]; real[other] = r
                val i = imaginary[index]; imaginary[index] = imaginary[other]; imaginary[other] = i
            }
        }
        var half = 1
        while (half < size) {
            val stride = size / (2 * half)
            for (start in 0 until size step 2 * half) {
                var twiddle = 0
                for (low in start until start + half) {
                    val high = low + half
                    val r = real[high] * cosines[twiddle] - imaginary[high] * sines[twiddle]
                    val i = real[high] * sines[twiddle] + imaginary[high] * cosines[twiddle]
                    real[high] = real[low] - r; imaginary[high] = imaginary[low] - i
                    real[low] += r; imaginary[low] += i
                    twiddle += stride
                }
            }
            half *= 2
        }
    }
}
