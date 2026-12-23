package me.d3sox.nevumi.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset

/** Where the recap is: the open page, up to the [last] one, and how long it has been playing, in seconds. */
@Stable
internal class RecapPlayback(val last: Int, index: Int = 0, paused: Boolean = false) {
    var index by mutableIntStateOf(index.coerceIn(0, last))
        private set
    var time by mutableFloatStateOf(0f)
    var paused by mutableStateOf(paused)
    /** The page being covered by the new one, frozen at the time it was left. */
    var left: Pair<Int, Float>? = null
        private set
    /** Where the new page opens from; null for the middle. */
    var origin: Offset? = null
        private set

    /** The page behind the controls, which the new one reaches only as it opens. */
    val front by derivedStateOf { left?.takeIf { time < OPENING / 2 }?.first ?: this.index }

    fun open(page: Int, from: Offset? = null) {
        left = index to time
        origin = from
        index = page
        time = 0f
        paused = false
    }

    /** Turns the page [forward] or back. */
    fun turn(forward: Boolean, from: Offset? = null) {
        if (forward && index < last) open(index + 1, from)
        // Going back within a page's first moments opens the one before; later it starts the page again.
        else if (!forward) open(if (time < 1.5f || time >= RECAP_SETTLED) (index - 1).coerceAtLeast(0) else index, from)
    }

    companion object {
        /** Keeps the page with its time, without which a paused one would come back empty; a restored recap may have fewer pages. */
        fun saver(last: Int) = listSaver<RecapPlayback, Any>({ listOf(it.index, it.paused, it.time) },
            { saved -> RecapPlayback(last, saved[0] as Int, saved[1] as Boolean).apply { time = saved[2] as Float } })
    }
}

/** How long a page takes to cover the one before, in seconds. */
internal const val OPENING = .7f
