package me.d3sox.nevumi.app

import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import me.d3sox.nevumi.library.BulkEditException
import me.d3sox.nevumi.library.LocalFileEdit
import me.d3sox.nevumi.library.MusicFileEdits
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.library.TagChanges
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.library.TrackMetadata
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.settings.MusicSettings
import me.d3sox.nevumi.sftp.ServerFiles
import kotlin.uuid.Uuid

/** Edits music files on disk or on the SFTP server: tags, covers, names and deletion, with the undo journal behind them. */
class FileEditController internal constructor(private val context: ControllerContext, private val loader: AppStateLoader,
    private val fileEdits: MusicFileEdits?, private val serverFiles: ServerFiles?, private val preferences: MusicPreferences?) {
    val fileEditingAvailable: Boolean get() = fileEdits != null || serverFiles != null
    private fun canEditServerTrack(track: Track): Boolean {
        val configuration = context.state.value.sftp ?: return false
        return serverFiles != null && configuration.serverId == context.state.value.server?.serverId && track.sources.any {
            it.kind == SourceKind.SERVER && it.available && it.id.startsWith("server:${configuration.serverId}:") &&
                it.fileLibraryId == configuration.libraryId && it.filePath != null
        }
    }
    /** The copies of [track] that Nevumi can write to. Editing its tags or artwork changes all of them. */
    fun editableCopies(track: Track): Set<FileEditTarget> = setOfNotNull(
        FileEditTarget.SERVER.takeIf { canEditServerTrack(track) },
        FileEditTarget.LOCAL.takeIf { fileEdits != null && track.sources.any { it.kind == SourceKind.LOCAL && it.available } })
    /** Whether [track] has a server copy that keeps its tags, which replace an edit of the local file at the next server refresh. */
    fun hasReadOnlyServerCopy(track: Track): Boolean = track.sources.any { it.kind == SourceKind.SERVER && it.available } && !canEditServerTrack(track)
    /** Reads the server tags while the user picks a file action for [track], so the tag editor opens sooner. */
    fun prepareServerFileEdit(track: Track) {
        val files = serverFiles ?: return
        if (canEditServerTrack(track)) context.scope.launch { files.prepareEdit(track.id) }
    }
    private fun fileEditor(target: FileEditTarget): MusicFileEdits = requireNotNull(
        if (target == FileEditTarget.SERVER) serverFiles else fileEdits) { "File editing is unavailable" }
    private fun journalEditor(editId: String): MusicFileEdits {
        val edit = requireNotNull(context.state.value.fileEdits.firstOrNull { it.id == editId }) { "File edit is missing" }
        return fileEditor(if (edit.providerId.startsWith("sftp:")) FileEditTarget.SERVER else FileEditTarget.LOCAL)
    }
    suspend fun musicFileName(trackId: String, target: FileEditTarget = FileEditTarget.LOCAL) = fileEditor(target).fileName(trackId)
    private fun editableCopies(trackId: String) = context.state.value.tracks.firstOrNull { it.id == trackId }?.let(::editableCopies).orEmpty()
    /** The tags an edit of [trackId] starts from. The server's win where its copies differ, as they do at every server refresh. */
    suspend fun fileTags(trackId: String): TrackMetadata =
        fileEditor(if (FileEditTarget.SERVER in editableCopies(trackId)) FileEditTarget.SERVER else FileEditTarget.LOCAL).readTags(trackId)
    fun editTags(trackId: String, metadata: TrackMetadata) = editCopies(trackId) { group -> editTags(trackId, metadata, group) }
    fun replaceArtwork(trackId: String, bytes: ByteArray) = editCopies(trackId) { group -> replaceArtwork(trackId, bytes, group) }
    /** Runs [edit] on every copy of the song. The server, which can be out of reach, goes first, so a failure leaves all copies as they were. */
    private fun editCopies(trackId: String, edit: suspend MusicFileEdits.(group: String) -> LocalFileEdit) = context.action(serialized = false) {
        context.update { it.copy(error = null) }
        try {
            val copies = editableCopies(trackId)
            val group = Uuid.random().toString()
            var failure: Exception? = null
            if (FileEditTarget.SERVER in copies) try { fileEditor(FileEditTarget.SERVER).edit(group) } catch (error: Exception) {
                rethrowCancellation(error)
                if (written(FileEditTarget.SERVER, group).isEmpty()) throw error
                failure = error
            }
            // The local editor also names the problem of a song without a writable copy.
            if (FileEditTarget.SERVER !in copies || FileEditTarget.LOCAL in copies) try { fileEditor(FileEditTarget.LOCAL).edit(group) } catch (error: Exception) {
                rethrowCancellation(error)
                if (written(FileEditTarget.LOCAL, group).isEmpty()) revertOnServer(group, setOf(trackId))
                throw error
            }
            failure?.let { throw it }
            trimFileHistory()
        } finally { context.operations.withLock { loader.refresh() } }
    }
    /**
     * The edits of the save [group] that changed their [target] file. That includes ones that failed afterwards, such as when the server
     * does not finish its rescan, and the song's other copy still has to follow those.
     */
    private suspend fun written(target: FileEditTarget, group: String): List<LocalFileEdit> =
        (if (target == FileEditTarget.SERVER) serverFiles else fileEdits)?.history().orEmpty().filter { it.group == group && it.applied && !it.undone }
    /** Takes back the server's half of a save that failed on this device. If that fails too, the edit stays in the song's menu to undo. */
    private suspend fun revertOnServer(group: String, trackIds: Set<String>) {
        for (edit in written(FileEditTarget.SERVER, group)) if (edit.trackId in trackIds)
            try { fileEditor(FileEditTarget.SERVER).undo(edit.id) } catch (error: Exception) { rethrowCancellation(error) }
    }
    fun undoFileEdit(editId: String) = context.action(serialized = false) {
        context.update { it.copy(error = null) }
        try {
            savedTogether(editId).forEach { journalEditor(it).undo(it) }
            trimFileHistory()
        } finally { context.operations.withLock { loader.refresh() } }
    }
    /** [editId] and the edits of the song's other copies from the same save, the server's first. A server that is no longer connected is left out. */
    private fun savedTogether(editId: String): List<String> {
        val edits = context.state.value.fileEdits
        val chosen = edits.firstOrNull { it.id == editId }?.takeIf { it.group.isNotEmpty() } ?: return listOf(editId)
        return edits.filter { it.id == editId || it.group == chosen.group && it.trackId == chosen.trackId && it.applied && !it.undone &&
            (!it.providerId.startsWith("sftp:") || it.providerId == context.state.value.sftp?.id) }.map { it.id }
    }
    fun editTags(trackIds: List<String>, changes: TagChanges) = context.action(serialized = false) {
        context.update { it.copy(error = null) }
        try {
            val tracks = context.state.value.tracks.associateBy { it.id }
            val copies = trackIds.associateWith { id -> tracks[id]?.let(::editableCopies).orEmpty() }
            val group = Uuid.random().toString()
            val serverFailures = editEach(FileEditTarget.SERVER, copies.filterValues { FileEditTarget.SERVER in it }.keys, changes, group)
            val onServer = written(FileEditTarget.SERVER, group).mapTo(HashSet()) { it.trackId }
            val deviceFailures = editEach(FileEditTarget.LOCAL,
                copies.filter { (id, targets) -> FileEditTarget.SERVER !in targets || FileEditTarget.LOCAL in targets && id in onServer }.keys, changes, group)
            revertOnServer(group, deviceFailures.keys - written(FileEditTarget.LOCAL, group).mapTo(HashSet()) { it.trackId })
            val failures = serverFailures + deviceFailures
            if (failures.isNotEmpty()) throw BulkEditException(copies.size - failures.size, failures)
            trimFileHistory()
        }
        finally { context.operations.withLock { loader.refresh() } }
    }
    /** Edits the [target] copies of [trackIds] and returns what failed by song. */
    private suspend fun editEach(target: FileEditTarget, trackIds: Set<String>, changes: TagChanges, group: String): Map<String, String> {
        if (trackIds.isEmpty()) return emptyMap()
        return try { fileEditor(target).editTags(trackIds.toList(), changes, group); emptyMap() } catch (partial: BulkEditException) { partial.failures }
    }
    fun renameFile(trackId: String, name: String, target: FileEditTarget = FileEditTarget.LOCAL) = context.action(serialized = false) {
        context.update { it.copy(error = null) }
        try {
            fileEditor(target).rename(trackId, name)
            trimFileHistory()
        }
        finally { context.operations.withLock { loader.refresh() } }
    }
    fun deleteFile(trackId: String, target: FileEditTarget = FileEditTarget.LOCAL) = context.action(serialized = false) {
        context.update { it.copy(error = null) }
        try {
            fileEditor(target).delete(trackId)
            trimFileHistory()
        }
        finally { context.operations.withLock { loader.refresh() } }
    }
    fun restoreOriginalFile(editId: String) = context.action(serialized = false) {
        context.update { it.copy(error = null) }
        try {
            journalEditor(editId).restoreOriginal(editId)
            trimFileHistory()
        } finally { context.operations.withLock { loader.refresh() } }
    }
    fun applyFileEdit(editId: String) = context.action(serialized = false) {
        context.update { it.copy(error = null) }
        try {
            journalEditor(editId).apply(editId)
            trimFileHistory()
        } finally { context.operations.withLock { loader.refresh() } }
    }
    fun discardFileEdit(editId: String) = context.action(serialized = false) {
        context.update { it.copy(error = null) }
        journalEditor(editId).discard(editId)
        context.operations.withLock { loader.refresh() }
    }
    /** Finishes the file changes of [target] that a crash interrupted. */
    internal suspend fun recover(target: FileEditTarget) { (if (target == FileEditTarget.SERVER) serverFiles else fileEdits)?.recover() }
    internal suspend fun trimFileHistory() {
        val settings = preferences?.load() ?: MusicSettings()
        fileEdits?.trimHistory(settings.undoRetentionDays * 86_400_000L, settings.undoBackupBytes)
        serverFiles?.trimHistory(settings.undoRetentionDays * 86_400_000L, settings.undoBackupBytes)
    }
}
