package me.d3sox.nevumi.ui

import androidx.compose.runtime.Composable

/** Whether a screen reader is on, whose user needs content to stay until they move on. */
@Composable
internal expect fun rememberScreenReader(): Boolean
