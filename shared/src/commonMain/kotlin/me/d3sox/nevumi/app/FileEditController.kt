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
import okio.IOException
import kotlin.uuid.Uuid

private const val KEPT_ON_SERVER = " (the file on your server kept the change; use Undo file edit to revert it)"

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
        return fileEditor(if (onServer(edit)) FileEditTarget.SERVER else FileEditTarget.LOCAL)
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
                if (written(FileEditTarget.LOCAL, group).isEmpty() && revertOnServer(group, setOf(trackId)).isNotEmpty())
                    throw IOException((error.message ?: "Edit failed") + KEPT_ON_SERVER, error)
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
    /**
     * Takes back the server's half of a save that failed on this device and returns the songs where that failed too. Their edit stays
     * in the song's menu to undo.
     */
    private suspend fun revertOnServer(group: String, trackIds: Set<String>): Set<String> {
        for (edit in written(FileEditTarget.SERVER, group)) if (edit.trackId in trackIds)
            try { fileEditor(FileEditTarget.SERVER).undo(edit.id) } catch (error: Exception) { rethrowCancellation(error) }
        return written(FileEditTarget.SERVER, group).mapTo(HashSet()) { it.trackId }.apply { retainAll(trackIds) }
    }
    private fun onServer(edit: LocalFileEdit) = edit.providerId.startsWith("sftp:")
    /** Whether the file of [edit] can be reached, which takes the SFTP connection that wrote it. */
    private fun reachable(edit: LocalFileEdit): Boolean = !onServer(edit) ||
        context.state.value.sftp?.let { it.id == edit.providerId && it.serverId == context.state.value.server?.serverId } == true
    /**
     * The change to [track]'s files that undo reverts next. One on a server that is not connected doesn't hold up earlier changes on this
     * device; it comes once they are undone, and undoing it then names the missing connection.
     */
    fun undoableEdit(track: Track): LocalFileEdit? {
        val edits = context.state.value.fileEdits.filter { it.trackId == track.id && it.applied && !it.undone }
        return edits.lastOrNull(::reachable) ?: edits.lastOrNull()
    }
    fun undoFileEdit(editId: String) = context.action(serialized = false) {
        context.update { it.copy(error = null) }
        try {
            val withoutBackup = copiesWithoutBackup(editId)
            var failure: Exception? = null
            for (id in savedTogether(editId)) try { journalEditor(id).undo(id) } catch (error: Exception) {
                rethrowCancellation(error)
                // Once the file is restored, only its rescan failed, and the song's other copy still has to follow.
                if (journalEditor(id).history().none { it.id == id && it.undone }) throw error
                failure = failure ?: error
            }
            failure?.let { throw it }
            trimFileHistory()
            if (withoutBackup.isNotEmpty()) throw IOException(if (FileEditTarget.LOCAL in withoutBackup)
                "Only the file on your server was restored. Nevumi has no backup of this change for the file on this device."
                else "Only the file on this device was restored. Nevumi has no backup of this change for the file on your server.")
        } finally { context.operations.withLock { loader.refresh() } }
    }
    /** [editId] and the edits of the song's other copies from the same save, the server's first. A server that is no longer connected is left out. */
    private fun savedTogether(editId: String): List<String> {
        val edits = context.state.value.fileEdits
        val chosen = edits.firstOrNull { it.id == editId }?.takeIf { it.group.isNotEmpty() } ?: return listOf(editId)
        return edits.filter { it.id == editId || it.group == chosen.group && it.trackId == chosen.trackId && it.applied && !it.undone && reachable(it) }
            .map { it.id }
    }
    /** The song's copies that undoing [editId] can't restore, because the undo storage limit already removed their half of the save. */
    private fun copiesWithoutBackup(editId: String): Set<FileEditTarget> {
        val edits = context.state.value.fileEdits
        val chosen = edits.firstOrNull { it.id == editId }?.takeIf { it.group.isNotEmpty() } ?: return emptySet()
        return editableCopies(chosen.trackId) - edits.filter { it.group == chosen.group && it.trackId == chosen.trackId }
            .mapTo(HashSet()) { if (onServer(it)) FileEditTarget.SERVER else FileEditTarget.LOCAL }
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
            val kept = revertOnServer(group, deviceFailures.keys - written(FileEditTarget.LOCAL, group).mapTo(HashSet()) { it.trackId })
            val failures = serverFailures + deviceFailures.mapValues { (id, message) -> if (id in kept) message + KEPT_ON_SERVER else message }
            if (failures.isNotEmpty()) throw BulkEditException(copies.size - failures.size, failures)
            trimFileHistory()
        }
        finally { context.operations.withLock { loader.refresh() } }
    }
    /** Edits the [target] copies of [trackIds] and returns what failed by song. */
    private suspend fun editEach(target: FileEditTarget, trackIds: Set<String>, changes: TagChanges, group: String): Map<String, String> {
        if (trackIds.isEmpty()) return emptyMap()
        return try { fileEditor(target).editTags(trackIds.toList(), changes, group); emptyMap() } catch (partial: BulkEditException) { partial.failures }
        catch (error: Exception) {
            rethrowCancellation(error)
            // The server's editor can fail before its first song, such as without its credentials. Songs that are only on this device don't need it.
            val tracks = context.state.value.tracks.associateBy { it.id }
            trackIds.associateWith { "${tracks[it]?.metadata?.title?.ifBlank { null } ?: it}: ${error.message ?: "Edit failed"}" }
        }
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
