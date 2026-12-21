package me.d3sox.nevumi.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlin.math.round
import kotlin.math.roundToInt
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.cancel
import me.d3sox.nevumi.resources.library_decrease
import me.d3sox.nevumi.resources.library_increase
import me.d3sox.nevumi.resources.settings_exact_value
import me.d3sox.nevumi.resources.settings_exact_value_range
import me.d3sox.nevumi.resources.settings_set_exact_value
import me.d3sox.nevumi.resources.save
import org.jetbrains.compose.resources.stringResource

/** How a [PreciseSlider]'s value is typed in: a plain number in the slider's unit, a percentage of 0 to 1, or seconds as m:ss. */
internal enum class SliderInput { Plain, Percent, Time }

/**
 * A labeled slider whose step buttons sit in the header so the track keeps the full width. Tapping the value opens a dialog
 * to type an exact one. Sliders with many steps leave out the tick marks, which would merge into a dotted line.
 */
@Composable
internal fun PreciseSlider(label: String, valueText: String, value: Float, range: ClosedFloatingPointRange<Float>, steps: Int,
    modifier: Modifier = Modifier, enabled: Boolean = true, visibleLabel: String = label, description: String? = null,
    input: SliderInput = SliderInput.Plain, change: (Float) -> Unit, finish: () -> Unit) {
    val step = (range.endInclusive - range.start) / if (steps > 0) steps + 1 else 100
    fun snap(target: Float) = (range.start + round((target - range.start) / step) * step).coerceIn(range)
    fun adjust(direction: Int) {
        change(snap(value + direction * step))
        finish()
    }
    var typing by remember { mutableStateOf(false) }
    val setExact = stringResource(Res.string.settings_set_exact_value, label)
    Column(modifier.fillMaxWidth()) {
        // The value sits under the label so neither shares its width with the other, and the buttons stay put as the value changes.
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(visibleLabel, Modifier.fillMaxWidth())
                Text(valueText, Modifier.clip(RoundedCornerShape(8.dp))
                    .clickable(enabled, onClickLabel = setExact, role = Role.Button) { typing = true }
                    .padding(vertical = 2.dp), color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                description?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            AppIconButton(AppIcon.MINUS, stringResource(Res.string.library_decrease, label), enabled = enabled && value > range.start) { adjust(-1) }
            AppIconButton(AppIcon.PLUS, stringResource(Res.string.library_increase, label), enabled = enabled && value < range.endInclusive) { adjust(1) }
        }
        val slider = remember(steps, range) { SliderState(value, steps, range) }
        slider.value = value
        Slider(slider, change, Modifier.fillMaxWidth().semantics { contentDescription = label }, enabled = enabled,
            colors = appSliderColors(ticks = steps <= 10), onValueChangeFinished = finish)
    }
    if (typing) ExactValueDialog(label, value, range, input, dismiss = { typing = false }) { typed ->
        typing = false
        change(snap(typed))
        finish()
    }
}

private fun Float.inputText(input: SliderInput): String = when (input) {
    SliderInput.Plain -> if (this == roundToInt().toFloat()) roundToInt().toString() else ((this * 100).roundToInt() / 100.0).toString()
    SliderInput.Percent -> (this * 100).roundToInt().toString()
    SliderInput.Time -> roundToInt().let { "${it / 60}:${(it % 60).toString().padStart(2, '0')}" }
}

private fun String.inputValue(input: SliderInput): Float? {
    val text = trim().replace(',', '.').removeSuffix("%").removeSuffix("×").trim()
    if (input == SliderInput.Time && ':' in text) {
        val (minutes, seconds) = text.split(':', limit = 2)
        // Capped, so a huge minute count cannot wrap around into the slider's range; the range check then rejects it.
        val m = minutes.toIntOrNull()?.takeIf { it in 0..Int.MAX_VALUE / 60 - 1 } ?: return null
        val s = seconds.toIntOrNull()?.takeIf { it in 0..59 } ?: return null
        return (m * 60 + s).toFloat()
    }
    val number = text.toFloatOrNull() ?: return null
    return if (input == SliderInput.Percent) number / 100 else number
}

@Composable
private fun ExactValueDialog(label: String, value: Float, range: ClosedFloatingPointRange<Float>, input: SliderInput,
    dismiss: () -> Unit, confirm: (Float) -> Unit) {
    var text by remember { mutableStateOf(value.inputText(input)) }
    val parsed = text.inputValue(input)
    val valid = parsed != null && parsed in range
    val focus = remember { FocusRequester() }
    KeyboardAlertDialog(onDismissRequest = dismiss, title = { Text(stringResource(Res.string.settings_set_exact_value, label)) }, text = {
        LaunchedEffect(Unit) { focus.requestFocus() }
        OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().focusRequester(focus), singleLine = true, isError = text.isNotBlank() && !valid,
            label = { Text(stringResource(Res.string.settings_exact_value)) },
            supportingText = { Text(stringResource(Res.string.settings_exact_value_range, range.start.inputText(input), range.endInclusive.inputText(input))) },
            // Android's decimal keyboard has no minus sign, so ranges below zero and m:ss times take the full keyboard.
            keyboardOptions = KeyboardOptions(keyboardType = if (input == SliderInput.Time || range.start < 0) KeyboardType.Text else KeyboardType.Decimal,
                imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { if (valid) confirm(requireNotNull(parsed)) }))
    }, confirmButton = {
        TextButton(enabled = valid, onClick = { confirm(requireNotNull(parsed)) }) { Text(stringResource(Res.string.save)) }
    }, dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(Res.string.cancel)) } })
}
