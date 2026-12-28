package me.d3sox.nevumi.playback

import me.d3sox.nevumi.library.TrackSource

interface AudioWaveforms {
    suspend fun load(source: TrackSource, durationMs: Long): List<Float>
    /** Read a prepared result without starting a decoder. */
    suspend fun cached(source: TrackSource): List<Float>? = null
    /** Where the song's sound starts and ends, read from a prepared result without starting a decoder. */
    suspend fun soundEdges(source: TrackSource): SoundEdges? = null
    /** The song's tempo, key and beats. With its [durationMs] it is analyzed when no prepared result has them yet. */
    suspend fun rhythm(source: TrackSource, durationMs: Long? = null): SongRhythm? = null
    /** Listens to an excerpt from the middle of the song; the result is not kept here. */
    suspend fun sound(source: TrackSource, durationMs: Long): SoundProfile? = null
}
