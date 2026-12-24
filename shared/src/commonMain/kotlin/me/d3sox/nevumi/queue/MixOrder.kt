package me.d3sox.nevumi.queue

import me.d3sox.nevumi.playback.MAX_STRETCH
import me.d3sox.nevumi.playback.SongRhythm
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.round

/**
 * Orders [songs] so that each mixes well into the next, beginning after a song with the rhythm [first]: neighbours get
 * similar tempos and keys that fit. Songs without a known beat follow at the end in their old order.
 */
internal fun <T> mixOrder(first: SongRhythm?, songs: List<T>, rhythm: (T) -> SongRhythm?): List<T> {
    val (known, unknown) = songs.map { it to rhythm(it) }.partition { it.second?.beats != null }
    if (known.size < 2) return songs
    val stops = known.map { MixStop(requireNotNull(it.second)) }
    val start = first?.takeIf { it.beats != null }?.let(::MixStop)
    return MixRoute(stops.size, { from, to -> stops[from].costTo(stops[to]) }, { to -> start?.costTo(stops[to]) ?: 0.0 })
        .find().map { known[it].first } + unknown.map { it.first }
}

/** Finds a cheap way through [size] songs, where [cost] rates each step and [startCost] the first. */
private class MixRoute(private val size: Int, private val cost: (Int, Int) -> Double, private val startCost: (Int) -> Double) {
    /** The steps between all songs, for queues short enough to try many orders. */
    private val steps = if (size <= MAX_REFINED) Array(size) { from -> DoubleArray(size) { to -> if (from == to) 0.0 else cost(from, to) } } else null
    private val starts = DoubleArray(size, startCost)
    private val route = ArrayList<Int>(size)

    private fun step(from: Int, to: Int) = when {
        to !in route.indices -> 0.0
        from < 0 -> starts[route[to]]
        else -> steps?.let { it[route[from]][route[to]] } ?: cost(route[from], route[to])
    }

    fun find(): List<Int> {
        val left = (0 until size).toMutableList()
        while (left.isNotEmpty()) {
            val last = route.lastOrNull()
            route += left.removeAt(left.indices.minBy { index -> if (last == null) starts[left[index]] else steps?.let { it[last][left[index]] } ?: cost(last, left[index]) })
        }
        // Always taking the best next song leaves the misfits for the end. Turning around a stretch of the queue, or moving a song
        // elsewhere, wherever the songs then fit better, spreads them out.
        if (steps != null) repeat(MAX_CHANGES) { if (!turn() && !move()) return route }
        return route
    }

    private fun turn(): Boolean {
        for (start in route.indices) for (end in start + 1 until size) {
            // Mixing works equally well both ways, so only the ends of the stretch change.
            val before = step(start - 1, start) + step(end, end + 1)
            if (step(start - 1, end) + step(start, end + 1) < before - LEAST_GAIN) {
                route.subList(start, end + 1).reverse()
                return true
            }
        }
        return false
    }

    private fun move(): Boolean {
        for (song in route.indices) {
            val gain = step(song - 1, song) + step(song, song + 1) - step(song - 1, song + 1)
            for (after in -1 until size) {
                if (after == song || after == song - 1) continue
                if (step(after, song) + step(song, after + 1) - step(after, after + 1) < gain - LEAST_GAIN) {
                    val moved = route.removeAt(song)
                    route.add(if (after > song) after else after + 1, moved)
                    return true
                }
            }
        }
        return false
    }

    private companion object {
        const val MAX_REFINED = 300
        const val MAX_CHANGES = 1_000
        const val LEAST_GAIN = 1e-9
    }
}

/** A song on the way through the queue, with what the many comparisons need. */
private class MixStop(private val rhythm: SongRhythm) {
    private val octave = log2(requireNotNull(rhythm.beats).beatMs)

    /**
     * How badly [next] mixes into this song, 0 for the same tempo and key. Two small steps in tempo are better than a large
     * one, and songs too far apart to match cost more than any that can be mixed.
     */
    fun costTo(next: MixStop): Double {
        // Half and double time count as the same tempo.
        val stretch = (next.octave - octave).let { it - round(it) }
        val tempo = abs(stretch) / LARGEST_STRETCH
        val keys = when (rhythm.keyDistance(next.rhythm, if (tempo <= 1) 12 * stretch else 0.0)) { 0 -> 0.0; 1 -> 0.1; 2, null -> 0.4; else -> 0.8 }
        return if (tempo <= 1) 1.5 * tempo * tempo + keys else 3 * tempo + keys
    }

    private companion object { val LARGEST_STRETCH = log2(MAX_STRETCH) }
}
