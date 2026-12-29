package me.d3sox.nevumi.testing

import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals

/** A private D-Bus server with its socket in [directory], so tests never reach the services of the desktop they run on. */
internal class TestBus(directory: Path) : AutoCloseable {
    val address = "unix:path=${directory.resolve("bus")}"
    private val daemon = ProcessBuilder("dbus-daemon", "--session", "--nofork", "--print-address=1", "--address=$address")
        .redirectError(directory.resolve("bus.log").toFile()).start()

    init { check(daemon.inputStream.bufferedReader().readLine().startsWith("unix:path=")) }

    fun call(service: String, path: String, method: String, vararg arguments: String): String {
        val process = ProcessBuilder(listOf("gdbus", "call", "--address", address, "--timeout", "5", "--dest", service,
            "--object-path", path, "--method", method) + arguments).redirectErrorStream(true).start()
        // A long reply fills the pipe, so it is read before waiting.
        val result = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), result)
        return result
    }

    override fun close() { daemon.destroy(); daemon.waitFor(5, TimeUnit.SECONDS); daemon.destroyForcibly() }
}
