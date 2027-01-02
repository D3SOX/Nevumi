package me.d3sox.nevumi.playback

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sqrt

/**
 * How Automix gets from one song into the next. All places are positions in the outgoing song. The incoming one becomes audible at
 * [joinMs], takes over the bass at [bassSwapMs] and the melody at [melodySwapMs], and plays alone from [endMs] on. At [anchorMs] of
 * the outgoing song the incoming one is at [incomingAnchorMs], and [stretch] of its milliseconds pass for each one of the outgoing
 * song. Songs whose beats fall together are [matched]; the others only play together while one of them has no drums. With
 * [bassEnters] the incoming song has no bass of its own before the swap.
 */
internal data class MixPlan(val joinMs: Double, val bassSwapMs: Double, val melodySwapMs: Double, val endMs: Double,
    val anchorMs: Double, val incomingAnchorMs: Double, val stretch: Double, private val beatMs: Double, private val bassEnters: Boolean = false,
    val matched: Boolean = true) {
    /** Where the incoming song belongs while the outgoing one is at [positionMs]. */
    fun incomingAt(positionMs: Double) = incomingAnchorMs + (positionMs - anchorMs) * stretch

    /** How fast the outgoing song plays during the mix. The two songs meet halfway, so neither is far from its own pitch. */
    val outgoingTempo get() = 1 / sqrt(stretch)

    /**
     * Where in the incoming song its player starts. In a mix that is the very beginning, and what comes before the mix stays silent,
     * which gives it time to settle on the beat. Otherwise it is heard at once, with a beat for what leads into its first phrase.
     */
    val incomingFromMs: Double get() = if (matched) 0.0 else max(0.0, incomingAt(joinMs) - beatMs)

    /** Where the incoming song starts to play. */
    val startMs: Double get() = anchorMs - (incomingAnchorMs - incomingFromMs) / stretch

    /** From where on the outgoing song changes. */
    val changesFromMs: Double get() = min(joinMs, endMs - SWEEP * beatMs)

    /** The last moment the incoming song may become audible; it then has to blend in with whatever beat it has. */
    val latestOpeningMs: Double get() = (joinMs + endMs) / 2

    /** Where the incoming song becomes the one that plays. */
    val handOverMs: Double get() = (joinMs + endMs) / 2

    /** Where nothing is left of the outgoing song, not even its echo. */
    val silentMs: Double get() = endMs + TAIL * beatMs

    /**
     * What is heard of the two songs at [positionMs], when the incoming one could first be heard at [openedAtMs]. A DJ does not fade a
     * whole song, but hands over one part of it after the other on the beat. The hi-hats of the incoming song come first. Either its
     * bass and drums then play under the melody of the outgoing song, or its melody over the bass and drums of that one, until it has
     * taken over everything. Two basses or two melodies at once would sound muddy and overload the output.
     */
    fun levels(positionMs: Double, openedAtMs: Double? = joinMs): MixLevels {
        /** How much of a change that takes [beats] and is over at [at] has happened. */
        fun changed(at: Double, beats: Double) = ((positionMs - at) / (beats * beatMs) + 1).coerceIn(0.0, 1.0).let { it * it * (3 - 2 * it) }
        val rest = 1 - changed(endMs, CUT)
        val echo = changed(endMs - ECHO * beatMs, CUT) * rest
        val echoMs = if (echo > 0) ECHO_BEATS * beatMs else 0.0
        val sweep = changed(endMs, SWEEP)
        // Without anything that could play along, the incoming song comes in all at once.
        if (joinMs == endMs) return MixLevels(MixSound(rest * (1 - sweep), rest, rest, swept(sweep), echo, echoMs), MixSound.WHOLE)
        // Until the incoming song is heard, the other one plays on as before.
        if (openedAtMs == null) return MixLevels(MixSound.WHOLE, MixSound.SILENT)
        // A song that found the beat late takes over later as well.
        fun swap(at: Double, beats: Double = 1.0) = changed(max(at, openedAtMs + RISE * beatMs).coerceAtMost(endMs), beats)
        val risen = changed(openedAtMs + RISE * beatMs, RISE)
        val bass = swap(bassSwapMs)
        // A bass that stays until the end leaves a little earlier, which makes the other one stand out.
        val bassGone = if (matched) swap(min(bassSwapMs, endMs - BREAK * beatMs)) else sweep
        // Where no beat tells when it happens, a slow change sounds better.
        val melody = swap(melodySwapMs, if (matched) 1.0 else SWEEP)
        // The hi-hats change halfway at the latest. Not every intro has some, so those of the outgoing song do not leave entirely.
        val treble = swap(min(bassSwapMs, (joinMs + endMs) / 2))
        // Once both songs are heard well, they leave each other some room.
        val room = 1 - ROOM * max(bass, melody)
        val roomLeft = 1 - ROOM * rest
        // Drums and basses reach into the middle, so a song that has the bass keeps some of its middle behind the melody of the other one.
        val outgoing = MixSound(1 - bassGone, 1 - 0.1 * risen - (0.9 - BEHIND) * melody, 1 - 0.2 * risen - 0.2 * treble)
        val middle = risen * (melody + BEHIND * bass * (1 - melody))
        // There is no bass to hold back before it enters, and what else lies low, such as voices, would sound thin without it.
        val waiting = if (bassEnters && bass < 1) middle else 0.0
        return MixLevels(
            MixSound(outgoing.bass * room * rest, outgoing.middle * room * rest, outgoing.treble * room * rest, swept(sweep * bassGone), echo, echoMs),
            MixSound(max(waiting, bass) * roomLeft, middle * roomLeft, risen * (0.5 + 0.5 * treble) * roomLeft))
    }

    /** How high the filter that takes the bass away reaches. */
    private fun swept(share: Double) = MIX_BASS_HZ * (SWEPT_HZ / MIX_BASS_HZ).pow(share)

    private companion object {
        /** How many beats the incoming song takes to come up, the filter to sweep through the outgoing one, and that one to be cut. */
        const val RISE = 4.0
        const val SWEEP = 8.0
        const val CUT = 0.5
        /** How many beats before the end a bass that stayed until then leaves. */
        const val BREAK = 2.0
        /** How many of the last beats go into the echo, how many lie between its repeats, and how many it takes to die away. */
        const val ECHO = 1.0
        const val ECHO_BEATS = 0.75
        const val TAIL = 6.0
        const val SWEPT_HZ = 500.0
        /** How loud the middle of a song is behind the melody of the other one. */
        const val BEHIND = 0.4
        const val ROOM = 0.22
    }
}

/** What is heard of the two songs of a mix. */
internal data class MixLevels(val outgoing: MixSound, val incoming: MixSound)

/**
 * Plans how [outgoing] goes into [incoming], starting no earlier than [fromMs] of the outgoing song. If their beats cannot be matched
 * well, the outgoing song is cut off on a phrase instead. Returns null when it has no steady beat or no time is left. The sound of
 * the outgoing song ends at [soundEndMs], and that of the incoming one starts at [soundStartMs].
 */
internal fun planMix(outgoing: SongRhythm, incoming: SongRhythm, fromMs: Double = 0.0, soundEndMs: Double = Double.MAX_VALUE, soundStartMs: Double = 0.0): MixPlan? {
    val out = outgoing.beats ?: return null
    return planBlend(outgoing, incoming, fromMs, soundEndMs)
        ?: cuts(out, incoming.beats, soundEndMs, soundStartMs).firstOrNull { it.startMs >= fromMs && it.changesFromMs >= fromMs }
}

/** How much faster the incoming song has to play, and whether its key does not go with that of the outgoing one. */
private class Match(val stretch: Double, val clashes: Boolean)

/** Plans a mix in which phrases line up, or returns null when the beats of the two songs cannot be matched well. */
private fun planBlend(outgoing: SongRhythm, incoming: SongRhythm, fromMs: Double, soundEndMs: Double): MixPlan? {
    val out = outgoing.beats ?: return null
    val next = incoming.beats ?: return null
    val stretch = out.beatMs.tempoRatio(next.beatMs)
    if (abs(ln(stretch)) > ln(MAX_STRETCH)) return null
    // A beat of a song at half the tempo spans two of the other.
    val nextBeats = next.beatMs / stretch / out.beatMs
    val longest = min(MAX_MIX_MS, min(out.outroMs, next.outroMs / stretch) / 3) / out.beatMs
    val keys = outgoing.keyDistance(incoming, 12 * log2(stretch))
    val clashes = keys != null && keys > 2
    // Calm parts leave room for the other song.
    val wanted = if (!clashes && min(next.introBeats * nextBeats, out.outroBeats.toDouble()) >= LONG_MIX) LONG_MIX else MEDIUM_MIX
    // Best is a mix in which the bass of the incoming song enters just as the outgoing one is gone. Clashing melodies are not worth a long wait.
    val drop = (next.bassInBeats * nextBeats).takeIf { it >= wanted && it <= if (clashes) MEDIUM_MIX.toDouble() else longest }
    val lengths = listOfNotNull(drop, wanted.toDouble(), MEDIUM_MIX.toDouble(), SHORT_MIX.toDouble()).distinct()
    return lengths.filter { it <= longest }.firstNotNullOfOrNull { length ->
        blends(out, next, Match(stretch, clashes), length, soundEndMs).firstOrNull { it.startMs >= fromMs && it.endMs - it.joinMs <= MAX_MIX_MS * 1.3 }
    }
}

/**
 * The mixes of [length] beats that start with a phrase of both songs, from the one that starts with the outro to the one that
 * ends with the song. A long outro is made for mixing, so nobody has to hear all of it.
 */
private fun blends(out: BeatGrid, next: BeatGrid, match: Match, length: Double, soundEndMs: Double): Sequence<MixPlan> {
    val beat = out.beatMs
    val stretch = match.stretch
    val nextBeats = next.beatMs / stretch / beat
    // An opening with next to nothing in it is left out as far as the bass would come long after the mix.
    val cuePhrases = floor(min(next.bareBeats.toDouble(), min(next.bassInBeats - length / nextBeats, MAX_CUE / nextBeats)).coerceAtLeast(0.0) / PHRASE)
    val cue = cuePhrases * PHRASE * nextBeats
    val cueMs = next.introMs + cuePhrases * PHRASE * next.beatMs
    // A song that starts in the middle of a phrase joins that much later, so the phrases still line up.
    val late = max(0.0, -cueMs / stretch) / beat
    // From here on, places are beats before the end of the outgoing song. At its end, a mix may be a bar shorter or some longer.
    var last = out.outroPhraseBeats
    while (last - late < length - 4) last += PHRASE
    return phrases(out, last, length).mapNotNull { anchor ->
        // A file can end before the last bar does, and then the mix is over on the last beat before.
        val heard = anchor - ceil((out.outroMs - soundEndMs) / beat - 0.25).coerceAtLeast(0.0)
        val whole = if (anchor == last) heard else min(late + length, heard)
        if (whole - late < length / 2) return@mapNotNull null
        val anchorMs = out.outroMs - anchor * beat
        // A bass that enters before the incoming song is heard well waits for the swap like one that was there from the start.
        val entry = (next.bassInBeats * nextBeats - cue).takeIf { it - late >= (whole - late) / 4 }
        val swap = if (entry != null) min(entry, whole) else swapBeats(exit = anchor - out.bassOutBeats, late, whole)
        val calm = out.outroBeats >= anchor - late - 4
        val melody = when {
            // The melody of the outgoing song goes on over the bass of the other one.
            !calm && swap < whole - 4 -> whole
            swap - late < (whole - late) / 3 -> (late + whole) / 2
            // That of the incoming song builds up to its bass over the drums of the outgoing one, but not for long next to a bass in another key.
            match.clashes -> swap - min(PHRASE.toDouble(), (swap - late) / 2)
            calm -> late + (whole - late) / 4
            else -> (late + whole) / 2
        }
        fun at(beats: Double) = anchorMs + beats * beat
        // While next to nothing is heard of the incoming song, it cannot replace a melody.
        MixPlan(at(late), at(swap), at(max(melody, min(next.bareBeats * nextBeats - cue, whole))), at(whole), anchorMs, cueMs, stretch, beat, bassEnters = entry != null)
    }.filter { it.joinMs >= out.introMs }
}

/**
 * The places to get from one song to another with a different tempo, from the first phrase of the outro to the end of the song. An
 * intro without drums plays over the drums of the outgoing song, which then ends just before the other drums could set in. Any other
 * song starts where the outgoing one is cut off, with its first phrase that has something in it.
 */
private fun cuts(out: BeatGrid, next: BeatGrid?, soundEndMs: Double, soundStartMs: Double): Sequence<MixPlan> {
    val beat = out.beatMs
    // A song often ends with one last hit on the first beat after a phrase, where the other song comes in as well.
    val last = out.outroPhraseBeats.takeIf { it <= 4 } ?: 0
    val overlap = min(next?.drumlessBeats ?: 0, if (out.outroBeats >= MEDIUM_MIX) MEDIUM_MIX else PHRASE)
    fun cue(beats: Int) = if (next == null) soundStartMs else max(0.0, next.introMs + beats * next.beatMs)
    // A file can start so late in the intro that no time is left for one song to rise while the other one leaves.
    val overlapMs = min(cue(overlap), overlap * (next?.beatMs ?: 0.0)).takeIf { it >= 8 * beat } ?: 0.0
    val bare = if (next == null) 0 else min(next.bareBeats, floor(MAX_CUE * beat / next.beatMs / PHRASE).toInt() * PHRASE)
    val cueMs = cue(if (overlapMs > 0) overlap else max(overlap, bare))
    return phrases(out, last, 0.0).map { anchor ->
        val endMs = min(out.outroMs - anchor * beat, soundEndMs)
        val joinMs = endMs - overlapMs
        // Under an opening with next to nothing in it, the outgoing song goes on as it is.
        val melodySwapMs = if (overlap <= (next?.bareBeats ?: 0)) endMs else min(joinMs + 8 * beat, endMs)
        MixPlan(joinMs, endMs, melodySwapMs, endMs, endMs, cueMs, stretch = 1.0, beat, bassEnters = true, matched = false)
    }.filter { it.changesFromMs >= out.introMs }
}

/**
 * The phrases on which a transition of [length] beats may start, in beats before the end of the song, down to the [last] one. No more
 * is left out than the outro has beats with a bass. An outro without any is a quiet ending and plays to its end, while one that
 * loses its bass on the way is mixed where it still has it.
 */
private fun phrases(out: BeatGrid, last: Int, length: Double): Sequence<Int> {
    val spare = (out.outroBeats - max(length, out.bassOutBeats.toDouble())).coerceAtMost(min(MAX_SKIPPED, MAX_SKIPPED_SHARE * (out.outroMs - out.introMs) / out.beatMs))
    val first = last + PHRASE * floor((spare + length - last).coerceAtLeast(0.0) / PHRASE).toInt()
    return (first downTo last step PHRASE).asSequence()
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

/** Where the bass of a song ends, with kick drums and bass lines below and voices above, and where its treble with the hi-hats begins. */
internal const val MIX_BASS_HZ = 180.0
internal const val MIX_TREBLE_HZ = 2_500.0
internal const val MIX_SHELF_Q = 0.7
