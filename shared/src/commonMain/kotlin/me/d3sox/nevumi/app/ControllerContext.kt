package me.d3sox.nevumi.app

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.StringResource

/** What every domain controller shares: the coroutine scope, the app state, the operation lock and the action helpers. */
internal class ControllerContext {
    val supervisor = SupervisorJob()
    val scope = CoroutineScope(supervisor + Dispatchers.Default)
    /** Serializes the actions that read and change the queue, the library and the player together. */
    val operations = Mutex()
    val mutableState = MutableStateFlow(AppState())
    val mutableSeeks = MutableSharedFlow<PlaybackSeek>()
    val mutableNotices = MutableSharedFlow<ActionNotice>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val state = mutableState.asStateFlow()
    val seeks = mutableSeeks.asSharedFlow()
    val notices = mutableNotices.asSharedFlow()
    /** Counts requests to play something, when they are made, so a slow request can tell that a later one replaced it. */
    @kotlin.concurrent.Volatile var playRequests = 0L

    /** Numbers a play choice when it is made, for a play that starts only after its songs load; any later choice wins over it. */
    fun reservePlayRequest(): Long = ++playRequests

    /** Inline like [MutableStateFlow.update], so a state change may read suspending sources. */
    inline fun update(change: (AppState) -> AppState) = mutableState.update(change)

    /** Reads the songs into the app state right away, because the queue looks them up there and the library's own update follows a moment later. */
    suspend fun reloadTracks(library: MusicLibrary) = operations.withLock {
        val tracks = library.tracks()
        update { it.copy(tracks = tracks) }
    }

    /** Runs [block] on the scope, serialized with the other operations unless told otherwise, and reports a failure as the app error. */
    fun action(serialized: Boolean = true, block: suspend () -> Unit): Job = scope.launch { attempt(serialized, block) }

    /** Like [action], and tells whoever waits for it whether [block] succeeded. The app error can come from something else. */
    fun checkedAction(serialized: Boolean = true, block: suspend () -> Unit): Deferred<Boolean> = scope.async { attempt(serialized, block) }

    private suspend fun attempt(serialized: Boolean, block: suspend () -> Unit): Boolean =
        try { if (serialized) operations.withLock { block() } else block(); true }
        catch (error: Exception) {
            rethrowCancellation(error)
            mutableState.update { it.copy(error = error.message ?: "Operation failed", loading = it.serverRefresh?.running == true) }
            false
        }

    /** Shows [message] as a notice; with [undo] it offers a reversal that in turn offers [redo], alternating until one is used. */
    fun confirm(message: StringResource, destination: ActionDestination? = null, serializedUndo: Boolean = true,
        undo: (suspend () -> Unit)? = null, redo: (suspend () -> Unit)? = null, isRedo: Boolean = false,
        redoCreatesNotice: Boolean = false, arguments: List<Any> = emptyList()) {
        // Claimed before the change runs, so a second tap during an unserialized undo cannot start it again.
        // A successful change keeps the claim held for good.
        val used = Mutex()
        val reverse: (() -> Job)? = undo?.let { change -> { action(serialized = serializedUndo) {
            if (used.tryLock()) {
                try { change() } catch (error: Exception) { used.unlock(); throw error }
                if (!(isRedo && redoCreatesNotice)) confirm(if (isRedo) Res.string.notice_redone else Res.string.notice_undone, destination,
                    serializedUndo, undo = redo, redo = undo, isRedo = !isRedo, redoCreatesNotice = redoCreatesNotice)
            }
        } } }
        mutableNotices.tryEmit(ActionNotice(message, destination, reverse, isRedo, arguments))
    }

    fun dismissError(error: String) { mutableState.update { if (it.error == error) it.copy(error = null) else it } }
}

/** Runs [block] and returns null when it fails; canceling the caller still cancels it. */
internal inline fun <T> orNull(block: () -> T): T? = try { block() } catch (error: Exception) { rethrowCancellation(error); null }

/** Rethrows [error] when it cancels the caller; a timeout inside the work is an ordinary failure, not a cancellation. */
internal fun rethrowCancellation(error: Exception) {
    if (error is CancellationException && error !is TimeoutCancellationException) throw error
}
