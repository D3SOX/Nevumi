package me.d3sox.nevumi.playback

import me.d3sox.nevumi.app.orNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * What an analysis found out about the songs around the current one. Lookups run in [scope] beside the player's worker, so the
 * timing of a fade never waits for one: until a lookup answers, the song counts as unknown, and a later look uses the answer.
 * The worker owns this object; [onWorker] brings the answers back to it.
 */
internal class SongLookup<T : Any>(private val scope: CoroutineScope, private val timeout: Duration, private val retry: Duration,
    private val onWorker: (() -> Unit) -> Unit, private val find: suspend (PlayableTrack) -> T?) {
    private class Answer<T>(val value: T?, val askAgain: TimeMark)
    private val answers = mutableMapOf<PlayableTrack, Answer<T>>()
    private val running = mutableMapOf<PlayableTrack, Job>()

    /** The answer for [track] so far. Without one this asks, and again after a while, as the song may be analyzed meanwhile. */
    operator fun get(track: PlayableTrack): T? {
        val answer = answers[track]
        val due = answer == null || answer.value == null && answer.askAgain.hasPassedNow()
        if (due && track !in running) running[track] = scope.launch {
            val self = coroutineContext.job
            val answered = withTimeoutOrNull(timeout) {
                val found = orNull { find(track) }
                Answer(found, TimeSource.Monotonic.markNow() + retry)
            }
            onWorker {
                // A dropped lookup may still get here while a newer one for the same song runs.
                if (running[track] === self) {
                    running -= track
                    // What took too long would again, so it waits much longer.
                    answers[track] = answered ?: Answer(null, TimeSource.Monotonic.markNow() + timeout * 10)
                }
            }
        }
        return answer?.value
    }

    /** Whether the search for [track] is over, even if it found nothing. */
    fun answered(track: PlayableTrack): Boolean = track in answers

    /** The answer without asking for one. */
    fun known(track: PlayableTrack): T? = answers[track]?.value

    /** Forgets all other songs and stops looking for them, as skipping through a queue would otherwise leave a lookup behind for each. */
    fun keepOnly(vararg tracks: PlayableTrack?) {
        answers.keys.retainAll { it in tracks }
        val dropped = running.keys.filterNot { it in tracks }
        dropped.forEach { running.remove(it)?.cancel() }
    }
}
