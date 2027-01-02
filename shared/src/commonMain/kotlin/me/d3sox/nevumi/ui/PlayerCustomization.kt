package me.d3sox.nevumi.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.resources.*
import me.d3sox.nevumi.settings.DEFAULT_PLAYER_BUTTONS
import me.d3sox.nevumi.settings.MAX_PLAYER_BUTTONS
import me.d3sox.nevumi.settings.MusicSettings
import me.d3sox.nevumi.settings.PlayerButton
import me.d3sox.nevumi.settings.PlayerLayout
import me.d3sox.nevumi.visualizer.MilkDropSettings
import org.jetbrains.compose.resources.stringResource
import sh.calvin.reorderable.ReorderableColumn
import kotlin.math.roundToInt

private val PlayerLayout.label get() = when (this) {
    PlayerLayout.STANDARD -> Res.string.player_layout_standard
    PlayerLayout.CENTERED -> Res.string.player_layout_centered
    PlayerLayout.TITLE_ON_TOP -> Res.string.player_layout_title_on_top
    PlayerLayout.FULL_COVER -> Res.string.player_layout_full_cover
    PlayerLayout.DISC -> Res.string.player_layout_disc
    PlayerLayout.LYRICS -> Res.string.player_layout_lyrics
}

private val PlayerLayout.description get() = when (this) {
    PlayerLayout.STANDARD -> Res.string.player_layout_standard_description
    PlayerLayout.CENTERED -> Res.string.player_layout_centered_description
    PlayerLayout.TITLE_ON_TOP -> Res.string.player_layout_title_on_top_description
    PlayerLayout.FULL_COVER -> Res.string.player_layout_full_cover_description
    PlayerLayout.DISC -> Res.string.player_layout_disc_description
    PlayerLayout.LYRICS -> Res.string.player_layout_lyrics_description
}

/** Chooses how Now Playing looks. Changes apply at once, so wide windows show them in the player beside this page. */
@Composable
internal fun PlayerCustomization(settings: MusicSettings, controller: MusicController, back: () -> Unit) {
    // The latest buttons while they are being saved, so that a dropped row stays in its new place. A failed save returns to the saved buttons.
    var pending by remember { mutableStateOf<List<PlayerButton>?>(null) }
    var latestSave by remember { mutableStateOf<Job?>(null) }
    val saved by rememberUpdatedState(settings.playerButtons)
    val scope = rememberCoroutineScope()
    fun saveButtons(next: List<PlayerButton>, change: (MusicSettings) -> MusicSettings) {
        pending = next
        val saving = controller.updatePreferences(change)
        latestSave = saving
        scope.launch {
            saving.join()
            withTimeoutOrNull(1_000) { snapshotFlow { saved }.first { it == next } }
            if (latestSave === saving) pending = null
        }
    }
    SettingsCategory(SettingsPage.CUSTOMIZE_PLAYER, back, actions = {
        ActionButton(stringResource(Res.string.reset), AppIcon.RESET, style = ActionStyle.OUTLINED) {
            saveButtons(DEFAULT_PLAYER_BUTTONS) {
                val defaults = MusicSettings()
                it.copy(playerLayout = defaults.playerLayout, playerButtons = defaults.playerButtons, showAudioInfo = defaults.showAudioInfo,
                    bounceCover = defaults.bounceCover, milkDrop = it.milkDrop.copy(background = defaults.milkDrop.background,
                        backgroundDim = defaults.milkDrop.backgroundDim, backgroundBlur = defaults.milkDrop.backgroundBlur))
            }
        }
    }) {
        PlayerLayoutChoice(settings.playerLayout) { layout -> controller.updatePreferences { it.copy(playerLayout = layout) } }
        SettingsNote(stringResource(settings.playerLayout.description))
        // Each change edits the saved buttons rather than replacing them, so quick changes in a row cannot undo each other.
        PlayerButtonsEditor(pending ?: settings.playerButtons) { edit ->
            saveButtons(edit(pending ?: saved)) { it.copy(playerButtons = edit(it.playerButtons)) }
        }
        SettingsNote(stringResource(Res.string.player_buttons_note, MAX_PLAYER_BUTTONS))
        SettingsSection(stringResource(Res.string.settings_section_details)) {
            SettingsToggle(SettingDefs.showAudioInfo, stringResource(Res.string.settings_show_audio_info_description), settings.showAudioInfo) { enabled ->
                controller.updatePreferences { it.copy(showAudioInfo = enabled) }
            }
            SettingsToggle(SettingDefs.bounceCover, stringResource(Res.string.settings_bounce_cover_description), settings.bounceCover) { enabled ->
                controller.updatePreferences { it.copy(bounceCover = enabled) }
            }
            if (milkDropBackgroundSupported) VisualizerBackgroundSettings(settings.milkDrop, controller)
        }
    }
}

/** Also in the quick playback settings, so that the background can change without leaving the player. */
@Composable
internal fun VisualizerBackgroundSettings(settings: MilkDropSettings, controller: MusicController) {
    fun update(change: (MilkDropSettings) -> MilkDropSettings) = controller.updatePreferences { it.copy(milkDrop = change(it.milkDrop)) }
    SettingsToggle(SettingDefs.visualizerBackground, stringResource(Res.string.player_visualizer_background_text), settings.background) { enabled ->
        update { it.copy(background = enabled) }
    }
    if (settings.background) {
        SettingsSlider(SettingDefs.dimBackground, settings.backgroundDim, 0f..1f, 19, input = SliderInput.Percent,
            format = { "${(it * 100).roundToInt()}%" }) { dim -> update { it.copy(backgroundDim = dim) } }
        SettingsSlider(SettingDefs.blurBackground, settings.backgroundBlur, 0f..1f, 19, input = SliderInput.Percent,
            format = { "${(it * 100).roundToInt()}%" }) { blur -> update { it.copy(backgroundBlur = blur) } }
    }
}

@Composable
private fun PlayerLayoutChoice(selected: PlayerLayout, choose: (PlayerLayout) -> Unit) = BoxWithConstraints {
    val columns = if (maxWidth >= 600.dp) PlayerLayout.entries.size else PlayerLayout.entries.size / 2
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PlayerLayout.entries.chunked(columns).forEach { row ->
            Row(Modifier.height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { layout ->
                    val current = layout == selected
                    Surface(Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(20.dp)).selectable(current, role = Role.RadioButton) { choose(layout) },
                        shape = RoundedCornerShape(20.dp),
                        color = if (current) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                        border = if (current) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null) {
                        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            LayoutPreview(layout, Modifier.widthIn(max = 104.dp).fillMaxWidth().aspectRatio(.6f))
                            Text(stringResource(layout.label), style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

/** A small drawing of the player in this [layout], on a canvas 60 units wide and 100 high. */
@Composable
private fun LayoutPreview(layout: PlayerLayout, modifier: Modifier) {
    val cover = MaterialTheme.colorScheme.primary
    val text = MaterialTheme.colorScheme.onSurface
    val faint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .4f)
    val background = MaterialTheme.colorScheme.surface
    Canvas(modifier.clip(RoundedCornerShape(12.dp))) {
        drawRect(background)
        val unit = size.width / 60
        fun bar(x: Float, y: Float, width: Float, color: Color, height: Float = 3f) =
            drawRoundRect(color, Offset(x * unit, y * unit), Size(width * unit, height * unit), CornerRadius(height * unit / 2))
        fun title(y: Float, x: Float = 8f) { bar(x, y, 26f, text); bar(x, y + 5, 17f, faint, 2f) }
        fun centeredTitle(y: Float) { bar(17f, y, 26f, text); bar(21.5f, y + 5, 17f, faint, 2f) }
        fun square(x: Float, y: Float, side: Float, corner: Float) =
            drawRoundRect(cover, Offset(x * unit, y * unit), Size(side * unit, side * unit), CornerRadius(corner * unit))
        when (layout) {
            PlayerLayout.STANDARD -> { square(8f, 9f, 44f, 5f); title(58f) }
            PlayerLayout.CENTERED -> { square(8f, 9f, 44f, 5f); centeredTitle(58f) }
            PlayerLayout.TITLE_ON_TOP -> { title(9f); square(8f, 21f, 44f, 5f) }
            PlayerLayout.FULL_COVER -> {
                drawRect(Brush.verticalGradient(.5f to cover, 1f to Color.Transparent, endY = 66 * unit), size = Size(size.width, 66 * unit))
                title(58f)
            }
            PlayerLayout.DISC -> {
                drawCircle(cover, 22 * unit, Offset(30 * unit, 31 * unit))
                drawCircle(background, 3 * unit, Offset(30 * unit, 31 * unit))
                centeredTitle(58f)
            }
            PlayerLayout.LYRICS -> {
                square(8f, 9f, 11f, 2f)
                title(10.5f, 23f)
                listOf(30f to text, 38f to faint, 24f to faint, 34f to faint).forEachIndexed { index, (width, color) -> bar(8f, 29f + index * 9, width, color, 4f) }
            }
        }
        previewControls(text, faint, cover)
    }
}

private fun DrawScope.previewControls(text: Color, faint: Color, accent: Color) {
    val unit = size.width / 60
    fun line(y: Float, from: Float, to: Float, color: Color) =
        drawRoundRect(color, Offset(from * unit, y * unit), Size((to - from) * unit, 2 * unit), CornerRadius(unit))
    line(70f, 8f, 52f, faint)
    line(70f, 8f, 26f, accent)
    listOf(11f, 20f, 40f, 49f).forEach { drawCircle(text, 1.8f * unit, Offset(it * unit, 82 * unit)) }
    drawCircle(accent, 5 * unit, Offset(30 * unit, 82 * unit))
    repeat(MAX_PLAYER_BUTTONS) { drawCircle(faint, 1.4f * unit, Offset((10 + it * 8) * unit, 93 * unit)) }
}

@Composable
private fun PlayerButtonsEditor(buttons: List<PlayerButton>, change: ((List<PlayerButton>) -> List<PlayerButton>) -> Unit) {
    fun move(from: Int, to: Int): Boolean {
        if (to !in buttons.indices) return false
        val button = buttons[from]
        change { current -> if (button in current) (current - button).toMutableList().apply { add(to.coerceAtMost(size), button) } else current }
        return true
    }
    val moveUp = stringResource(Res.string.move_up)
    val moveDown = stringResource(Res.string.move_down)
    SettingsSection(stringResource(Res.string.player_buttons)) {
        if (buttons.isNotEmpty()) ReorderableColumn(buttons, onSettle = { from, to -> move(from, to) }, Modifier.testTag("player-buttons"),
            verticalArrangement = Arrangement.spacedBy(2.dp)) { index, button, _ ->
            key(button) {
                ReorderableItem {
                    val name = stringResource(button.label())
                    val remove = stringResource(Res.string.player_remove_button, name)
                    val reorder = stringResource(Res.string.player_reorder, name)
                    SettingsCard(button.icon()) {
                        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                        Row {
                            AppIconButton(AppIcon.MINUS, remove) { change { it - button } }
                            Box(Modifier.size(48.dp).holdDrag().draggableHandle().semantics {
                                contentDescription = reorder
                                customActions = listOf(CustomAccessibilityAction(moveUp) { move(index, index - 1) },
                                    CustomAccessibilityAction(moveDown) { move(index, index + 1) })
                            }, contentAlignment = Alignment.Center) { Icon(AppIcon.DRAG.vector, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                        }
                    }
                }
            }
        }
        AddPlayerButton(PlayerButton.entries - buttons.toSet(), full = buttons.size >= MAX_PLAYER_BUTTONS) { added -> change { it + added } }
    }
}

@Composable
private fun AddPlayerButton(available: List<PlayerButton>, full: Boolean, add: (PlayerButton) -> Unit) {
    var choosing by remember { mutableStateOf(false) }
    Box {
        SettingsCard(AppIcon.PLUS, onClick = { choosing = true }, enabled = !full, iconTint = MaterialTheme.colorScheme.primary) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(Res.string.player_add_button), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary)
                if (full) Text(stringResource(Res.string.player_add_button_full), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        DropdownMenu(choosing, { choosing = false }) {
            available.forEach { button -> AppMenuItem(stringResource(button.label()), button.icon()) { choosing = false; add(button) } }
        }
    }
}
