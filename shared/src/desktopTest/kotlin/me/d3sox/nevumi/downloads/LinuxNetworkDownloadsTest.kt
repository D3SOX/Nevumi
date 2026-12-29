package me.d3sox.nevumi.downloads

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.annotations.DBusProperty
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@DBusInterfaceName("org.freedesktop.NetworkManager")
@DBusProperty(name = "State", type = UInt32::class, access = DBusProperty.Access.READ)
@DBusProperty(name = "Metered", type = UInt32::class, access = DBusProperty.Access.READ)
interface NetworkManagerFixture : DBusInterface

class NetworkManagerPropertiesFixture : NetworkManagerFixture, Properties {
    var metered = 1L
    override fun getObjectPath() = "/org/freedesktop/NetworkManager"
    override fun GetAll(interfaceName: String): Map<String, Variant<*>> = mapOf("State" to Variant(UInt32(50)), "Metered" to Variant(UInt32(metered)))
    @Suppress("UNCHECKED_CAST")
    override fun <A> Get(interfaceName: String, propertyName: String): A = GetAll(interfaceName).getValue(propertyName) as A
    override fun <A> Set(interfaceName: String, propertyName: String, value: A) = error("Read only")
}

class LinuxNetworkDownloadsTest {
    @Test
    fun theMonitorFollowsNetworkManagerAfterItRestarts(): Unit = runBlocking {
        val directory = Files.createTempDirectory("linux-network-restart")
        val address = "unix:path=${directory.resolve("bus")}"
        val daemon = ProcessBuilder("dbus-daemon", "--session", "--nofork", "--print-address=1", "--address=$address")
            .redirectError(directory.resolve("bus.log").toFile()).start()
        assertTrue(daemon.inputStream.bufferedReader().readLine().startsWith("unix:path="))
        fun networkManager(metered: Long) = DBusConnectionBuilder.forAddress(address).withShared(false).build().also { bus ->
            val properties = NetworkManagerPropertiesFixture().apply { this.metered = metered }
            bus.exportObject(properties.objectPath, properties)
            bus.requestBusName("org.freedesktop.NetworkManager")
        }
        val first = networkManager(metered = 1)
        var restarted: org.freedesktop.dbus.connections.impl.DBusConnection? = null
        var monitor: LinuxDownloadNetwork? = null
        try {
            monitor = LinuxDownloadNetwork(address)
            assertEquals(DownloadNetwork(connected = true, metered = true), monitor.state.value)
            first.close()
            // While NetworkManager is gone nothing is known about the network, so downloads are not held back.
            withTimeout(3_000) { monitor.state.first { !it.metered } }
            // The restarted service has a new unique name; the monitor reads it again and receives its changes.
            val second = networkManager(metered = 1).also { restarted = it }
            withTimeout(3_000) { monitor.state.first { it.metered } }
            second.sendMessage(Properties.PropertiesChanged("/org/freedesktop/NetworkManager", "org.freedesktop.NetworkManager",
                mapOf("Metered" to Variant(UInt32(4))), emptyList()))
            withTimeout(3_000) { monitor.state.first { !it.metered } }
        } finally {
            monitor?.close(); restarted?.close(); first.close()
            daemon.destroy(); daemon.waitFor(5, TimeUnit.SECONDS); daemon.destroyForcibly()
            directory.toFile().deleteRecursively()
        }
    }
}
