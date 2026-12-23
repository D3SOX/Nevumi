package me.d3sox.nevumi

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeout
import me.d3sox.nevumi.playback.PlaybackStatus
import kotlin.math.abs

/** Returns the status once both paused songs hold their position. A busy emulator stops the decoders after reporting the pause. */
internal suspend fun StateFlow<PlaybackStatus>.awaitPausedCrossfade(): PlaybackStatus = try {
    withTimeout(5_000) {
        var paused = value
        while (true) {
            delay(200)
            val later = value
            if (abs(later.positionMs - paused.positionMs) <= 75 &&
                abs(requireNotNull(later.fadingOut).positionMs - requireNotNull(paused.fadingOut).positionMs) <= 75) break
            paused = later
        }
        value
    }
} catch (failure: TimeoutCancellationException) {
    throw AssertionError("Paused crossfade kept advancing: $value", failure)
}
