package me.d3sox.nevumi.playback

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.app.playRequested
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.next_track
import me.d3sox.nevumi.resources.pause
import me.d3sox.nevumi.resources.play
import me.d3sox.nevumi.resources.previous_track
import me.d3sox.nevumi.resources.tray_quit
import me.d3sox.nevumi.resources.tray_show
import me.d3sox.nevumi.system.DesktopSystem
import org.jetbrains.compose.resources.getString
import java.awt.EventQueue
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.RenderingHints
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BaseMultiResolutionImage
import java.awt.image.BufferedImage

/** An icon in the system tray that controls playback, shows the window and quits. */
interface DesktopTrayIcon : AutoCloseable {
    /** Whether the desktop shows the icon, so it can bring a hidden window back. */
    val registered: Boolean
}

fun desktopTrayIcon(controller: MusicController, icon: BufferedImage?, show: () -> Unit, quit: () -> Unit): DesktopTrayIcon =
    if (DesktopSystem.current == DesktopSystem.LINUX) LinuxTrayIcon(controller, icon, show, quit)
    else AwtTrayIcon(controller, requireNotNull(icon) { "The icon is missing" }, show, quit)

/** What a tray menu shows. Previous restarts the first song, as in the app. */
internal data class TrayMenuState(val playing: Boolean, val hasTrack: Boolean, val canGoPrevious: Boolean, val canGoNext: Boolean) {
    constructor(state: AppState) : this(state.playback.playRequested, state.playback.trackId != null, state.queue.currentIndex >= 0,
        state.queue.currentIndex >= 0 && (state.queue.currentIndex < state.queue.entries.lastIndex || state.queue.repeatMode == RepeatMode.ALL))
}

internal fun trayToolTip(state: AppState): String {
    val track = state.tracks.find { it.id == state.playback.trackId } ?: return ""
    return listOf(track.metadata.title, track.metadata.artist).filter { it.isNotBlank() }.joinToString(" – ")
}

internal fun scaledIcon(image: BufferedImage, size: Int) = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB).also { scaled ->
    scaled.createGraphics().apply {
        setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        drawImage(image, 0, 0, size, size, null)
        dispose()
    }
}

/** Windows and macOS. AWT has no Wayland tray, so Linux registers its icon over D-Bus. */
private class AwtTrayIcon(controller: MusicController, icon: BufferedImage, show: () -> Unit, quit: () -> Unit) : DesktopTrayIcon {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val labels = runBlocking { listOf(Res.string.play, Res.string.pause, Res.string.previous_track, Res.string.next_track,
        Res.string.tray_show, Res.string.tray_quit).associateWith { getString(it) } }
    private fun item(label: org.jetbrains.compose.resources.StringResource, action: () -> Unit) =
        MenuItem(labels.getValue(label)).apply { addActionListener { action() } }
    private val toggle = item(Res.string.play, controller::togglePlayback)
    private val previous = item(Res.string.previous_track) { controller.skip(-1) }
    private val next = item(Res.string.next_track) { controller.skip(1) }
    // AWT picks the size that fits the screen's scaling, and shrinks a single large icon coarsely.
    private val icons = SystemTray.getSystemTray().trayIconSize.width.let { size ->
        BaseMultiResolutionImage(scaledIcon(icon, size), scaledIcon(icon, size * 3 / 2), scaledIcon(icon, size * 2))
    }
    private val tray = TrayIcon(icons, "Nevumi", PopupMenu().apply {
        add(toggle); add(previous); add(next); addSeparator(); add(item(Res.string.tray_show, show)); add(item(Res.string.tray_quit, quit))
    }).apply {
        isImageAutoSize = true
        // macOS opens the menu on a left click.
        if (DesktopSystem.current == DesktopSystem.WINDOWS) addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(event: MouseEvent) { if (event.button == MouseEvent.BUTTON1) show() }
        })
    }
    override var registered = false
        private set

    init {
        try { EventQueue.invokeAndWait { SystemTray.getSystemTray().add(tray) } }
        catch (interrupted: InterruptedException) {
            // The icon is still added later, so it also has to be removed later.
            close()
            throw interrupted
        }
        registered = true
        scope.launch {
            controller.state.map(::TrayMenuState).distinctUntilChanged().collect { menu -> EventQueue.invokeLater {
                toggle.label = labels.getValue(if (menu.playing) Res.string.pause else Res.string.play)
                toggle.isEnabled = menu.hasTrack
                previous.isEnabled = menu.canGoPrevious
                next.isEnabled = menu.canGoNext
            } }
        }
        scope.launch {
            // Windows cuts tooltips after 127 characters.
            controller.state.map(::trayToolTip).distinctUntilChanged().collect { text ->
                EventQueue.invokeLater { tray.toolTip = text.ifEmpty { "Nevumi" }.take(127) }
            }
        }
    }

    override fun close() {
        registered = false
        scope.cancel()
        EventQueue.invokeLater { SystemTray.getSystemTray().remove(tray) }
    }
}
