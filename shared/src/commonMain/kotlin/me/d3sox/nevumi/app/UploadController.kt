package me.d3sox.nevumi.app

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.resources.*
import me.d3sox.nevumi.sftp.ServerFiles
import me.d3sox.nevumi.sftp.ServerUpload
import me.d3sox.nevumi.sftp.serverUploadPath
import kotlin.uuid.Uuid

/** Uploads local songs to the music server's files, one after another in the background. */
class UploadController internal constructor(private val context: ControllerContext, private val loader: AppStateLoader,
    private val library: MusicLibrary, private val fileEdits: FileEditController, private val serverFiles: ServerFiles?) {
    private val queue = Mutex()

    init {
        // A linked song goes on under the ID of the song it was linked into, like its unfinished upload in the store.
        context.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            library.linkedTracks.collect { mapping ->
                context.update { state -> state.copy(uploads = state.uploads.map { it.copy(trackId = mapping[it.trackId] ?: it.trackId) }) }
            }
        }
    }

    /** Where [track] goes unless the listener chooses another path: by artist and album into the upload folder. */
    suspend fun defaultPath(track: Track): String = serverUploadPath(context.state.value.preferences.uploadFolder,
        track.metadata.albumArtist.ifBlank { track.metadata.artist }, track.metadata.album, fileEdits.musicFileName(track.id))

    /** Uploads [tracks] to their [defaultPath], or a single one to [path]. The job ends once they are done. */
    fun upload(tracks: List<Track>, path: String? = null): Job {
        if (tracks.size == 1) context.confirm(Res.string.notice_uploading, ActionDestination.UPLOADS, arguments = listOf(tracks.single().metadata.title))
        else context.confirm(Res.string.notice_uploading_songs, ActionDestination.UPLOADS, arguments = listOf(tracks.size))
        val directory = context.state.value.sftp?.id.orEmpty()
        return start(tracks.map { ServerUpload(Uuid.random().toString(), it.id, it.metadata.title, directory, path) })
    }

    fun retry(uploads: List<ServerUpload>): Job = start(uploads.map { it.copy(failure = null) })

    /** Takes those of [uploads] that have not started yet out of the queue. */
    fun cancel(uploads: List<ServerUpload>) {
        val ids = uploads.mapTo(HashSet()) { it.id }
        context.update { state -> state.copy(uploads = state.uploads.filterNot { it.waiting && it.id in ids }) }
    }

    /** Forgets a failed [upload] with the copy of the song that was kept to retry it. */
    fun discard(upload: ServerUpload): Job = context.action(serialized = false) {
        val files = requireNotNull(serverFiles) { "Server uploads are unavailable" }
        val pending = files.pendingUploads().filter {
            it.trackId == upload.trackId && it.relativePath == upload.path && it.configurationId == upload.configurationId
        }
        // Removing the copy waits for a running upload, so the entry disappears first.
        context.update { state -> state.copy(uploads = state.uploads.filter { it.id != upload.id }, serverUploads = state.serverUploads - pending.toSet()) }
        try { pending.forEach { files.discardUpload(it.id) } }
        finally { context.operations.withLock { loader.refresh() } }
    }

    private fun start(added: List<ServerUpload>): Job {
        context.update { state ->
            // A second tap, or the dialog of a song that is already on its way, must not queue it twice.
            val active = state.uploads.filter { it.failure == null }.mapTo(HashSet()) { it.trackId }
            val queued = added.filter { it.trackId !in active }.groupBy { it.trackId }
            state.copy(uploads = state.uploads.filterNot { old ->
                old.failure != null && queued[old.trackId].orEmpty().any { it.path == null || old.path == null || it.path == old.path }
            } + queued.values.flatten())
        }
        return context.scope.launch { queue.withLock { uploadWaiting() } }
    }

    private suspend fun uploadWaiting() {
        val uploaded = mutableListOf<ServerUpload>()
        val failed = mutableListOf<ServerUpload>()
        while (true) {
            // Claimed in one step, so an upload cannot be canceled between being chosen and being started.
            val next = context.mutableState.updateAndGet { state ->
                val id = state.uploads.firstOrNull { it.waiting }?.id
                state.copy(uploads = state.uploads.map { if (it.id == id) it.copy(running = true) else it })
            }.uploads.firstOrNull { it.running } ?: break
            if (upload(next)) uploaded += next else failed += next
        }
        context.update { it.copy(finishedUploads = 0) }
        if (failed.isNotEmpty()) context.mutableNotices.tryEmit(
            if (uploaded.isEmpty() && failed.size == 1) ActionNotice(Res.string.notice_upload_failed, ActionDestination.UPLOADS,
                arguments = listOf(failed.single().title), duration = NoticeDuration.UNTIL_DISMISSED)
            else ActionNotice(Res.string.notice_uploads_failed, ActionDestination.UPLOADS,
                arguments = listOf(failed.size, uploaded.size + failed.size), duration = NoticeDuration.UNTIL_DISMISSED))
        else if (uploaded.size == 1) context.confirm(Res.string.notice_uploaded, arguments = listOf(uploaded.single().title))
        else if (uploaded.isNotEmpty()) context.confirm(Res.string.notice_uploaded_songs, arguments = listOf(uploaded.size))
    }

    private suspend fun upload(upload: ServerUpload): Boolean {
        var path = upload.path
        val failure = try {
            val files = requireNotNull(serverFiles) { "Server uploads are unavailable" }
            val target = path ?: defaultPath(requireNotNull(library.findTrack(upload.trackId)) { "Track is missing" })
            // Kept for a retry, which continues with the copy prepared for this path.
            path = target
            files.upload(upload.trackId, target, upload.configurationId)
            null
        } catch (error: Exception) {
            rethrowCancellation(error)
            error.message ?: "The upload failed"
        }
        // The entry stays until the refresh is done, so the unfinished copy of a failed upload never shows up beside it.
        context.action { loader.refresh() }.join()
        context.update { state ->
            if (failure == null) state.copy(finishedUploads = state.finishedUploads + 1, uploads = state.uploads.filter { it.id != upload.id })
            else state.copy(uploads = state.uploads.map { if (it.id == upload.id) it.copy(path = path, running = false, failure = failure) else it })
        }
        return failure == null
    }
}
