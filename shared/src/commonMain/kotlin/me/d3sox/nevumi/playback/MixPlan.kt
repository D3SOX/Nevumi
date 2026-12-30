package me.d3sox.nevumi.playback

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sqrt

/**
 * How Automix blends one song into the next. [joinMs], [bassSwapMs] and [endMs] are positions in the outgoing song: where the
 * incoming song becomes audible, where it has taken over the bass, and where the outgoing song has faded out. At [anchorMs]
 * of the outgoing song the incoming one is at [incomingAnchorMs], and [stretch] of its milliseconds pass for each one of
 * the outgoing song, so their beats fall together. With [bassEnters] the incoming song has no bass of its own before the swap.
 */
internal data class MixPlan(val joinMs: Double, val bassSwapMs: Double, val endMs: Double, val anchorMs: Double, val incomingAnchorMs: Double,
    val stretch: Double, private val beatMs: Double, private val bassEnters: Boolean = false) {
    /** Where the incoming song belongs while the outgoing one is at [positionMs]. */
    fun incomingAt(positionMs: Double) = incomingAnchorMs + (positionMs - anchorMs) * stretch

    /** How fast the outgoing song plays during the mix. The two songs meet halfway, so neither is far from its own pitch. */
    val outgoingTempo get() = 1 / sqrt(stretch)

    /**
     * Where the incoming song starts from its very beginning. What comes before the mix stays silent, which gives it time to
     * settle on the beat.
     */
    val startMs: Double get() = anchorMs - incomingAnchorMs / stretch

    /** The last moment the incoming song may become audible; it then has to blend in with whatever beat it has. */
    val latestOpeningMs: Double get() = (joinMs + endMs) / 2

    /** Where the incoming song becomes the one that plays, halfway through the mix. */
    val handOverMs: Double get() = (joinMs + endMs) / 2

    /**
     * The levels at [positionMs], when the incoming song could first be heard at [openedAtMs]. As with the faders of a DJ, the
     * incoming song comes up under the outgoing one, which keeps its sound until the bass changes hands and only then goes. The
     * two never add up to much more than one song, as nothing keeps the output from overloading.
     */
    fun levels(positionMs: Double, openedAtMs: Double? = joinMs): MixLevels {
        // Until the incoming song is heard, the other one plays on as before.
        if (openedAtMs == null) return MixLevels(1.0, 0.0, 1.0, 0.0)
        val riseMs = min(16 * beatMs, (endMs - joinMs) / 4)
        val changeMs = 2 * beatMs
        // Two basses at once sound muddy and overload the output, so one song has it at a time.
        val swapMs = max(bassSwapMs, openedAtMs + changeMs).coerceAtMost(endMs)
        val swapped = smooth((positionMs - swapMs + changeMs) / changeMs)
        val leaveMs = min(swapMs - changeMs, endMs - 2 * changeMs)
        val left = smooth((positionMs - leaveMs) / (endMs - leaveMs))
        val risen = smooth((positionMs - openedAtMs) / riseMs)
        // The songs approach each other before the swap, or the incoming one would suddenly be much louder.
        val halfwayMs = (joinMs + swapMs - changeMs) / 2
        val shared = risen * (smooth((positionMs - halfwayMs) / (swapMs - changeMs - halfwayMs).coerceAtLeast(changeMs)) + 2 * swapped) / 3
        val outgoing = 1 - 0.2 * risen - 0.4 * shared - 0.4 * left
        val incoming = 0.45 * risen + 0.4 * shared + 0.15 * risen * left
        // A bass much louder than the rest of its song would turn its kick drum into a dull thump, so it stays close to it.
        val outgoingBass = (1 - 0.1 * risen) * min(1 - swapped * risen, outgoing / 0.75)
        // There is no bass to hold back before it enters, and what else lies low, such as voices, would sound thin without it.
        val waiting = if (bassEnters && swapMs <= bassSwapMs) incoming else 0.0
        return MixLevels(outgoing, incoming, outgoingBass, waiting + (0.9 + 0.1 * left - waiting) * swapped * risen)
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
    // A beat of a song at half the tempo spans two of the other.
    val nextBeats = next.beatMs / stretch / out.beatMs
    val longest = min(MAX_MIX_MS, min(out.outroMs, next.outroMs / stretch) / 3) / out.beatMs
    val keys = outgoing.keyDistance(incoming, 12 * log2(stretch))
    val clashes = keys != null && keys > 2
    val wanted = wantedBeats(next.introBeats * nextBeats, out.outroBeats.toDouble(), fits = keys != null && keys <= 1, clashes)
    // Best is a mix in which the bass of the incoming song enters just as the outgoing one is gone. Clashing melodies are not worth a long wait.
    val drop = (next.bassInBeats * nextBeats).takeIf { it >= wanted && it <= if (clashes) MEDIUM_MIX.toDouble() else longest }
    val lengths = listOfNotNull(drop, wanted.toDouble(), MEDIUM_MIX.toDouble().takeIf { it < wanted }, SHORT_MIX.toDouble()).distinct()
    return lengths.filter { it <= longest }.firstNotNullOfOrNull { length ->
        plans(out, next, stretch, length, nextBeats).firstOrNull { it.startMs >= fromMs && it.endMs - it.joinMs <= MAX_MIX_MS * 1.3 }
    }
}

/**
 * How long a mix should be. Calm parts leave room for the other song, and so do melodies in keys that fit. Otherwise the change
 * is quick.
 */
private fun wantedBeats(calmIntro: Double, calmOutro: Double, fits: Boolean, clashes: Boolean) = when {
    clashes -> if (calmOutro >= MEDIUM_MIX) MEDIUM_MIX else SHORT_MIX
    min(calmIntro, calmOutro) >= LONG_MIX -> LONG_MIX
    max(calmIntro, calmOutro) < SHORT_MIX && !fits -> SHORT_MIX
    else -> MEDIUM_MIX
}

/**
 * The mixes of [length] beats that start with a phrase of both songs, from the one that starts with the outro to the one that
 * ends with the song. A long outro is made for mixing, so nobody has to hear all of it.
 */
private fun plans(out: BeatGrid, next: BeatGrid, stretch: Double, length: Double, nextBeats: Double): Sequence<MixPlan> {
    val beat = out.beatMs
    // An opening with next to nothing in it is left out as far as the bass would come long after the mix.
    val cuePhrases = floor(min(next.bareBeats.toDouble(), min(next.bassInBeats - length / nextBeats, MAX_CUE / nextBeats)).coerceAtLeast(0.0) / PHRASE)
    val cue = cuePhrases * PHRASE * nextBeats
    val cueMs = next.introMs + cuePhrases * PHRASE * next.beatMs
    // A song that starts in the middle of a phrase joins that much later, so the phrases still line up.
    val late = max(0.0, -cueMs / stretch) / beat
    // From here on, places are beats before the end of the outgoing song. At its end, a mix may be a bar shorter or some longer.
    var last = out.outroPhraseBeats
    while (last - late < length - 4) last += PHRASE
    // No more is left out than the outro has beats with a bass. An outro without any is a quiet ending and plays to its end, while
    // one that loses its bass on the way is mixed where it still has it.
    val spare = (out.outroBeats - max(length, out.bassOutBeats.toDouble())).coerceAtMost(min(MAX_SKIPPED, MAX_SKIPPED_SHARE * (out.outroMs - out.introMs) / beat))
    val first = last + PHRASE * floor((spare + length - last).coerceAtLeast(0.0) / PHRASE).toInt()
    return (first downTo last step PHRASE).asSequence().map { anchor ->
        val whole = if (anchor == last) anchor.toDouble() else late + length
        val anchorMs = out.outroMs - anchor * beat
        // A bass that enters before the incoming song is heard well waits for the swap like one that was there from the start.
        val entry = (next.bassInBeats * nextBeats - cue).takeIf { it - late >= (whole - late) / 4 }
        val swap = if (entry != null) min(entry, whole) else swapBeats(exit = anchor - out.bassOutBeats, late, whole)
        MixPlan(anchorMs + late * beat, anchorMs + swap * beat, anchorMs + whole * beat, anchorMs, cueMs, stretch, beat, bassEnters = entry != null)
    }.filter { it.joinMs >= out.introMs }
}

/** After how many beats of a mix from [join] to [end] the bass changes hands: on a phrase in the middle, or earlier where the outgoing song's bass ends. */
private fun swapBeats(exit: Int, join: Double, end: Double): Double {
    val unit = if (end - join >= MEDIUM_MIX - 4) PHRASE else 4
    return min(round((join + end) / 2 / unit) * unit, exit.toDouble()).coerceIn(join, end)
}

internal const val PHRASE = 16
private const val SHORT_MIX = 16
private const val MEDIUM_MIX = 32
private const val LONG_MIX = 64
private const val MAX_MIX_MS = 32_000.0
/** How many beats of an outro and of an empty opening a mix leaves out at most, counted at the tempo of the outgoing song. */
private const val MAX_SKIPPED = 64.0
private const val MAX_SKIPPED_SHARE = 0.08
private const val MAX_CUE = 32.0

/** The largest difference in tempo that is matched; each song then plays 4 % faster or slower, two thirds of a semitone. */
internal const val MAX_STRETCH = 1.08

/** Where the bass of a song ends: kick drums and bass lines lie below, voices above. */
internal const val MIX_BASS_HZ = 180.0
internal const val MIX_BASS_Q = 0.7
