package me.d3sox.nevumi.desktop

import me.d3sox.nevumi.playback.MprisApplication
import me.d3sox.nevumi.system.DesktopSystem
import me.d3sox.nevumi.system.allowRunningPlayerToFront
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBus
import org.freedesktop.dbus.interfaces.Properties
import java.io.File
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel

/** Asks a running Nevumi to show its window instead of starting a second one; false when there is none to ask. */
internal fun raiseRunningPlayer(directory: File): Boolean =
    if (DesktopSystem.current == DesktopSystem.LINUX) raiseOverMpris() else raiseOverSocket(directory)

private fun raiseOverMpris(): Boolean = try {
    DBusConnectionBuilder.forSessionBus().withShared(false).build().use { connection ->
        val name = "org.mpris.MediaPlayer2.nevumi"
        val path = "/org/mpris/MediaPlayer2"
        val bus = connection.getRemoteObject("org.freedesktop.DBus", "/org/freedesktop/DBus", DBus::class.java)
        // An instance with its own data directory holds another library, so it is not the one to show.
        bus.NameHasOwner(name) &&
            File("/proc/${bus.GetConnectionUnixProcessID(name).toLong()}/cmdline").readText().split('\u0000').none { it.startsWith("--data-dir=") } &&
            connection.getRemoteObject(name, path, Properties::class.java).Get<Boolean>("org.mpris.MediaPlayer2", "CanRaise") &&
            run { connection.getRemoteObject(name, path, MprisApplication::class.java).Raise(); true }
    }
} catch (_: Exception) { false }

private fun socketFile(directory: File) = File(directory, "nevumi.sock")

private fun raiseOverSocket(directory: File): Boolean = try {
    if (!socketFile(directory).exists()) false
    else {
        // The player raises its window when the connection closes, so it already has the right to.
        SocketChannel.open(UnixDomainSocketAddress.of(socketFile(directory).path)).use { allowRunningPlayerToFront() }
        true
    }
} catch (_: IOException) { false }

/** Windows and macOS: calls [raise] whenever another launch connects. Linux launches use MPRIS instead. */
internal class RaiseRequests(directory: File, raise: () -> Unit) : AutoCloseable {
    private val file = socketFile(directory)
    private val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)

    init {
        // The caller holds the library's lock, so a leftover socket belongs to a run that crashed.
        file.delete()
        server.bind(UnixDomainSocketAddress.of(file.path))
        Thread({
            try { while (true) { server.accept().use { it.read(ByteBuffer.allocate(1)) }; raise() } } catch (_: IOException) { /* Closed on quit. */ }
        }, "Nevumi raise requests").apply { isDaemon = true; start() }
    }

    override fun close() { server.close(); file.delete() }
}
