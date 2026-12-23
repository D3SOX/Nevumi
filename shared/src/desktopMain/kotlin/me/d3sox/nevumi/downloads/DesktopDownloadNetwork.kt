package me.d3sox.nevumi.downloads

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import me.d3sox.nevumi.system.DesktopSystem
import me.d3sox.nevumi.system.SystemNative
import me.d3sox.nevumi.system.systemService
import me.d3sox.nevumi.system.systemValue

/** Tells downloads whether this device is online and whether its connection is metered. */
interface DesktopDownloadNetwork : AutoCloseable {
    val state: StateFlow<DownloadNetwork>
}

fun desktopDownloadNetwork(): DesktopDownloadNetwork =
    if (DesktopSystem.current == DesktopSystem.LINUX) LinuxDownloadNetwork() else systemService { PolledDownloadNetwork() }

/** Windows and macOS: asks the system every few seconds, which costs a local call. */
private class PolledDownloadNetwork : DesktopDownloadNetwork {
    private val mutableState = MutableStateFlow(current())
    override val state = mutableState.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        scope.launch {
            while (true) {
                delay(3_000)
                // The last answer stands while the system gives none, such as right after waking up.
                systemValue(::current)?.let { mutableState.value = it }
            }
        }
    }

    private fun current(): DownloadNetwork {
        val flags = SystemNative.network()
        return DownloadNetwork(connected = flags and SystemNative.CONNECTED != 0, metered = flags and SystemNative.METERED != 0)
    }

    override fun close() = scope.cancel()
}
