package me.d3sox.nevumi.visualizer

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.sources_visualizer_unsupported_macos
import me.d3sox.nevumi.resources.sources_visualizer_unsupported_windows
import me.d3sox.nevumi.system.DesktopSystem
import me.d3sox.nevumi.system.SystemNative
import org.jetbrains.compose.resources.StringResource
import java.util.concurrent.atomic.AtomicBoolean

/** Feeds the sound Nevumi plays to the visualizer, and nothing from other apps or the microphone. */
internal interface DesktopVisualizerAudio : AutoCloseable {
    /** Why the visualizer does not follow the music, if it does not. */
    val notice: StateFlow<StringResource?>
}

internal fun desktopVisualizerAudio(): DesktopVisualizerAudio =
    if (DesktopSystem.current == DesktopSystem.LINUX) LinuxVisualizerAudio() else NativeVisualizerAudio()

private class NativeVisualizerAudio : DesktopVisualizerAudio {
    private val mutableNotice = MutableStateFlow<StringResource?>(null)
    override val notice = mutableNotice.asStateFlow()
    private val running = AtomicBoolean(true)

    init { Thread(::capture, "Nevumi visualizer audio").apply { isDaemon = true; start() } }

    private fun capture() {
        val handle = SystemNative.openOwnAudio()
        if (handle == 0L) {
            mutableNotice.value = if (DesktopSystem.current == DesktopSystem.WINDOWS) Res.string.sources_visualizer_unsupported_windows
                else Res.string.sources_visualizer_unsupported_macos
            return
        }
        try {
            val samples = FloatArray(4_096)
            while (running.get()) {
                val count = SystemNative.readOwnAudio(handle, samples)
                if (count > 0) VisualizerPcm.writeStereo(samples.copyOf(count))
            }
        } finally { SystemNative.closeOwnAudio(handle) }
    }

    override fun close() = running.set(false)
}
