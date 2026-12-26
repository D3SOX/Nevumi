package me.d3sox.nevumi.playback

import kotlin.math.exp
import kotlin.math.pow

/** How much of a song is measured at a time. In less, low notes that sound together would seem to beat against each other. */
internal const val BEAT_WINDOW_MS = 20
/** Two simple low-pass filters at this frequency leave the bass. */
internal const val BEAT_BASS_HZ = 100

/**
 * Tells how hard the beat hits at each moment of a song, from 0 to 1. The bass is compared with what it was just before, since a
 * finished song is about equally loud all the way through. Players measure audio before it is heard, so the beats wait here until then.
 */
internal class BeatMeter {
    private class Beat(val positionMs: Double, val strength: Float)
    private val beats = ArrayDeque<Beat>()
    private var average: Double? = null
    private var strongest = 0.0
    private var strength = 0.0

    /** Takes the loudness of the [bass], from 0 to 1, in the [BEAT_WINDOW_MS] of the song from [positionMs] on. */
    @Synchronized fun add(positionMs: Double, bass: Double) {
        val usual = average ?: bass
        val rise = (bass - usual).coerceAtLeast(0.0)
        average = usual + (bass - usual) * (1 - kept(200))
        strongest = maxOf(rise, strongest * kept(6_000))
        // Measured against the song's strongest recent beat, unless the bass hardly changes or is hardly there.
        val hit = (rise / maxOf(strongest, usual * .35, .03)).pow(1.5)
        strength = maxOf(hit, strength * kept(130))
        beats.addLast(Beat(positionMs, strength.toFloat()))
        if (beats.size > 2_048) beats.removeFirst()
    }

    /** The beat at [positionMs], slightly early to make up for how long the cover takes to follow. Earlier ones are forgotten. */
    @Synchronized fun at(positionMs: Double): Float {
        val position = positionMs + LEAD_MS
        // mpv already counts up to zero in the next song or repeat while the end of the song before it is still heard.
        val index = heardAt(position) ?: (if (position < 0) songEnd()?.let { heardAt(it + position) } else null) ?: return 0f
        repeat(index) { beats.removeFirst() }
        return beats.first().strength
    }

    /** Positions start over in the next song and after a repeat, so the oldest match is the one that is heard. */
    private fun heardAt(position: Double) = beats.indices.firstOrNull {
        val start = beats[it].positionMs
        val next = beats.getOrNull(it + 1)?.positionMs
        position - start in 0.0..200.0 && (next == null || next > position || next < start)
    }

    /** Where the oldest song ends, once the one after it is measured too. */
    private fun songEnd() = beats.asSequence().zipWithNext().firstOrNull { (beat, next) -> next.positionMs < beat.positionMs }
        ?.let { (last) -> last.positionMs + BEAT_WINDOW_MS }

    @Synchronized fun clear() {
        beats.clear()
        average = null
        strongest = 0.0
        strength = 0.0
    }

    /** What is left after one window of something that fades over [milliseconds]. */
    private fun kept(milliseconds: Int) = exp(-BEAT_WINDOW_MS.toDouble() / milliseconds)

    private companion object { const val LEAD_MS = 60 }
}
