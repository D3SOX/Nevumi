package me.d3sox.nevumi.ui

import androidx.compose.material3.Text
import androidx.compose.material3.Icon
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

/** A menu item with only a label and an icon. */
@Composable
internal fun AppMenuItem(label: String, icon: AppIcon, enabled: Boolean = true, onClick: () -> Unit) =
    AppMenuItem({ Text(label) }, onClick, leadingIcon = { Icon(icon.vector, null) }, enabled = enabled)

/** A menu item of a choice. The [selected] one has a check mark, and screen readers announce it as selected. */
@Composable
internal fun ChoiceMenuItem(label: String, selected: Boolean, icon: AppIcon? = null, onClick: () -> Unit) =
    AppMenuItem({ Text(label) }, onClick, Modifier.semantics { this.selected = selected }, leadingIcon = icon?.let { { Icon(it.vector, null) } },
        trailingIcon = if (selected) ({ Icon(AppIcon.CHECK.vector, null) }) else null)

@Composable
internal fun AppMenuItem(text: @Composable () -> Unit, onClick: () -> Unit, modifier: Modifier = Modifier,
    leadingIcon: (@Composable () -> Unit)? = null, trailingIcon: (@Composable () -> Unit)? = null, enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null, onLongClickLabel: String? = null) {
    val shaped = modifier.padding(horizontal = 4.dp).clip(RoundedCornerShape(12.dp))
    if (onLongClick == null) {
        DropdownMenuItem(text, onClick, shaped, leadingIcon = leadingIcon, trailingIcon = trailingIcon, enabled = enabled)
        return
    }
    // Material's menu item only handles taps, so this mirrors its layout with a long-press action.
    val colors = MenuDefaults.itemColors()
    Row(shaped.combinedClickable(enabled = enabled, role = Role.Button, onLongClickLabel = onLongClickLabel, onLongClick = onLongClick, onClick = onClick)
        .fillMaxWidth().sizeIn(minWidth = 112.dp, maxWidth = 280.dp, minHeight = 48.dp).padding(MenuDefaults.DropdownMenuItemContentPadding),
        verticalAlignment = Alignment.CenterVertically) {
        ProvideTextStyle(MaterialTheme.typography.labelLarge) {
            leadingIcon?.let { icon ->
                CompositionLocalProvider(LocalContentColor provides if (enabled) colors.leadingIconColor else colors.disabledLeadingIconColor) {
                    Box(Modifier.defaultMinSize(minWidth = 24.dp)) { icon() }
                }
            }
            CompositionLocalProvider(LocalContentColor provides if (enabled) colors.textColor else colors.disabledTextColor) {
                Box(Modifier.weight(1f).padding(start = if (leadingIcon != null) 12.dp else 0.dp, end = if (trailingIcon != null) 12.dp else 0.dp)) { text() }
            }
            trailingIcon?.let { icon ->
                CompositionLocalProvider(LocalContentColor provides if (enabled) colors.trailingIconColor else colors.disabledTrailingIconColor) {
                    Box(Modifier.defaultMinSize(minWidth = 24.dp)) { icon() }
                }
            }
        }
    }
}
