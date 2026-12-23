package me.d3sox.nevumi.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import me.d3sox.nevumi.library.LibrarySort
import me.d3sox.nevumi.library.LibraryTab
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.playlists.PlaylistSort
import me.d3sox.nevumi.queue.QueueAction
import me.d3sox.nevumi.settings.ColorMode
import me.d3sox.nevumi.settings.PlaylistPickerSort
import me.d3sox.nevumi.settings.ThemeMode
import me.d3sox.nevumi.settings.TrackAction
import me.d3sox.nevumi.soundcloud.ScGateBrowser
import me.d3sox.nevumi.soundcloud.ScGateFormat
import me.d3sox.nevumi.soundcloud.SoundCloudDestination
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.settings_add_folder
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

internal val LocalSettingsCards = staticCompositionLocalOf { false }
private val LocalSettingsGroup = staticCompositionLocalOf { false }
private val LocalSettingsTint = staticCompositionLocalOf<SettingsTint?> { null }

/** The colors of an overview section's icons. Settings pages show plain icons, so color only tells the overview's sections apart. */
internal enum class SettingsTint(val container: Color, val content: Color) {
    VIOLET(Color(0xFFD5CCFA), Color(0xFF55468C)),
    BLUE(Color(0xFFBCE0FC), Color(0xFF2D638B)),
    PEACH(Color(0xFFFFD1BF), Color(0xFF945138)),
    NEUTRAL(Color(0xFFE2E2E9), Color(0xFF44474F)),
}

/** The setting a search result opened. Its row scrolls into view, flashes and then calls [done]. */
internal class SettingHighlight(val target: SettingDef, val done: () -> Unit)
internal val LocalSettingHighlight = compositionLocalOf<SettingHighlight?> { null }

/** Tags each row built from a [SettingDef], so tests can check that every row on a Settings page is searchable. */
internal val SettingDefKey = SemanticsPropertyKey<SettingDef>("SettingDef")
internal var SemanticsPropertyReceiver.settingDef by SettingDefKey
internal const val SETTING_ROW_TAG = "setting-row"

/** A titled group of rows. [tint] colors the row icons, which only the Settings overview does. */
@Composable
internal fun SettingsSection(title: String?, tint: SettingsTint? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = if (title != null) 8.dp else 0.dp)) {
        if (title != null) Text(title, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp).semantics { heading() },
            style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        CompositionLocalProvider(LocalSettingsTint provides tint) { SettingsGroup(content) }
    }
}

@Composable
internal fun SettingsGroup(content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surface) {
        CompositionLocalProvider(LocalSettingsGroup provides true) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp), content = content)
        }
    }
}

/** Explains the rows above it. Notes on all Settings pages share this style. */
@Composable
internal fun SettingsNote(text: String, modifier: Modifier = Modifier, error: Boolean = false) {
    Text(text, modifier.fillMaxWidth().padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SettingsCard(icon: AppIcon, onClick: (() -> Unit)? = null, modifier: Modifier = Modifier, enabled: Boolean = true,
    def: SettingDef? = null, iconTint: Color? = null, settingRow: Boolean = false, selected: Boolean = false,
    leadingIcon: (@Composable () -> Unit)? = null, content: @Composable RowScope.() -> Unit) {
    val shape = RoundedCornerShape(if (LocalSettingsGroup.current) 4.dp else 24.dp)
    // A search result's row scrolls into view once its page has slid in, then flashes twice.
    val highlight = LocalSettingHighlight.current?.takeIf { def != null && it.target == def }
    val requester = remember { BringIntoViewRequester() }
    val flash = remember { Animatable(0f) }
    if (highlight != null) LaunchedEffect(highlight) {
        delay(300)
        requester.bringIntoView()
        repeat(2) { flash.animateTo(1f, tween(250)); flash.animateTo(0f, tween(450)) }
        highlight.done()
    }
    val base = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer
    val color = if (flash.value == 0f) base else MaterialTheme.colorScheme.primary.copy(alpha = .24f * flash.value).compositeOver(base)
    val tagged = modifier.bringIntoViewRequester(requester).then(if (settingRow || def != null) Modifier.testTag(SETTING_ROW_TAG) else Modifier)
        .then(if (def != null) Modifier.semantics { settingDef = def } else Modifier)
    val row: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth().padding(16.dp).heightIn(min = 48.dp).then(if (enabled) Modifier else Modifier.alpha(.38f)),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            if (leadingIcon != null) leadingIcon() else SettingsIcon(icon, iconTint)
            content()
        }
    }
    if (onClick != null) Surface(onClick, tagged, enabled = enabled, shape = shape, color = color, content = row)
    else Surface(tagged, shape = shape, color = color, content = row)
}

@Composable
internal fun SettingsIcon(icon: AppIcon, tint: Color? = null) {
    val section = LocalSettingsTint.current
    if (section != null) Surface(Modifier.size(48.dp), shape = CircleShape, color = section.container, contentColor = section.content) {
        Box(contentAlignment = Alignment.Center) { Icon(icon.vector, null, Modifier.size(24.dp)) }
    } else Icon(icon.vector, null, Modifier.size(24.dp), tint = tint ?: MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun SettingsToggle(def: SettingDef, description: String, selected: Boolean, enabled: Boolean = true, change: (Boolean) -> Unit) =
    SettingsToggle(stringResource(def.title), def.icon, description, selected, enabled, def, change)

@Composable
internal fun SettingsToggle(label: String, icon: AppIcon, description: String, selected: Boolean, enabled: Boolean = true,
    def: SettingDef? = null, change: (Boolean) -> Unit) {
    SettingsCard(icon, onClick = { change(!selected) }, enabled = enabled, def = def, settingRow = true) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(selected, change, enabled = enabled, modifier = Modifier.semantics { contentDescription = label })
    }
}

@Composable
internal fun SettingsLink(def: SettingDef, description: String, enabled: Boolean = true, click: () -> Unit) =
    SettingsLink(stringResource(def.title), def.icon, description, enabled, def, click = click)

@Composable
internal fun SettingsLink(title: String, icon: AppIcon, description: String, enabled: Boolean = true, def: SettingDef? = null,
    selected: Boolean = false, click: () -> Unit) {
    SettingsCard(icon, onClick = click, enabled = enabled, def = def, settingRow = true, selected = selected) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(AppIcon.FORWARD.vector, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** A row that changes data instead of a setting, such as clearing favorites. [destructive] marks it in the error color. */
@Composable
internal fun SettingsAction(def: SettingDef, description: String, enabled: Boolean = true, destructive: Boolean = false, click: () -> Unit) {
    val color = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    SettingsCard(def.icon, onClick = click, enabled = enabled, def = def, iconTint = if (destructive) color else null, settingRow = true) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(def.title), style = MaterialTheme.typography.bodyLarge, color = color)
            Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun SettingsSlider(def: SettingDef, selected: Float, range: ClosedFloatingPointRange<Float>, steps: Int = 0, enabled: Boolean = true,
    description: String? = null, input: SliderInput = SliderInput.Plain, format: @Composable (Float) -> String, change: (Float) -> Unit) =
    SettingsSlider(stringResource(def.title), def.icon, selected, range, steps, enabled, description, input, def, format, change)

@Composable
internal fun SettingsSlider(label: String, icon: AppIcon, selected: Float, range: ClosedFloatingPointRange<Float>,
    steps: Int = 0, enabled: Boolean = true, description: String? = null, input: SliderInput = SliderInput.Plain, def: SettingDef? = null,
    format: @Composable (Float) -> String, change: (Float) -> Unit) {
    var value by remember(selected) { mutableFloatStateOf(selected) }
    SettingsCard(icon, enabled = enabled, def = def, settingRow = true) {
        PreciseSlider(label, format(value), value, range, steps, Modifier.weight(1f), enabled = enabled, description = description, input = input,
            change = { value = it }, finish = { change(value) })
    }
}

/** Two-line rows on Settings pages show the value under the label, so neither wraps. [choiceIcon] overrides the icons of the choices. */
@Composable
internal fun <T> SettingChoice(def: SettingDef, selected: T, choices: List<Pair<T, String>>, enabled: Boolean = true,
    choiceIcon: ((T) -> AppIcon?)? = null, change: (T) -> Unit) =
    SettingChoice(stringResource(def.title), selected, choices, icon = def.icon, enabled = enabled, def = def, choiceIcon = choiceIcon, change = change)

@Composable
internal fun <T> SettingChoice(label: StringResource, selected: T, choices: List<Pair<T, String>>, card: Boolean = true, icon: AppIcon = AppIcon.SETTINGS,
    change: (T) -> Unit) = SettingChoice(stringResource(label), selected, choices, card, icon, change = change)

@Composable
internal fun <T> SettingChoice(label: String, selected: T, choices: List<Pair<T, String>>, card: Boolean = true, icon: AppIcon = AppIcon.SETTINGS,
    enabled: Boolean = true, def: SettingDef? = null, choiceIcon: ((T) -> AppIcon?)? = null, change: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    fun iconOf(value: T): AppIcon? = choiceIcon?.invoke(value) ?: defaultChoiceIcon(value)
    val distinctIcons = choices.map { iconOf(it.first) }.distinct().size > 1
    val selectedName = choices.first { it.first == selected }.second
    Box(Modifier.fillMaxWidth()) {
        if (card && LocalSettingsCards.current) SettingsCard(icon, onClick = { expanded = true }, modifier = Modifier.semantics { contentDescription = label },
            enabled = enabled, def = def, settingRow = true) {
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.bodyLarge)
                Text(selectedName, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(AppIcon.DOWN.vector, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        } else BoxWithConstraints {
            // A long value must leave its label room in a narrow dialog instead of wrapping it letter by letter.
            val valueWidth = minOf(240.dp, maxWidth * 0.6f)
            Row(Modifier.fillMaxWidth().clickable(enabled) { expanded = true }.semantics { contentDescription = label },
                verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                Row(Modifier.widthIn(max = valueWidth).padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    iconOf(selected)?.takeIf { distinctIcons }?.let { Icon(it.vector, null, Modifier.size(20.dp)); Spacer(Modifier.width(8.dp)) }
                    Text(selectedName, Modifier.weight(1f, fill = false))
                    Spacer(Modifier.width(4.dp))
                    Icon(AppIcon.DOWN.vector, null, Modifier.size(16.dp))
                }
            }
        }
        // Keep the popup outside the clickable card so choosing an option cannot reopen it.
        Box(Modifier.align(Alignment.CenterEnd)) {
            DropdownMenu(expanded, { expanded = false }) {
                choices.forEach { (value, name) ->
                    AppMenuItem(text = { Text(name) }, leadingIcon = iconOf(value)?.takeIf { distinctIcons }?.let { icon -> { Icon(icon.vector, null) } },
                        trailingIcon = if (value == selected) {{ Icon(AppIcon.CHECK.vector, null) }} else null,
                        onClick = { change(value); expanded = false })
                }
            }
        }
    }
}

private fun defaultChoiceIcon(value: Any?): AppIcon? = when (value) {
    is QueueAction -> value.icon()
    is PlaylistSort -> value.icon()
    is PlaylistPickerSort -> value.icon()
    is TrackAction -> value.icon()
    is LibrarySort -> value.icon()
    is LibraryTab -> value.icon()
    is ThemeMode -> when (value) { ThemeMode.SYSTEM -> AppIcon.SYSTEM_THEME; ThemeMode.LIGHT -> AppIcon.LIGHT_THEME; ThemeMode.DARK -> AppIcon.DARK_THEME }
    is ColorMode -> when (value) { ColorMode.SYSTEM -> AppIcon.SYSTEM_COLORS; ColorMode.ARTWORK -> AppIcon.ARTWORK_COLORS; ColorMode.CUSTOM -> AppIcon.THEME }
    is ScGateFormat -> AppIcon.MUSIC
    is ScGateBrowser -> when (value) { ScGateBrowser.HEADLESS -> AppIcon.CODE; ScGateBrowser.XVFB -> AppIcon.HIDDEN; ScGateBrowser.HEADED -> AppIcon.VISIBLE }
    is SoundCloudDestination -> when (value) {
        SoundCloudDestination.ASK -> AppIcon.CONFIRM
        SoundCloudDestination.SERVER -> AppIcon.SERVER
        SoundCloudDestination.DEVICE -> AppIcon.DEVICE
    }
    is SourceKind -> when (value) { SourceKind.LOCAL -> AppIcon.DEVICE; SourceKind.DOWNLOAD -> AppIcon.DOWNLOAD; SourceKind.SERVER -> AppIcon.CLOUD
        SourceKind.YOUTUBE -> AppIcon.YOUTUBE; SourceKind.SOUNDCLOUD -> AppIcon.CLOUD; SourceKind.RADIO -> AppIcon.RADIO; SourceKind.PODCAST -> AppIcon.PODCAST }
    is me.d3sox.nevumi.history.ListeningPeriod -> if (value.days == null) AppIcon.HISTORY else AppIcon.YEAR
    else -> null
}

/** A segmented choice for a few short options, shown in full under its label. */
@Composable
internal fun <T> SettingSegmented(def: SettingDef, selected: T, choices: List<Pair<T, String>>, change: (T) -> Unit) {
    val label = stringResource(def.title)
    SettingsCard(def.icon, def = def, settingRow = true) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().semantics { contentDescription = label }) {
                choices.forEachIndexed { index, (value, name) ->
                    SegmentedButton(value == selected, { change(value) }, SegmentedButtonDefaults.itemShape(index, choices.size),
                        icon = {}, label = { Text(name, maxLines = 1) })
                }
            }
        }
    }
}

@Composable
internal fun FolderRuleList(def: SettingDef, folders: List<String>, addDescription: String, removeDescription: StringResource, busy: Boolean,
    emptyMessage: String, add: () -> Unit, remove: (String) -> Unit) {
    SettingsSection(stringResource(def.title)) {
        if (folders.isEmpty()) SettingsCard(def.icon) {
            Text(emptyMessage, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        folders.forEach { folder ->
            SettingsCard(AppIcon.FOLDER) {
                Column(Modifier.weight(1f)) {
                    Text(folder.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\'), style = MaterialTheme.typography.bodyLarge)
                    Text(folder, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                AppIconButton(AppIcon.REMOVE, stringResource(removeDescription, folder), enabled = !busy) { remove(folder) }
            }
        }
        SettingsCard(AppIcon.PLUS, onClick = add, modifier = Modifier.semantics { contentDescription = addDescription }, enabled = !busy, def = def,
            iconTint = MaterialTheme.colorScheme.primary) {
            Text(stringResource(Res.string.settings_add_folder), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.primary)
        }
    }
}
