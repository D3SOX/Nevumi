package me.d3sox.nevumi.playback

import me.d3sox.nevumi.testing.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.library.TrackMetadata
import me.d3sox.nevumi.library.TrackSource
import me.d3sox.nevumi.queue.PlaybackQueue
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import java.awt.image.BufferedImage
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LinuxTrayIconTest {
    private class Watcher : StatusNotifierWatcher {
        val services = CopyOnWriteArrayList<String>()
        override fun getObjectPath() = "/StatusNotifierWatcher"
        override fun RegisterStatusNotifierItem(service: String) { services += service }
        fun connect(bus: TestBus): DBusConnection = DBusConnectionBuilder.forAddress(bus.address).withShared(false).build().also {
            it.exportObject(objectPath, this); it.requestBusName("org.kde.StatusNotifierWatcher")
        }
    }

    @Test fun trayMenuControlsPlaybackShowsTheWindowAndQuits() = withLibrary {
        val bus = TestBus(directory).closing()
        val track = library.importTrack(TrackMetadata("Tray song", artist = "Tray artist", durationMs = 3_000), TrackSource("local", SourceKind.LOCAL,
            testAssets.resolve("fixture.flac").toString()))
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null")).closing()
        val watcher = Watcher()
        var watcherConnection = watcher.connect(bus)
        val shown = AtomicInteger()
        val quit = AtomicInteger()
        var tray: LinuxTrayIcon? = null
        val service = "org.kde.StatusNotifierItem-${ProcessHandle.current().pid()}-1"
        fun call(path: String, method: String, vararg arguments: String) = bus.call(service, path, method, *arguments)
        fun layout() = call("/MenuBar", "com.canonical.dbusmenu.GetLayout", "0", "int32 -1", "@as []")
        fun click(id: Int) = call("/MenuBar", "com.canonical.dbusmenu.Event", "$id", "clicked", "<0>", "0")
        try {
            controller.awaitStartup()
            tray = LinuxTrayIcon(controller, BufferedImage(512, 512, BufferedImage.TYPE_INT_ARGB), { shown.incrementAndGet() },
                { quit.incrementAndGet() }, bus.address)
            assertEquals(listOf(service), watcher.services)
            assertTrue(tray.registered)
            // Tray hosts check the reply types: a revision, then the root item with its properties and its children as variants.
            assertTrue(Regex("""^\(uint32 \d+, \(0, \{'children-display': <'submenu'>}, \[<\(1, \{""").containsMatchIn(layout()), layout())
            val properties = call("/StatusNotifierItem", "org.freedesktop.DBus.Properties.GetAll", "org.kde.StatusNotifierItem")
            assertTrue(properties.contains("'Menu': <objectpath '/MenuBar'>"), properties)
            assertTrue(properties.contains("'IconPixmap': <[(22, 22, "), properties)
            assertTrue(properties.contains("'ItemIsMenu': <false>"), properties)
            assertTrue(layout().contains("'label': <'Play'>, 'icon-name': <'media-playback-start'>, 'enabled': <false>"), layout())
            listOf("Previous track", "Next track", "Show Nevumi", "Quit").forEach { assertTrue(layout().contains("'label': <'$it'>"), layout()) }

            controller.playTrack(track.id, listOf(track.id)).join()
            withTimeout(3_000) { controller.state.first { it.playback.playing } }
            withTimeout(3_000) { while (!layout().contains("'label': <'Pause'>")) delay(20) }
            // Previous restarts the only song, as it does through MPRIS.
            assertTrue(layout().contains("'label': <'Previous track'>, 'icon-name': <'media-skip-backward'>, 'enabled': <true>"), layout())
            assertTrue(call("/StatusNotifierItem", "org.freedesktop.DBus.Properties.Get", "org.kde.StatusNotifierItem", "ToolTip")
                .contains("'Nevumi', 'Tray song – Tray artist'"))
            click(2)
            withTimeout(3_000) { controller.state.first { !it.playback.playing } }

            call("/StatusNotifierItem", "org.kde.StatusNotifierItem.Activate", "0", "0")
            click(6)
            assertEquals(2, shown.get())
            click(7)
            assertEquals(1, quit.get())

            // Plasma's panel can restart; the new tray host learns about the icon again.
            watcherConnection.close()
            withTimeout(3_000) { while (tray.registered) delay(20) }
            watcherConnection = watcher.connect(bus)
            withTimeout(3_000) { while (watcher.services.size < 2 || !tray.registered) delay(20) }
        } finally {
            tray?.close(); watcherConnection.close()
        }
    }

    @Test fun theIconAppearsWhenTheTrayHostStartsAfterNevumi() = withLibrary {
        val bus = TestBus(directory).closing()
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null")).closing()
        val watcher = Watcher()
        var tray: LinuxTrayIcon? = null
        var watcherConnection: DBusConnection? = null
        try {
            tray = LinuxTrayIcon(controller, null, {}, {}, bus.address)
            assertEquals(false, tray.registered)
            watcherConnection = watcher.connect(bus)
            withTimeout(3_000) { while (watcher.services.isEmpty() || !tray.registered) delay(20) }
            watcherConnection.close()
            withTimeout(3_000) { while (tray.registered) delay(20) }
            assertEquals(listOf("org.kde.StatusNotifierItem-${ProcessHandle.current().pid()}-1"), watcher.services)
        } finally {
            tray?.close(); watcherConnection?.close()
        }
    }
}
