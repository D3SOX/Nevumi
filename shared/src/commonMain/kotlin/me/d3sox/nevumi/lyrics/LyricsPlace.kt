package me.d3sox.nevumi.lyrics

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformLatest
import me.d3sox.nevumi.playback.PlaybackStatus

/** The last line and the last of its words reached in synced lyrics, or -1 before the first. */
internal data class LyricsPlace(val line: Int, val word: Int)

internal fun Lyrics.placeAt(positionMs: Long): LyricsPlace {
    val line = lines.indexOfLast { it.startMs <= positionMs }
    return LyricsPlace(line, lines.getOrNull(line)?.words?.indexOfLast { it.startMs <= positionMs } ?: -1)
}

private fun Lyrics.nextChangeAfter(positionMs: Long): Long? =
    lines.asSequence().flatMap { line -> sequenceOf(line.startMs) + line.words.asSequence().map { it.startMs } }.filter { it > positionMs }.minOrNull()

/** A reported position can trail the time that has passed since the last one by this much without the listener seeking back. */
private const val JITTER_MS = 400L

/** Follows [lyrics] as they are sung. The engines report their position only a few times a second, so changes in between are timed here. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun Flow<PlaybackStatus>.lyricsPlace(lyrics: Lyrics): Flow<LyricsPlace> = flow {
    var reached = 0L
    emitAll(distinctUntilChanged { old, new -> old.positionMs == new.positionMs && old.playing == new.playing && old.speed == new.speed }
        .transformLatest { status ->
            // Without this, a line shown on time could give way to the one before it for a moment.
            var position = if (status.playing && status.positionMs in reached - JITTER_MS..reached) reached else status.positionMs
            while (true) {
                reached = position
                emit(lyrics.placeAt(position))
                val next = lyrics.nextChangeAfter(position)
                if (!status.playing || next == null) break
                delay(((next - position) / status.speed).toLong())
                position = next
            }
        })
}.distinctUntilChanged()
