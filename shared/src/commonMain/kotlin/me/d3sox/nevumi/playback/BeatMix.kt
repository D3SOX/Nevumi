package me.d3sox.nevumi.playback

import kotlin.math.abs
import kotlin.math.roundToLong

/** A mix from the queue entry [playing] into [next] while it is prepared and runs. */
internal class BeatMix(val plan: MixPlan, val playing: String, val next: PlayableTrack) {
    /** Whether the incoming song's decoder was told to get ready. */
    var cued = false
    /** Whether the incoming song plays along, silently at first. */
    var joined = false
        private set
    /** Where the outgoing song was last seen. */
    var positionMs = plan.startMs
        private set
    /** Where the outgoing song was when the incoming one could first be heard. */
    private var openedAtMs: Double? = plan.startMs.takeIf { !plan.matched }
    /**
     * Whether the incoming song got to the part that can be heard. A decoder prepares its first sound before it learns about
     * the levels, so until then the volume is off.
     */
    val heard: Boolean get() = openedAtMs?.let { positionMs >= it } == true
    /** Whether the beats still belong together, which ends when the listener moves one of the songs. */
    private var matched = plan.matched
    private var lock: BeatLock? = null
    private var soughtAtMs = 0.0

    /** A change of the levels is heard this much later in the song, so it is made that much earlier. */
    private var leadMs = 0.0

    val levels: MixLevels get() = plan.levels(positionMs + leadMs, openedAtMs)
    /** How far ahead the incoming song was when it started, once that is measured. */
    val startErrorMs: Double? get() = lock?.firstErrorMs.takeIf { soughtAtMs == 0.0 }

    /** What is left of the [leader] before the incoming song starts to play along. */
    fun before(leader: PlaybackEngine, positionMs: Double, speed: Double): MixSound = plan.levels(positionMs + leader.latencyMs * speed, openedAtMs = null).outgoing

    fun join(follower: PlaybackEngine, speed: Double, nowMs: Double) {
        joined = true
        leadMs = follower.latencyMs * speed
        lock = BeatLock(follower.latencyMs.toDouble(), nowMs)
    }
    fun release() { matched = false }

    /**
     * Compares the positions of the outgoing song, the [leader], and of the [follower], which plays [rate] milliseconds of the
     * song in each millisecond while its beats fit. Returns the factor that brings it back on the beat, or null when there is
     * nothing to compare.
     */
    suspend fun follow(leader: PlaybackEngine, follower: PlaybackEngine, rate: Double, nowMs: Double): Double? {
        val place = leader.position() ?: return null
        val own = follower.position()
        positionMs = place.now()
        var tempo: Double? = null
        if (own != null && matched) {
            val errorMs = (own.now() - plan.incomingAt(place.now())) / rate
            if (abs(errorMs) <= LOST_MS) tempo = lock?.correct(errorMs, nowMs, audible = openedAtMs != null)
            else if (openedAtMs != null) matched = false
            else if (nowMs - soughtAtMs > SEEK_AGAIN_MS) {
                // Skipping silence moved the song on before it was its turn, or it was slow to start. Nobody hears the jump back.
                soughtAtMs = nowMs
                follower.seek(plan.incomingAt(place.now()).roundToLong().coerceAtLeast(0))
                lock = BeatLock(follower.latencyMs.toDouble(), nowMs)
            }
        }
        // Beats that have not met would be heard twice, so the incoming song stays silent until they do, but not for long.
        val met = lock?.locked == true || !matched || positionMs >= plan.latestOpeningMs
        if (openedAtMs == null && met && positionMs + leadMs >= plan.joinMs) openedAtMs = positionMs + leadMs
        return tempo
    }

    private companion object {
        /** Further off than any decoder starts late. */
        const val LOST_MS = 1_000.0
        const val SEEK_AGAIN_MS = 1_000.0
    }
}
