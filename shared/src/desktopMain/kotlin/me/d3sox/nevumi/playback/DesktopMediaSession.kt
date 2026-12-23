package me.d3sox.nevumi.playback

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.app.PlaybackSeek
import me.d3sox.nevumi.app.playRequested
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.system.DesktopSystem
import me.d3sox.nevumi.system.NativeMedia
import me.d3sox.nevumi.system.SystemNative
import me.d3sox.nevumi.system.systemService

/** Shows playback in the system's media controls and obeys them. [raise] and [quit] let a Linux desktop show the window and quit Nevumi. */
fun desktopMediaSession(controller: MusicController, raise: () -> Unit, quit: () -> Unit): AutoCloseable =
    if (DesktopSystem.current == DesktopSystem.LINUX) LinuxMediaSession(controller, raise = raise, quit = quit)
    else systemService { NativeMediaSession(controller) }

/** The library can hold many thousands of songs, so the current one is looked up again only when either changes. */
internal class CurrentTrack {
    private var tracks: List<Track>? = null
    private var id: String? = null
    private var track: Track? = null

    fun of(state: AppState): Track? {
        if (state.tracks !== tracks || state.playback.trackId != id) {
            tracks = state.tracks
            id = state.playback.trackId
            track = state.tracks.find { it.id == state.playback.trackId }
        }
        return track
    }
}

/** Windows' System Media Transport Controls or macOS's Now Playing. */
private class NativeMediaSession(private val controller: MusicController) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val currentTrack = CurrentTrack()

    init {
        SystemNative.openMediaControls(::command)
        scope.launch {
            // Playback status arrives many times per second. The system counts the position on by itself between updates.
            controller.state.map { state -> listOf(currentTrack.of(state), state.artwork[state.playback.trackId], state.playback.entryId,
                state.playback.playbackId, state.playback.playRequested, state.playback.ended, state.playback.error, state.playback.durationMs,
                state.playback.speed, state.queue.currentIndex, state.queue.entries.size, state.queue.repeatMode,
                state.playback.positionMs / POSITION_INTERVAL_MS)
            }.distinctUntilChanged().collect { loggingFailures("Media controls update") { publish() } }
        }
        scope.launch { controller.seeks.collect { seek -> loggingFailures("Media controls seek update") { publish(seek) } } }
    }

    private fun publish(seek: PlaybackSeek? = null) {
        val state = controller.state.value
        val playback = state.playback
        val track = state.tracks.find { it.id == playback.trackId }
        val queue = state.queue
        SystemNative.updateMediaControls(track?.let {
            NativeMedia(it.metadata.title, it.metadata.artist, it.metadata.album, state.artwork[it.id], playback.durationMs,
                // Another song may have started since the seek.
                seek?.takeIf { it.entryId == playback.entryId }?.positionMs ?: playback.positionMs, playback.speed, when {
                    playback.ended || playback.error != null -> SystemNative.STOPPED
                    playback.playRequested -> SystemNative.PLAYING
                    else -> SystemNative.PAUSED
                },
                // Previous restarts the first song after three seconds, so it always has an effect while a song is current.
                canGoPrevious = queue.currentIndex >= 0,
                canGoNext = queue.currentIndex >= 0 && (queue.currentIndex < queue.entries.lastIndex || queue.repeatMode == RepeatMode.ALL))
        })
    }

    private fun command(command: Int, positionMs: Long) = when (command) {
        SystemNative.PLAY -> controller.play()
        SystemNative.PAUSE -> controller.pause()
        SystemNative.TOGGLE -> controller.togglePlayback()
        SystemNative.STOP -> controller.stop()
        SystemNative.PREVIOUS -> if (controller.state.value.queue.currentIndex >= 0) controller.skip(-1) else Unit
        SystemNative.NEXT -> controller.skip(1)
        SystemNative.SEEK -> controller.state.value.playback.entryId?.let { controller.seekCurrentEntry(it, positionMs.coerceAtLeast(0)) } ?: Unit
        else -> Unit
    }

    override fun close() { scope.cancel(); SystemNative.closeMediaControls() }

    private companion object { const val POSITION_INTERVAL_MS = 5_000L }
}
