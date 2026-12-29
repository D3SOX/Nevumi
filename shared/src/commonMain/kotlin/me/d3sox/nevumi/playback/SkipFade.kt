package me.d3sox.nevumi.playback

/**
 * The fade from a song the listener skipped into the chosen one. [level] is the share of the volume the skipped song had, which is
 * less than 1 when another fade was running.
 */
internal class SkipFade(val level: Double) {
    /** Whether the skipped song is on its way out, which goes on even when the chosen one stops to buffer. */
    var started = false
        private set
    private var waitedMs = 0L

    /** Starts once the chosen song is [heard], or when the skipped one has played on for long enough while that loads. */
    fun start(heard: Boolean, elapsedMs: Long): Boolean {
        waitedMs += elapsedMs
        started = heard || waitedMs >= WAIT_MS
        return started
    }

    /** No longer than the listener's crossfade, if it is on, and short enough that neither song ends before the fade does. */
    fun durationMs(crossfadeMs: Long, skipped: PlaybackStatus?, chosen: PlaybackStatus?, speed: Double): Double {
        fun PlaybackStatus.leftMs() = if (durationMs > 0) (durationMs - positionMs) / speed else MAX_MS * 2
        return minOf(if (crossfadeMs > 0) minOf(crossfadeMs.toDouble(), MAX_MS) else MAX_MS, skipped?.leftMs() ?: MAX_MS,
            (chosen?.leftMs() ?: (MAX_MS * 2)) / 2).coerceAtLeast(25.0)
    }

    companion object {
        /** Longer crossfades would make skipping feel slow. */
        const val MAX_MS = 1_500.0
        private const val WAIT_MS = 1_000L
    }
}
