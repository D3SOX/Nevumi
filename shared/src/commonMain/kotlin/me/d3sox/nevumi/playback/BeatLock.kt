package me.d3sox.nevumi.playback

import kotlin.math.abs
import kotlin.math.sign

/**
 * Keeps the beats of two playing songs together. Two decoders never start at the exact moment they are told to, so this
 * measures how far the incoming song is off and lets it run slightly faster or slower until it is back in place. A change
 * of tempo is heard [latencyMs] after it was asked for, as the audio buffered until then still plays at the old one.
 */
internal class BeatLock(private val latencyMs: Double, startedAtMs: Double) {
    private val errors = ArrayDeque<Double>()
    private var bend = 0.0
    private var bentAtMs = 0.0
    /** The first positions after a start are still guesses. */
    private var measureFromMs = startedAtMs + 350

    /** How far the incoming song was ahead when it was first measured, which tells how early or late it was started. */
    var firstErrorMs: Double? = null
        private set
    /** Whether the beats have met. */
    var locked = false
        private set

    /**
     * Takes a measurement at [nowMs] of how many milliseconds the incoming song is ahead and returns the factor to play it
     * at. While the song is not [audible], it catches up as fast as it can; later it bends too little to sound out of tune.
     */
    fun correct(errorMs: Double, nowMs: Double, audible: Boolean): Double {
        if (nowMs < measureFromMs) return 1.0
        errors.addLast(errorMs)
        if (errors.size > SAMPLES) errors.removeFirst()
        if (bend != 0.0) {
            // The latest part of the correction is not heard yet, so it ends before the measurements show that it is enough.
            val left = middle(errors.takeLast(3)) * sign(-bend) - abs(bend) * minOf(nowMs - bentAtMs, latencyMs)
            // What was fast enough while nobody heard it is too fast now, so the rest is measured and corrected again.
            if (left > 0 && (!audible || abs(bend) <= AUDIBLE_BEND)) return 1 + bend
            bend = 0.0
            measureFromMs = nowMs + latencyMs + SETTLE_MS
            errors.clear()
            return 1.0
        }
        if (errors.size < SAMPLES) return 1.0
        // A single late reading must not move the song, so the middle one counts.
        val error = middle(errors)
        if (firstErrorMs == null) firstErrorMs = error
        if (abs(error) <= if (locked) LOOSE_MS else TIGHT_MS) { locked = true; return 1.0 }
        bend = -sign(error) * (abs(error) / 500).coerceIn(0.002, if (audible) AUDIBLE_BEND else 0.25)
        bentAtMs = nowMs
        return 1 + bend
    }

    private fun middle(values: List<Double>) = values.sorted()[values.size / 2]

    private companion object {
        const val SAMPLES = 7
        /** A twelfth of a semitone. */
        const val AUDIBLE_BEND = 0.005
        /** Two drums this close sound as one. */
        const val TIGHT_MS = 3.0
        /** Once together, the songs are left alone until they are this far apart, so readings that vary do not move them. */
        const val LOOSE_MS = 5.0
        const val SETTLE_MS = 60.0
    }
}
