package me.d3sox.nevumi.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChangedIgnoreConsumed

/**
 * Keeps a drag with the detector that follows this modifier until the finger lifts. Detectors leave events without movement
 * unconsumed, which arrive when the finger rests or a layout change repeats its position. A scrollable around the detector
 * then takes over the drag and jumps by the whole distance the finger has moved.
 */
internal fun Modifier.holdDrag(): Modifier = pointerInput(Unit) {
    awaitEachGesture {
        var held = false
        do {
            val event = awaitPointerEvent()
            if (held) event.changes.forEach { it.consume() }
            else held = event.changes.any { it.isConsumed && it.positionChangedIgnoreConsumed() }
        } while (event.changes.any { it.pressed })
    }
}
