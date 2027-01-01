package me.d3sox.nevumi.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MAX_SLEEP_TIMER_MINUTES
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.stringResource
import kotlin.time.Clock

@Composable
internal fun SleepTimerDialog(state: AppState, controller: MusicController, close: () -> Unit) {
    AlertDialog(onDismissRequest = close, modifier = Modifier.padding(horizontal = 16.dp).widthIn(max = 560.dp).fillMaxWidth(),
        properties = DialogProperties(usePlatformDefaultWidth = false), title = { Text(stringResource(Res.string.player_sleep_timer)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    state.sleepTimerEndsAt != null -> Text(stringResource(Res.string.player_playback_stops_in, playbackTime(sleepTimeLeft(state.sleepTimerEndsAt))))
                    state.sleepAfterSong -> Text(stringResource(Res.string.player_playback_stops_after_song))
                }
                SleepTimerControls(state, controller)
            }
        },
        confirmButton = { TextButton(onClick = close) { Text(stringResource(Res.string.done)) } })
}

/** The milliseconds until [deadline], updated every second. */
@Composable
internal fun sleepTimeLeft(deadline: Long): Long {
    fun left() = (deadline - Clock.System.now().toEpochMilliseconds()).coerceAtLeast(0)
    var remaining by remember(deadline) { mutableLongStateOf(left()) }
    LaunchedEffect(deadline) {
        while (true) {
            remaining = left()
            delay(1_000)
        }
    }
    return remaining
}

/** Starts a timer, or changes the running one. [chosen] is called once one was started or canceled. */
@Composable
internal fun SleepTimerControls(state: AppState, controller: MusicController, chosen: () -> Unit = {}) {
    var customMinutes by remember { mutableStateOf<String?>(null) }
    fun start(minutes: Int?) { controller.setSleepTimer(minutes); chosen() }
    // Fixed rows of equal buttons fit a phone without wrapping.
    @Composable
    fun RowScope.Choice(label: String, enabled: Boolean = true, click: () -> Unit) =
        OutlinedButton(click, Modifier.weight(1f), enabled, contentPadding = PaddingValues(horizontal = 4.dp)) { Text(label, maxLines = 1) }
    @Composable
    fun RowScope.Minutes(minutes: Int) = Choice(stringResource(Res.string.player_minutes_short, minutes)) { start(minutes) }
    Column {
        if (state.sleepTimerEndsAt != null || state.sleepAfterSong) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.sleepTimerEndsAt != null) Choice(stringResource(Res.string.player_add_minutes, 5)) { controller.extendSleepTimer(5) }
            Choice(stringResource(Res.string.player_cancel_timer)) { start(null) }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { listOf(15, 30, 60).forEach { Minutes(it) } }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Minutes(90)
                // A live station never ends, so it has no end to wait for.
                Choice(stringResource(Res.string.player_end_of_song), state.queue.currentIndex >= 0 && state.playback.durationMs > 0) {
                    controller.setSleepAfterSong(); chosen()
                }
                Choice(stringResource(Res.string.player_custom_sleep_timer)) { customMinutes = "" }
            }
        }
    }
    customMinutes?.let { text ->
        val minutes = text.toIntOrNull()?.takeIf { it in 1..MAX_SLEEP_TIMER_MINUTES }
        fun close() { customMinutes = null }
        KeyboardAlertDialog(onDismissRequest = ::close, title = { Text(stringResource(Res.string.player_sleep_timer)) }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(Res.string.player_sleep_timer_fade))
                OutlinedTextField(text, { customMinutes = it }, label = { Text(stringResource(Res.string.player_sleep_timer_minutes)) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), isError = text.isNotEmpty() && minutes == null,
                    supportingText = { Text(stringResource(Res.string.player_sleep_timer_range, MAX_SLEEP_TIMER_MINUTES)) }, modifier = Modifier.fillMaxWidth())
            }
        }, confirmButton = { TextButton(enabled = minutes != null, onClick = { close(); start(minutes) }) {
            Text(stringResource(Res.string.player_start_timer))
        } }, dismissButton = { TextButton(onClick = ::close) { Text(stringResource(Res.string.cancel)) } })
    }
}
