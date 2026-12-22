package me.d3sox.nevumi.ui

import androidx.compose.runtime.Composable
import me.d3sox.nevumi.app.MusicController

/** Whether Nevumi runs in a desktop window, whose closing and tray icon have settings. */
internal expect val desktopWindowSettings: Boolean
/** Whether shortcuts use the Command key, as on macOS, instead of Ctrl. */
internal expect val commandKeyShortcuts: Boolean

/** Whether playback can follow connected headphones and the media volume, which only Android reports. */
internal expect val deviceAudioSettings: Boolean

/** Takes music dropped onto [content]: folders join the library and songs play. */
@Composable
internal expect fun MusicDropTarget(controller: MusicController, content: @Composable () -> Unit)
