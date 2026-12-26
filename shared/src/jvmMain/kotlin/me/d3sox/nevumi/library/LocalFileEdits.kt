package me.d3sox.nevumi.library

import me.d3sox.nevumi.storage.MusicStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.Tag
import org.jaudiotagger.tag.images.AndroidArtwork
import org.jaudiotagger.tag.id3.valuepair.ImageFormats
import org.jaudiotagger.tag.wav.WavTag
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.io.IOException

class LocalFileEdits(private val store: MusicStore, private val library: MusicLibrary, backupDirectory: String,
    private val now: () -> Long = System::currentTimeMillis,
    private val files: FileEditAccess = FileSystemEditAccess,
    private val localSources: LocalSources = LocalFiles(library)) : MusicFileEdits {
    private val backups = File(backupDirectory)
    private val edits = Mutex()

    private fun editableSource(track: Track): TrackSource = requireNotNull(track.sources.firstOrNull { files.sourceLocation(it) != null }) {
        "An available music file is required"
    }

    private suspend fun readEdit(id: String): LocalFileEdit? = store.read<LocalFileEdit>("file-edit:$id")?.also {
        check(it.providerId == files.providerId) { "Reconnect to the original file location before using this edit" }
    }

    // A tag edit's copies may hold only the tags, so writing one needs the file it replaces; a deletion keeps the whole file.
    private val LocalFileEdit.partial get() = operation != FileEditOperation.DELETE && files.holdsOnlyTags(originalHash)

    override suspend fun linkTracks(keepId: String, otherId: String): Track = edits.withLock { library.linkTracks(keepId, otherId) }
    override suspend fun linkTracks(pairs: List<Pair<String, String>>): List<Track> = edits.withLock { library.linkTracks(pairs) }

    override suspend fun delete(trackId: String): LocalFileEdit = edits.withLock { withContext(Dispatchers.IO) {
        val track = requireNotNull(library.findTrack(trackId)) { "Track is missing" }
        val source = editableSource(track)
        val location = files.normalize(requireNotNull(files.sourceLocation(source)))
        check(!files.deleted(location)) { "The music file is missing" }
        Files.createDirectories(backups.toPath())
        val id = UUID.randomUUID().toString()
        val backup = backups.resolve("$id.${files.name(location).substringAfterLast('.')}")
        val trash = files.trashLocation(location, id)
        // A trashed file stays whole where it is moved, so like a rename the edit keeps only what tells undo it is unchanged.
        // Otherwise the deletion keeps the whole file, so its checks compare every byte rather than only the tags.
        if (trash != null) files.image(location, backup) else files.copy(location, backup)
        val hash = files.contentHash(backup, location, whole = trash == null)
        check(sourceHash(location, hash) == hash) { "The music file changed while its backup was made" }
        val edit = LocalFileEdit(id, trackId, location, backup.path, hash, hash, "", now(), writing = true,
            operation = FileEditOperation.DELETE, sourceId = source.id, originalName = files.name(location), originalFolder = files.folder(location),
            providerId = files.providerId, trashPath = trash.orEmpty())
        store.put("file-edit:$id", "file-edits", edit)
        if (trash != null) files.trash(location, trash) else files.delete(location)
        library.setSourceAvailability(setOf(source.id), false)
        scan(settle(edit.copy(applied = true), location))
    } }

    override suspend fun fileName(trackId: String): String = withContext(Dispatchers.IO) {
        val track = requireNotNull(library.findTrack(trackId)) { "Track is missing" }
        val source = editableSource(track)
        files.name(files.normalize(requireNotNull(files.sourceLocation(source))))
    }

    override suspend fun readTags(trackId: String): TrackMetadata = edits.withLock { withContext(Dispatchers.IO) {
        val track = requireNotNull(library.findTrack(trackId)) { "Track is missing" }
        val source = editableSource(track)
        val location = files.normalize(requireNotNull(files.sourceLocation(source)))
        val name = files.name(location)
        val directory = Files.createDirectories(backups.resolve(".read-tags").toPath())
        val staged = directory.resolve("read-tags-${UUID.randomUUID()}.${name.substringAfterLast('.')}")
        try {
            files.image(location, staged.toFile())
            // The editor shows what the file holds, so saving it never writes the artist in as album artist.
            AudioFileIO.read(staged.toFile()).trackMetadata(name.substringBeforeLast('.'), files.folder(location), albumArtistFallback = false)
        } finally { Files.deleteIfExists(staged) }
    } }

    override suspend fun history(): List<LocalFileEdit> = store.list<LocalFileEdit>("file-edits").filter { it.providerId == files.providerId }.sortedBy { it.createdAt }
    override suspend fun trimHistory(maxAgeMs: Long, maxBytes: Long) = edits.withLock { withContext(Dispatchers.IO) {
        require(maxAgeMs >= 0 && maxBytes >= 0) { "Undo retention limits cannot be negative" }
        val records = history()
        val removable = records.filter { !it.writing && !it.needsRecovery && (it.applied || it.undone) && !library.isEditingCopies(it.trackId) }
        val expired = removable.filter { it.createdAt < now() - maxAgeMs }.toMutableSet()
        val newest = removable.lastOrNull { !it.undone && it !in expired }?.id
        fun size(edit: LocalFileEdit) = files.storedSize(File(edit.backupPath), edit.originalHash) +
            if (edit.stagedPath.isNotBlank()) File(edit.stagedPath).length() else 0L
        var retainedBytes = records.filterNot { it in expired }.sumOf(::size)
        for (edit in removable.filterNot { it in expired }) {
            if (retainedBytes <= maxBytes) break
            if (maxBytes > 0 && edit.id == newest) continue
            expired += edit
            retainedBytes -= size(edit)
        }
        val saves = if (expired.isEmpty()) emptyMap() else store.list<LocalFileEdit>("file-edits").filter { it.group.isNotEmpty() }.groupBy { it.group to it.trackId }
        var purging = true
        for (edit in expired) {
            // A trashed file that can't be deleted yet, for example while the server is unreachable, keeps its edit for the next trim.
            // One failure skips the other trashed files, so an unreachable server costs one connection timeout rather than one each.
            if (edit.trashPath.isNotBlank() && !edit.undone) {
                if (!purging) continue
                try { files.purge(edit.trashPath) }
                catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { purging = false; continue }
            }
            // Nothing else would remove a prepared copy once its record is gone, so the edit stays for the next trim if that fails.
            if (edit.stagedPath.isNotBlank()) try { Files.deleteIfExists(File(edit.stagedPath).toPath()) } catch (_: IOException) { continue }
            val removed = store.transaction {
                // An undo can have started after the edits to remove were chosen, and it needs the ones it found. A purged file is gone anyway.
                if (edit.trashPath.isBlank() && library.isEditingCopies(edit.trackId)) return@transaction false
                if (!edit.undone) for (other in saves[edit.group to edit.trackId].orEmpty()) store.read<LocalFileEdit>("file-edit:${other.id}")
                    ?.let { store.put("file-edit:${it.id}", "file-edits", it.copy(otherBackupRemoved = true)) }
                store.database.records().delete("file-edit:${edit.id}")
                true
            }
            if (removed) Files.deleteIfExists(File(edit.backupPath).toPath())
        }
        val referenced = records.map { File(it.backupPath).canonicalPath }.toSet()
        for (file in backups.listFiles().orEmpty()) {
            val ownedName = try { UUID.fromString(file.nameWithoutExtension).toString() == file.nameWithoutExtension }
                catch (_: IllegalArgumentException) { false }
            if (file.isFile && ownedName && file.canonicalPath !in referenced)
                Files.deleteIfExists(file.toPath())
        }
    } }

    override suspend fun recover() = edits.withLock {
        history().filter { !it.undone && (!it.applied || it.writing) }.forEach { edit ->
            when (edit.operation) {
                FileEditOperation.DELETE -> recoverDeletion(edit)
                FileEditOperation.RENAME -> recoverRename(edit)
                FileEditOperation.CONTENT -> recoverContent(edit)
            }
        }
    }

    override suspend fun repeatScans() = edits.withLock {
        for (edit in history()) if (edit.pendingScan.isNotEmpty())
            // An unreachable server leaves the other scans for the next time too, so it costs one timeout rather than one each.
            try { scan(edit) } catch (cancelled: CancellationException) { throw cancelled } catch (failure: Exception) { if (files.unreachable(failure)) break }
    }

    private suspend fun recoverContent(edit: LocalFileEdit) {
        val hash = withContext(Dispatchers.IO) {
            if (files.exists(edit.sourcePath)) sourceHash(edit.sourcePath, edit.originalHash) else null
        }
        if (edit.applied && hash == edit.originalHash) settle(edit.copy(undone = true), edit.sourcePath)
        else if (!edit.applied && hash == edit.editedHash) {
            settle(edit.copy(applied = true), edit.sourcePath)
            withContext(Dispatchers.IO) { Files.deleteIfExists(File(edit.stagedPath).toPath()) }
        } else if (edit.writing) {
            val interrupted = hash != if (edit.applied) edit.editedHash else edit.originalHash
            store.put("file-edit:${edit.id}", "file-edits", edit.copy(writing = interrupted,
                needsRecovery = interrupted, recoveryHash = if (interrupted) hash else null))
        }
    }

    /**
     * Records that the file of [edit] is where and what it should be, which leaves only the [scan] of [location]. A server can fail that
     * scan, and repeating the edit instead would refuse the file as changed.
     */
    private suspend fun settle(edit: LocalFileEdit, location: String): LocalFileEdit =
        edit.copy(writing = false, needsRecovery = false, recoveryHash = null, pendingScan = location).also { store.put("file-edit:${it.id}", "file-edits", it) }

    private suspend fun scan(settled: LocalFileEdit): LocalFileEdit {
        localSources.scan(files.scanLocation(settled.pendingScan), force = true)
        // The scan or the song's other copy can have changed the record meanwhile.
        store.transaction {
            store.read<LocalFileEdit>("file-edit:${settled.id}")?.let { store.put("file-edit:${it.id}", "file-edits", it.copy(pendingScan = "")) }
        }
        return settled.copy(pendingScan = "")
    }

    /** Moves a trashed file back to where it was deleted from. */
    private suspend fun untrash(edit: LocalFileEdit) {
        files.untrash(edit.trashPath, edit.sourcePath)
        files.relocate(library, edit.trackId, edit.sourceId, edit.sourcePath, edit.sourcePath)
        scan(settle(edit.copy(undone = true), edit.sourcePath))
    }

    /**
     * Settles a trashed deletion that was interrupted. Moving a file is atomic and the edit kept only its tags, so there is
     * nothing to restore: a file at the original location stays as it is, whether the deletion never moved it, an undo moved it
     * back or another file took its place. Without one the deletion went through, and the trash keeps its copy until the undo
     * period ends.
     */
    private suspend fun recoverTrashed(edit: LocalFileEdit) {
        val atSource = files.exists(edit.sourcePath)
        if (!atSource) library.setSourceAvailability(setOf(edit.sourceId), false)
        val undone = atSource && !files.exists(edit.trashPath)
        settle(edit.copy(applied = edit.applied || !undone, undone = undone), edit.sourcePath)
    }

    private suspend fun recoverDeletion(edit: LocalFileEdit) = withContext(Dispatchers.IO) {
        if (edit.trashPath.isNotBlank()) {
            recoverTrashed(edit)
            return@withContext
        }
        if (edit.applied && edit.destinationPath.isNotBlank() && files.exists(edit.destinationPath)) {
            val hash = sourceHash(edit.destinationPath, edit.originalHash)
            if (hash == edit.originalHash) {
                files.completeRestoration(edit.destinationPath)
                files.relocate(library, edit.trackId, edit.sourceId, edit.sourcePath, edit.destinationPath)
                settle(edit.copy(undone = true), edit.destinationPath)
            } else store.put("file-edit:${edit.id}", "file-edits", edit.copy(needsRecovery = true, recoveryHash = hash))
            return@withContext
        }
        if (files.deleted(edit.sourcePath)) {
            if (edit.destinationPath.isNotBlank() && edit.destinationPath != edit.sourcePath)
                files.releaseMove(library, edit.trackId, edit.destinationPath)
            library.setSourceAvailability(setOf(edit.sourceId), false)
            settle(edit.copy(applied = true, destinationPath = ""), edit.sourcePath)
        } else {
            val hash = sourceHash(edit.sourcePath, edit.originalHash)
            if (hash == edit.originalHash) settle(edit.copy(undone = true), edit.sourcePath)
            else store.put("file-edit:${edit.id}", "file-edits", edit.copy(needsRecovery = true, recoveryHash = hash))
        }
    }

    override suspend fun restoreOriginal(editId: String) = edits.withLock {
        withContext(Dispatchers.IO) {
            val edit = requireNotNull(readEdit(editId)) { "Edit is missing" }
            check(edit.needsRecovery) { "This edit does not need recovery" }
            val location = edit.recoveryPath.ifBlank {
                if (edit.operation == FileEditOperation.DELETE && edit.destinationPath.isNotBlank()) edit.destinationPath else edit.sourcePath
            }
            val hash = if (files.exists(location)) sourceHash(location, edit.originalHash) else null
            check(hash == edit.recoveryHash) { "The music file changed since recovery was reviewed. Refresh before restoring it." }
            // Recovery settles trashed deletions itself, and their edits keep only the tags, which must never replace a file.
            check(edit.trashPath.isBlank()) { "Undo this deletion instead" }
            // A backup of only the tags is put back onto the audio on the server, which has to be there and intact.
            check(!edit.partial || hash != null && files.holdsOnlyTags(hash)) { "The music file is missing or damaged, and its backup holds only the tags" }
            if (edit.operation == FileEditOperation.RENAME && location != edit.sourcePath) {
                check(!files.exists(edit.sourcePath)) { "A file with the original name already exists" }
                files.reserveMove(library, edit.trackId, edit.sourcePath)
            }
            val backup = File(edit.backupPath)
            check(backup.isFile && fileHash(backup, edit.sourcePath, edit.originalHash) == edit.originalHash) { "The original backup is unavailable or damaged" }
            val directory = Files.createDirectories(files.stagingDirectory(location).toPath())
            val staged = Files.createTempFile(directory, "restore-", ".part")
            val previous = directory.resolve("before-restore-${UUID.randomUUID()}.part").toFile()
            try {
                if (hash != null) files.image(location, previous)
                Files.copy(backup.toPath(), staged, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
                if (hash == null) files.replace(location, staged.toFile())
                else replaceSafely(location, staged.toFile(), previous, hash, edit.partial)
                if (edit.operation == FileEditOperation.DELETE) {
                    files.completeRestoration(location)
                    files.relocate(library, edit.trackId, edit.sourceId, edit.sourcePath, location)
                }
                if (edit.operation == FileEditOperation.RENAME) {
                    if (files.name(location) != edit.originalName) files.rename(location, edit.originalName)
                    scan(finishRename(edit, undone = true))
                    return@withContext
                }
                scan(settle(edit.copy(undone = true), location))
                if (edit.stagedPath.isNotBlank()) Files.deleteIfExists(File(edit.stagedPath).toPath())
                Unit
            } finally { Files.deleteIfExists(staged); Files.deleteIfExists(previous.toPath()) }
        }
    }

    override suspend fun apply(editId: String): LocalFileEdit = edits.withLock { applyPrepared(editId) }
    private suspend fun applyFresh(edit: LocalFileEdit): LocalFileEdit = edits.withLock { applyPrepared(edit.id, fresh = true) }

    override suspend fun discard(editId: String) = edits.withLock { withContext(Dispatchers.IO) {
        val edit = requireNotNull(readEdit(editId)) { "Edit is missing" }
        check(!edit.applied && !edit.writing && !edit.needsRecovery) { "Recover or undo this edit before removing its backup" }
        if (edit.stagedPath.isNotBlank()) Files.deleteIfExists(File(edit.stagedPath).toPath())
        Files.deleteIfExists(File(edit.backupPath).toPath())
        store.database.records().delete("file-edit:$editId")
    } }

    private suspend fun applyPrepared(editId: String, fresh: Boolean = false): LocalFileEdit = withContext(Dispatchers.IO) {
            val edit = requireNotNull(readEdit(editId)) { "Edit is missing" }
            check(!edit.undone) { "This edit was already undone" }
            // A remote file just matched its backup, and atomic replacement compares it again, so reading it once more only costs time.
            val hash = if (fresh && files.atomicWrites) edit.originalHash else sourceHash(edit.sourcePath, edit.originalHash)
            if (hash != edit.editedHash) {
                check(!edit.applied && hash == edit.originalHash) {
                    "The music file changed outside Nevumi. Applying this edit would overwrite those changes."
                }
                val staged = File(edit.stagedPath)
                check(staged.isFile && fileHash(staged, edit.sourcePath, edit.originalHash) == edit.editedHash) { "The prepared edit is unavailable or damaged" }
                store.put("file-edit:$editId", "file-edits", edit.copy(writing = true))
                replaceSafely(edit.sourcePath, staged, File(edit.backupPath), edit.originalHash, edit.partial)
            }
            val completed = scan(settle(edit.copy(applied = true), edit.sourcePath))
            Files.deleteIfExists(File(edit.stagedPath).toPath())
            completed
    }

    override suspend fun undo(editId: String) = edits.withLock {
        withContext(Dispatchers.IO) {
            val edit = requireNotNull(readEdit(editId)) { "Edit is missing" }
            check(!edit.undone) { "This edit was already undone" }
            check(edit.applied) { "The edit has not been applied" }
            if (edit.trashPath.isNotBlank()) {
                check(!files.exists(edit.sourcePath)) { "A music file already exists there. Undo would overwrite it." }
                check(files.exists(edit.trashPath) && sourceHash(edit.trashPath, edit.originalHash) == edit.originalHash) {
                    "The trashed music file changed outside Nevumi."
                }
                store.put("file-edit:$editId", "file-edits", edit.copy(writing = true))
                untrash(edit)
                return@withContext
            }
            if (edit.operation == FileEditOperation.DELETE) {
                check(files.deleted(edit.sourcePath)) { "A music file already exists there. Undo would overwrite it." }
                check(!files.exists(edit.sourcePath) || sourceHash(edit.sourcePath, edit.originalHash) == edit.originalHash) { "The trashed music file changed outside Nevumi." }
                val backup = File(edit.backupPath)
                check(backup.isFile && fileHash(backup, edit.sourcePath, edit.originalHash) == edit.originalHash) { "The original backup is unavailable or damaged" }
                store.put("file-edit:$editId", "file-edits", edit.copy(writing = true))
                val restored = files.restoreDeleted(edit.sourcePath, backup, edit.originalName, edit.originalFolder) { location ->
                    store.put("file-edit:$editId", "file-edits", edit.copy(writing = true, destinationPath = location))
                    files.reserveMove(library, edit.trackId, location)
                }
                files.relocate(library, edit.trackId, edit.sourceId, edit.sourcePath, restored)
                scan(settle(edit.copy(destinationPath = restored, undone = true), restored))
                return@withContext
            }
            if (edit.operation == FileEditOperation.RENAME) {
                undoRename(edit)
                return@withContext
            }
            check(files.exists(edit.sourcePath) && sourceHash(edit.sourcePath, edit.originalHash) == edit.editedHash) {
                "The music file changed outside Nevumi. Undo would overwrite those changes."
            }
            val backup = File(edit.backupPath)
            check(backup.isFile && fileHash(backup, edit.sourcePath, edit.originalHash) == edit.originalHash) { "The original backup is unavailable or damaged" }
            val stagingDirectory = Files.createDirectories(files.stagingDirectory(edit.sourcePath).toPath())
            val staged = Files.createTempFile(stagingDirectory, "undo-", ".${files.name(edit.sourcePath).substringAfterLast('.')}")
            val previous = stagingDirectory.resolve("before-undo-${UUID.randomUUID()}.part").toFile()
            try {
                files.image(edit.sourcePath, previous)
                Files.copy(backup.toPath(), staged, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
                store.put("file-edit:$editId", "file-edits", edit.copy(writing = true))
                replaceSafely(edit.sourcePath, staged.toFile(), previous, edit.editedHash, edit.partial)
                scan(settle(edit.copy(undone = true), edit.sourcePath))
            } finally { Files.deleteIfExists(staged); Files.deleteIfExists(previous.toPath()) }
        }
    }

    override suspend fun editTags(trackId: String, metadata: TrackMetadata, group: String): LocalFileEdit = applyFresh(prepareTags(trackId, metadata, group))

    override suspend fun rename(trackId: String, name: String): LocalFileEdit = edits.withLock { withContext(Dispatchers.IO) {
        require(name.isNotBlank() && name != "." && name != ".." && name.none { it == '/' || it == '\\' || it == '\u0000' }) { "Choose a file name without folders" }
        val track = requireNotNull(library.findTrack(trackId)) { "Track is missing" }
        val source = editableSource(track)
        val location = files.normalize(requireNotNull(files.sourceLocation(source)))
        val previousName = files.name(location)
        require(name != previousName) { "The file already has that name" }
        val extension = previousName.substringAfterLast('.').lowercase()
        require(name.substringAfterLast('.').lowercase() == extension) { "Keep the .$extension extension" }
        val destination = files.renamedLocation(location, name)
        check(destination == location || !files.exists(destination)) { "A file with that name already exists" }
        Files.createDirectories(backups.toPath())
        val id = UUID.randomUUID().toString()
        val backup = backups.resolve("$id.$extension")
        files.image(location, backup)
        val hash = files.contentHash(backup, location)
        check(sourceHash(location, hash) == hash) { "The music file changed while its backup was made" }
        val edit = LocalFileEdit(id, trackId, location, backup.path, hash, hash, "", now(), writing = true,
            operation = FileEditOperation.RENAME, sourceId = source.id, destinationPath = destination, originalName = previousName, changedName = name, providerId = files.providerId)
        store.put("file-edit:$id", "file-edits", edit)
        files.reserveMove(library, trackId, destination)
        files.rename(location, name)
        scan(finishRename(edit, undone = false))
    } }

    /** Points the song at its renamed file; the [scan] is left to the caller. */
    private suspend fun finishRename(edit: LocalFileEdit, undone: Boolean): LocalFileEdit {
        val location = if (undone) edit.sourcePath else edit.destinationPath
        val sourceId = if (undone) files.movedSourceId(edit.sourceId, edit.destinationPath) else edit.sourceId
        files.relocate(library, edit.trackId, sourceId, if (undone) edit.destinationPath else edit.sourcePath, location)
        return settle(edit.copy(applied = true, undone = undone), location)
    }

    private suspend fun undoRename(edit: LocalFileEdit) {
        check(files.exists(edit.destinationPath) && files.name(edit.destinationPath) == edit.changedName && sourceHash(edit.destinationPath, edit.originalHash) == edit.editedHash) {
            "The renamed music file changed outside Nevumi. Undo would overwrite those changes."
        }
        check(edit.sourcePath == edit.destinationPath || !files.exists(edit.sourcePath)) { "A file with the original name already exists" }
        store.put("file-edit:${edit.id}", "file-edits", edit.copy(writing = true))
        files.reserveMove(library, edit.trackId, edit.sourcePath)
        files.rename(edit.destinationPath, edit.originalName)
        scan(finishRename(edit, undone = true))
    }

    private suspend fun recoverRename(edit: LocalFileEdit) = withContext(Dispatchers.IO) {
        val atDestination = files.exists(edit.destinationPath) && files.name(edit.destinationPath) == edit.changedName &&
            sourceHash(edit.destinationPath, edit.originalHash) == edit.editedHash && (edit.sourcePath == edit.destinationPath || !files.exists(edit.sourcePath))
        val atOriginal = files.exists(edit.sourcePath) && files.name(edit.sourcePath) == edit.originalName && sourceHash(edit.sourcePath, edit.originalHash) == edit.originalHash
        when {
            atDestination -> finishRename(edit, undone = false)
            atOriginal && edit.applied -> finishRename(edit, undone = true)
            atOriginal -> {
                if (edit.sourcePath != edit.destinationPath) files.releaseMove(library, edit.trackId, edit.destinationPath)
                store.put("file-edit:${edit.id}", "file-edits", edit.copy(undone = true, writing = false))
            }
            else -> {
                val location = if (files.exists(edit.destinationPath) && files.name(edit.destinationPath) == edit.changedName)
                    edit.destinationPath else edit.sourcePath
                val hash = if (files.exists(location)) sourceHash(location, edit.originalHash) else null
                store.put("file-edit:${edit.id}", "file-edits", edit.copy(needsRecovery = true, recoveryHash = hash, recoveryPath = location))
            }
        }
    }

    override suspend fun editTags(trackIds: List<String>, changes: TagChanges, group: String): List<LocalFileEdit> {
        val completed = mutableListOf<LocalFileEdit>()
        val failures = mutableMapOf<String, String>()
        for (id in trackIds.distinct()) {
            val track = library.findTrack(id)
            try {
                requireNotNull(track) { "Track is missing" }
                completed += applyFresh(prepare(id, group) { tag ->
                    changes.title?.let { tag.setField(FieldKey.TITLE, it) }
                    changes.artist?.let { tag.replaceArtist(it) }
                    changes.album?.let { tag.setFieldOrDelete(FieldKey.ALBUM, it) }
                    changes.albumArtist?.let { tag.setFieldOrDelete(FieldKey.ALBUM_ARTIST, it) }
                    changes.genres?.let { genres ->
                        tag.deleteField(FieldKey.GENRE)
                        genres.forEach { tag.addField(FieldKey.GENRE, it) }
                    }
                    changes.trackNumber?.let { tag.setFieldOrDelete(FieldKey.TRACK, it.takeIf { it > 0 }?.toString().orEmpty()) }
                    changes.discNumber?.let { tag.setField(FieldKey.DISC_NO, it.toString()) }
                    changes.year?.let {
                        require(it in 0..9999) { "Year must be between 1 and 9999, or empty" }
                        tag.setFieldOrDelete(FieldKey.YEAR, it.takeIf { value -> value > 0 }?.toString().orEmpty())
                    }
                })
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                val name = track?.sources?.firstOrNull { it.kind == SourceKind.LOCAL }?.location
                    ?.let { location -> try { files.name(location) } catch (_: Exception) { null } }
                    ?: track?.metadata?.title?.takeIf { it.isNotBlank() } ?: id
                failures[id] = "$name: ${error.message ?: "Edit failed"}"
            }
        }
        if (failures.isNotEmpty()) throw BulkEditException(completed.size, failures)
        return completed
    }

    override suspend fun replaceArtwork(trackId: String, original: ByteArray, group: String): LocalFileEdit {
        val bytes = me.d3sox.nevumi.artwork.artworkPreview(original)
        val mime = ImageFormats.getMimeTypeForBinarySignature(bytes)
        require(mime in setOf("image/png", "image/jpeg")) { "Choose a PNG or JPEG image" }
        val (width, height) = artworkSize(bytes)
        require(width > 0 && height > 0 && width.toLong() * height <= 16_000_000) { "Choose a valid image of at most 16 megapixels" }
        val artwork = object : AndroidArtwork() {
            // FLAC calls this even after dimensions have been read by the platform decoder.
            override fun setImageFromData() = true
        }.apply {
            binaryData = bytes; mimeType = mime; pictureType = 3
            this.width = width; this.height = height
        }
        return applyFresh(prepare(trackId, group) { tag -> tag.deleteArtworkField(); tag.setField(artwork) })
    }

    suspend fun prepareTags(trackId: String, metadata: TrackMetadata, group: String = ""): LocalFileEdit = prepare(trackId, group) { tag ->
        tag.setField(FieldKey.TITLE, metadata.title)
        tag.replaceArtist(metadata.artist)
        tag.setFieldOrDelete(FieldKey.ALBUM, metadata.album)
        tag.setFieldOrDelete(FieldKey.ALBUM_ARTIST, metadata.albumArtist)
        tag.deleteField(FieldKey.GENRE)
        metadata.genres.forEach { tag.addField(FieldKey.GENRE, it) }
        tag.setFieldOrDelete(FieldKey.TRACK, metadata.trackNumber.takeIf { it > 0 }?.toString().orEmpty())
        tag.setField(FieldKey.DISC_NO, metadata.discNumber.toString())
        require(metadata.year in 0..9999) { "Year must be between 1 and 9999, or empty" }
        tag.setFieldOrDelete(FieldKey.YEAR, metadata.year.takeIf { it > 0 }?.toString().orEmpty())
    }

    // ID3v2.3 cannot build an empty year frame, so an empty value removes the field instead.
    /**
     * The editor shows a song's first artist. Leaving it unchanged keeps every artist value, and changing it replaces all of
     * them, since setting a field only replaces its first value. A separate ARTISTS list would then name the old artists.
     */
    private fun Tag.replaceArtist(artist: String) {
        if (getFirst(FieldKey.ARTIST).trimEnd('\u0000') == artist) return
        try { deleteField(FieldKey.ARTISTS) } catch (_: UnsupportedOperationException) {} catch (_: org.jaudiotagger.tag.KeyNotFoundException) {}
        deleteField(FieldKey.ARTIST)
        if (artist.isNotEmpty()) setField(FieldKey.ARTIST, artist)
    }

    private fun Tag.setFieldOrDelete(key: FieldKey, value: String) = if (value.isEmpty()) deleteField(key) else setField(key, value)

    private suspend fun prepare(trackId: String, group: String, change: (Tag) -> Unit): LocalFileEdit = edits.withLock {
        withContext(Dispatchers.IO) {
            val track = requireNotNull(library.findTrack(trackId)) { "Track is missing" }
            val source = editableSource(track)
            val location = files.normalize(requireNotNull(files.sourceLocation(source)))
            require(files.exists(location)) { "The music file is missing" }
            val extension = files.name(location).substringAfterLast('.', "").lowercase()
            require(extension in localMusicExtensions) { "Unsupported music format" }
            Files.createDirectories(backups.toPath())
            val id = UUID.randomUUID().toString()
            val backup = backups.resolve("$id.$extension")
            val stagingDirectory = Files.createDirectories(files.stagingDirectory(location).toPath())
            val staged = Files.createTempFile(stagingDirectory, "edit-", ".$extension")
            var prepared = false
            try {
                files.image(location, backup)
                Files.copy(backup.toPath(), staged, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
                val audio = AudioFileIO.read(staged.toFile())
                val containerTag = audio.tagOrCreateAndSetDefault
                val tag = if (containerTag is WavTag) {
                    containerTag.syncToId3FromInfoIfEmpty()
                    if (containerTag.getID3Tag() == null) containerTag.setID3Tag(WavTag.createDefaultID3Tag())
                    containerTag.getID3Tag()
                } else containerTag
                change(tag)
                if (containerTag is WavTag) containerTag.syncToInfoFromId3Overwrite()
                audio.commit()
                AudioFileIO.read(staged.toFile())
                val result = LocalFileEdit(id, trackId, location, backup.path, files.contentHash(backup, location), files.contentHash(staged.toFile(), location), staged.toString(), now(), sourceId = source.id, providerId = files.providerId, group = group)
                store.put("file-edit:$id", "file-edits", result)
                prepared = true
                result
            } finally {
                if (!prepared) Files.deleteIfExists(staged)
            }
        }
    }

    // Hashes a file the way [like] was made: from the tags alone for copies that hold only the tags, otherwise from every byte.
    private fun sourceHash(location: String, like: String) = files.contentHash(location, whole = !files.holdsOnlyTags(like))
    private fun fileHash(file: File, location: String, like: String) = files.contentHash(file, location, whole = !files.holdsOnlyTags(like))

    private suspend fun replaceSafely(location: String, staged: File, original: File, originalHash: String, partial: Boolean) {
        check(original.isFile && fileHash(original, location, originalHash) == originalHash) { "The original backup is unavailable or damaged" }
        try { if (partial) files.replaceTags(location, staged, originalHash) else files.replace(location, staged, originalHash) } catch (error: IOException) {
            if (files.atomicWrites) throw error
            withContext(NonCancellable) {
                try {
                    if (!files.exists(location) || sourceHash(location, originalHash) != originalHash) {
                        val rollback = Files.createTempFile(Files.createDirectories(files.stagingDirectory(location).toPath()), "rollback-", ".part")
                        try {
                            Files.copy(original.toPath(), rollback, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
                            files.replace(location, rollback.toFile())
                        } finally { Files.deleteIfExists(rollback) }
                    }
                } catch (rollback: Exception) { error.addSuppressed(rollback) }
            }
            throw error
        }
    }
}
