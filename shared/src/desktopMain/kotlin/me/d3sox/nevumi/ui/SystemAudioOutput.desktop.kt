package me.d3sox.nevumi.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import me.d3sox.nevumi.system.DesktopSystem

private val audioSettings = when (DesktopSystem.current) {
    DesktopSystem.LINUX -> listOf(listOf("kcmshell6", "kcm_pulseaudio"), listOf("pavucontrol"))
    DesktopSystem.WINDOWS -> listOf(listOf("explorer.exe", "ms-settings:sound"))
    DesktopSystem.MACOS -> listOf(listOf("open", "x-apple.systempreferences:com.apple.Sound-Settings.extension"))
}

@Composable
internal actual fun rememberSystemAudioOutput(): () -> Boolean = remember { {
    audioSettings.any { command -> try { ProcessBuilder(command).start(); true } catch (_: java.io.IOException) { false } }
} }
