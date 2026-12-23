package me.d3sox.nevumi.playback

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * How Automix blends one song into the next. [joinMs], [bassSwapMs] and [endMs] are positions in the outgoing song: where the
 * incoming song becomes audible, where it takes over the bass, and where the outgoing song has faded out. At [anchorMs]
 * of the outgoing song the incoming one is at [incomingAnchorMs], and [stretch] of its milliseconds pass for each one of
 * the outgoing song, so their beats fall together.
 */
internal data class MixPlan(val joinMs: Double, val bassSwapMs: Double, val endMs: Double, val anchorMs: Double, val incomingAnchorMs: Double,
    val stretch: Double, private val beatMs: Double) {
    /** Where the incoming song belongs while the outgoing one is at [positionMs]. */
    fun incomingAt(positionMs: Double) = incomingAnchorMs + (positionMs - anchorMs) * stretch

    /** How fast the outgoing song plays during the mix. The two songs meet halfway, so neither is far from its own pitch. */
    val outgoingTempo get() = 1 / sqrt(stretch)

    /**
     * Where the incoming song starts from its very beginning. Its sound before the first phrase stays silent, which gives it
     * time to settle on the beat.
     */
    val startMs: Double get() = anchorMs - incomingAnchorMs / stretch

    /** The last moment the incoming song may become audible; it then has to blend in with whatever beat it has. */
    val latestOpeningMs: Double get() = joinMs + (endMs - joinMs) * 0.3

    /** Where the incoming song becomes the one that plays, halfway through the mix. */
    val handOverMs: Double get() = (joinMs + endMs) / 2

    /** The levels at [positionMs], when the incoming song could first be heard at [openedAtMs]. */
    fun levels(positionMs: Double, openedAtMs: Double? = joinMs): MixLevels {
        val progress = ((positionMs - joinMs) / (endMs - joinMs)).coerceIn(0.0, 1.0)
        // Slightly quieter in the middle than a plain crossfade: drums that fall together add up and would overload the output.
        val outgoing = cos(progress * PI / 2).coerceAtLeast(0.0).pow(1.5)
        if (openedAtMs == null) return MixLevels(outgoing, 0.0, 1.0, 0.0)
        val incoming = sin(progress * PI / 2).pow(1.5) * smooth((positionMs - openedAtMs) / (2 * beatMs))
        // Two basses at once sound muddy and overload the output, so one song has it at a time. It keeps its full strength while
        // the rest of the song fades, or the music would lose its drive. The change takes two beats within the mix, and as kick
        // drums that fall together add up, the two shares do as well.
        val changeMs = min(bassSwapMs - beatMs, endMs - 2 * beatMs).coerceAtLeast(openedAtMs)
        val swapped = smooth((positionMs - changeMs) / (2 * beatMs))
        return MixLevels(outgoing, incoming, 1 - swapped, swapped)
    }

    private fun smooth(share: Double) = share.coerceIn(0.0, 1.0).let { it * it * (3 - 2 * it) }
}

/** How loud the two songs of a mix and their basses are, as factors. */
internal data class MixLevels(val outgoing: Double, val incoming: Double, val outgoingBass: Double, val incomingBass: Double)

/**
 * Plans the mix from [outgoing] into [incoming] so that phrases line up and it starts no earlier than [fromMs] of the
 * outgoing song, or returns null when their beats cannot be matched well.
 */
internal fun planMix(outgoing: SongRhythm, incoming: SongRhythm, fromMs: Double = 0.0): MixPlan? {
    val out = outgoing.beats ?: return null
    val next = incoming.beats ?: return null
    val stretch = out.beatMs.tempoRatio(next.beatMs)
    if (abs(ln(stretch)) > ln(MAX_STRETCH)) return null
    val beat = out.beatMs
    // A beat of a song at half the tempo spans two of the other.
    val nextBeats = next.beatMs / stretch / beat
    val longest = min(MAX_MIX_MS, min(out.outroMs, next.outroMs / stretch) / 3) / beat
    val keys = outgoing.keyDistance(incoming, 12 * log2(stretch))
    val clashes = keys != null && keys > 2
    val wanted = wantedBeats(next.introBeats * nextBeats, out.outroBeats.toDouble(), fits = keys != null && keys <= 1, clashes)
    // Best is a mix in which the bass of the incoming song enters just before the outgoing one is gone. Clashing melodies are not worth a long wait.
    val drop = (next.bassInBeats * nextBeats).takeIf { it >= SHORT_MIX && it <= if (clashes) MEDIUM_MIX.toDouble() else longest }
    val lengths = listOfNotNull(drop, wanted.toDouble(), MEDIUM_MIX.toDouble().takeIf { it < wanted }, SHORT_MIX.toDouble()).distinct()
    return lengths.filter { it <= longest }.firstNotNullOfOrNull { length ->
        plan(out, next, stretch, length, next.bassInBeats * nextBeats)?.takeIf { it.startMs >= fromMs && it.endMs - it.joinMs <= MAX_MIX_MS * 1.3 }
    }
}

/**
 * How long a mix should be. Calm parts leave room for the other song, and so do melodies in keys that fit. Otherwise the change
 * is quick.
 */
private fun wantedBeats(calmIntro: Double, calmOutro: Double, fits: Boolean, clashes: Boolean) = when {
    min(calmIntro, calmOutro) >= LONG_MIX -> LONG_MIX
    max(calmIntro, calmOutro) < SHORT_MIX && !fits -> SHORT_MIX
    clashes && min(calmIntro, calmOutro) < MEDIUM_MIX -> SHORT_MIX
    else -> MEDIUM_MIX
}

/** A mix of at least [length] beats, give or take one bar, that starts with a phrase of both songs. */
private fun plan(out: BeatGrid, next: BeatGrid, stretch: Double, length: Double, bassIn: Double): MixPlan? {
    val beat = out.beatMs
    val end = out.outroMs
    // A song that starts in the middle of a phrase joins that much later, so the phrases still line up.
    val late = max(0.0, -next.introMs / stretch)
    var anchor = end - out.outroPhraseBeats * beat
    while (end - anchor - late < (length - 4) * beat) anchor -= PHRASE * beat
    val join = anchor + late
    if (join < out.introMs) return null
    // The bass changes hands in the middle, or where one song has none if that is earlier or later.
    val entry = anchor + bassIn * beat
    val exit = end - out.bassOutBeats * beat
    val swap = ((join + end) / 2).coerceIn(min(entry, exit), max(entry, exit)).coerceIn(join, end)
    return MixPlan(join, anchor + round((swap - anchor) / (4 * beat)) * 4 * beat, end, anchor, next.introMs, stretch, beat)
}

private const val PHRASE = 16
private const val SHORT_MIX = 16
private const val MEDIUM_MIX = 32
private const val LONG_MIX = 64
private const val MAX_MIX_MS = 32_000.0

/** The largest difference in tempo that is matched; each song then plays 4 % faster or slower, two thirds of a semitone. */
internal const val MAX_STRETCH = 1.08

/** Where the bass of a song ends: kick drums and bass lines lie below, voices above. */
internal const val MIX_BASS_HZ = 180.0
internal const val MIX_BASS_Q = 0.7
