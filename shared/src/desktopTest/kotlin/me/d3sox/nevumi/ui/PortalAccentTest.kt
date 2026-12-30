package me.d3sox.nevumi.ui

import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.annotations.Position
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.types.Variant
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TestAccent(@Position(0) val red: Double, @Position(1) val green: Double, @Position(2) val blue: Double) : Struct()

class PortalAccentTest {
    @Test fun theAccentFollowsTheDesktopWithoutAskingAgain() = runBlocking {
        val directory = Files.createTempDirectory("nevumi-accent")
        val daemon = ProcessBuilder("dbus-daemon", "--session", "--nofork", "--print-address=1", "--address=unix:path=${directory.resolve("bus")}")
            .redirectError(directory.resolve("bus.log").toFile()).start()
        val address = daemon.inputStream.bufferedReader().readLine()
        try {
            DBusConnectionBuilder.forAddress(address).withShared(false).build().use { desktop ->
                val path = "/org/freedesktop/portal/desktop"
                desktop.exportObject(path, object : PortalSettings {
                    override fun getObjectPath() = path
                    override fun ReadOne(namespace: String, key: String) = Variant(TestAccent(1.0, 0.0, 0.0), "(ddd)")
                })
                desktop.requestBusName("org.freedesktop.portal.Desktop")
                fun change(key: String, value: Variant<*>) =
                    desktop.sendMessage(PortalSettings.SettingChanged(path, "org.freedesktop.appearance", key, value))
                val accents = Channel<Color?>(Channel.UNLIMITED)
                val following = launch(Dispatchers.IO) { portalAccents(address).collect(accents::send) }
                assertEquals(Color.Red, withTimeout(5_000) { accents.receive() })
                change("color-scheme", Variant(org.freedesktop.dbus.types.UInt32(1)))
                change("accent-color", Variant(TestAccent(0.0, 0.0, 1.0), "(ddd)"))
                assertEquals(Color.Blue, withTimeout(5_000) { accents.receive() })
                // The portal reports a desktop without an accent as a colour outside the valid range.
                change("accent-color", Variant(TestAccent(-1.0, -1.0, -1.0), "(ddd)"))
                assertNull(withTimeout(5_000) { accents.receive() })
                following.cancel()
            }
            daemon.destroy(); daemon.waitFor(5, TimeUnit.SECONDS)
            assertNull(withTimeout(10_000) { portalAccents(address).first() }, "Without a bus there is no accent")
        } finally {
            daemon.destroy(); daemon.waitFor(5, TimeUnit.SECONDS); daemon.destroyForcibly()
            directory.toFile().deleteRecursively()
        }
    }
}
