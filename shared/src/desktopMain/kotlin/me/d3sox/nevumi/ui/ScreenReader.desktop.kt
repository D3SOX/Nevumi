package me.d3sox.nevumi.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import me.d3sox.nevumi.system.DesktopSystem
import me.d3sox.nevumi.system.SystemNative
import me.d3sox.nevumi.system.systemValue

/** Compose offers its content to screen readers on macOS, but not on Linux, and on Windows only through an optional Java component. */
@Composable
internal actual fun rememberScreenReader(): Boolean =
    remember { DesktopSystem.current == DesktopSystem.MACOS && systemValue { SystemNative.screenReader() } == true }
