package me.d3sox.nevumi.ui

import androidx.compose.runtime.Composable

/** Compose does not offer its content to screen readers on Linux. */
@Composable
internal actual fun rememberScreenReader(): Boolean = false
