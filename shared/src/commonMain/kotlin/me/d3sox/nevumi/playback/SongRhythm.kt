package me.d3sox.nevumi.playback

import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * What the analysis heard of a song's tempo and key. [beats] is null when the beat is unsteady or unclear, as in live
 * recordings, so nothing is ever mixed on a guess. An analyzed song without a steady beat keeps an empty value.
 */
@Serializable
data class SongRhythm(val key: MusicalKey? = null, val beats: BeatGrid? = null) {
    val bpm: Double? get() = beats?.let { 60_000 / it.beatMs }

    /** How far apart the keys are when [next] plays [semitones] higher to match the tempo, or null when one is unknown. */
    internal fun keyDistance(next: SongRhythm, semitones: Double): Int? {
        if (key == null || next.key == null) return null
        val shift = semitones.roundToInt()
        return if (abs(semitones - shift) > OUT_OF_TUNE) MusicalKey.FURTHEST else key.distance(next.key.copy(tonic = (next.key.tonic + shift).mod(12)))
    }

    private companion object {
        /** Further between two semitones, a song is in tune with nothing. */
        const val OUT_OF_TUNE = 0.35
    }
}

/**
 * A steady beat, in milliseconds of the song's own time. [introMs] is the phrase start the song begins on, which can lie
 * before its first sound, and [outroMs] the end of its last bar, which lies [outroPhraseBeats] after a phrase start. The first
 * [introBeats] and the last [outroBeats] are calm: they lack the bass or some of the melody of the main part. The bass itself
 * enters after [bassInBeats] and is gone for the last [bassOutBeats]. The first [bareBeats] hold next to nothing, and the first
 * [drumlessBeats] have neither drums nor bass. [opensLoud] and [endsLoud] tell a song that is cut from a longer recording, such as a
 * live album or a DJ mix, from one that begins and ends by itself.
 */
@Serializable
data class BeatGrid(val beatMs: Double, val introMs: Double, val outroMs: Double, val introBeats: Int = 0, val outroBeats: Int = 0,
    val bassInBeats: Int = 0, val bassOutBeats: Int = 0, val outroPhraseBeats: Int = 0, val opensLoud: Boolean = false, val endsLoud: Boolean = false,
    val bareBeats: Int = 0, val drumlessBeats: Int = 0) {
    fun valid() = beatMs in 250.0..1_200.0 && introMs.isFinite() && outroMs.isFinite() && introMs < outroMs && introBeats >= 0 && outroBeats >= 0 &&
        bassInBeats >= 0 && bassOutBeats >= 0 && outroPhraseBeats in 0..15 && bareBeats >= 0 && drumlessBeats >= 0
}

/** One of the 24 major and minor keys; [tonic] counts semitones up from C. */
@Serializable
data class MusicalKey(val tonic: Int, val minor: Boolean) {
    /** The position on the circle of fifths, where neighbours share all but one note and a minor key sits with its relative major. */
    private val fifths get() = ((if (minor) tonic + 3 else tonic) * 7).mod(12)

    /** How far apart two keys are for mixing: 0 for the same key, 1 for keys that share almost all notes, up to [FURTHEST]. */
    fun distance(other: MusicalKey): Int {
        val steps = abs(fifths - other.fifths)
        return minOf(steps, 12 - steps) + if (minor != other.minor) 1 else 0
    }

    /** The name musicians use, such as Am or F♯. */
    override fun toString() = if (minor) MINOR_NAMES[tonic] + "m" else MAJOR_NAMES[tonic]

    internal companion object {
        const val FURTHEST = 7
        private val MAJOR_NAMES = listOf("C", "D♭", "D", "E♭", "E", "F", "F♯", "G", "A♭", "A", "B♭", "B")
        private val MINOR_NAMES = listOf("C", "C♯", "D", "E♭", "E", "F", "F♯", "G", "G♯", "A", "B♭", "B")
    }
}

/**
 * How much faster [other] runs than this tempo, as a factor near 1. Half and double time count as the same tempo, since
 * their beats still fall together.
 */
internal fun Double.tempoRatio(other: Double): Double {
    val octaves = (ln(other / this) / ln(2.0)).roundToInt()
    var ratio = other / this
    repeat(abs(octaves)) { ratio = if (octaves > 0) ratio / 2 else ratio * 2 }
    return ratio
}
