package me.d3sox.nevumi.library

import kotlinx.serialization.Serializable

data class TagChanges(val title: String? = null, val artist: String? = null, val album: String? = null,
    val albumArtist: String? = null, val genres: List<String>? = null, val trackNumber: Int? = null, val discNumber: Int? = null,
    val year: Int? = null) {
    internal fun applyTo(metadata: TrackMetadata) = metadata.copy(title = title ?: metadata.title, artist = artist ?: metadata.artist,
        album = album ?: metadata.album, albumArtist = albumArtist ?: metadata.albumArtist, genres = genres ?: metadata.genres,
        trackNumber = trackNumber ?: metadata.trackNumber, discNumber = discNumber ?: metadata.discNumber,
        year = year ?: metadata.year,
        // Separately listed artists would contradict a rewritten artist tag; the next scan reads them again.
        artists = if (artist == null || artist == metadata.artist) metadata.artists else emptyList())
}

@Serializable
enum class FileEditOperation { CONTENT, RENAME, DELETE }

@Serializable
data class LocalFileEdit(val id: String, val trackId: String, val sourcePath: String, val backupPath: String,
    val originalHash: String, val editedHash: String, val stagedPath: String,
    val createdAt: Long,
    val applied: Boolean = false, val undone: Boolean = false, val writing: Boolean = false,
    val needsRecovery: Boolean = false, val recoveryHash: String? = null,
    val operation: FileEditOperation = FileEditOperation.CONTENT, val sourceId: String = "",
    val destinationPath: String = "", val originalName: String = "", val changedName: String = "",
    val originalFolder: String = "", val recoveryPath: String = "", val providerId: String = "local",
    /** Where a deletion moved the file, for a provider with its own trash; [backupPath] then holds only what undo compares. */
    val trashPath: String = "",
    /** Shared by every edit of one save, so that undo reverts all copies of a song together. */
    val group: String = "",
    /** The undo storage limit removed the backup of the song's other copy in [group], so undo restores only this one. */
    val otherBackupRemoved: Boolean = false,
    /** The location that still has to be scanned after the edit or its undo, because the scan failed or the app was closed. */
    val pendingScan: String = "")

/** Some songs of a bulk edit failed; [failures] holds what went wrong by song ID. */
class BulkEditException(saved: Int, val failures: Map<String, String>) :
    okio.IOException("$saved songs saved. ${failures.size} edits failed:\n${failures.values.joinToString("\n")}")

interface MusicFileEdits {
    suspend fun fileName(trackId: String): String
    suspend fun readTags(trackId: String): TrackMetadata
    suspend fun linkTracks(keepId: String, otherId: String): Track
    /** Links (keep, other) pairs in batches; pairs whose songs are gone or busy with a download or file edit are skipped. */
    suspend fun linkTracks(pairs: List<Pair<String, String>>): List<Track>
    suspend fun history(): List<LocalFileEdit>
    suspend fun trimHistory(maxAgeMs: Long, maxBytes: Long)
    /** Settles the file changes that a crash interrupted. Their scans are left to [repeatScans], so they can't hold up the other files. */
    suspend fun recover()
    /** Scans the files of settled edits whose scan is outstanding. One that fails again waits for the next time. */
    suspend fun repeatScans()
    suspend fun apply(editId: String): LocalFileEdit
    suspend fun discard(editId: String)
    suspend fun editTags(trackId: String, metadata: TrackMetadata, group: String = ""): LocalFileEdit
    /** Edits each song on its own; throws a [BulkEditException] once all are done if any failed. */
    suspend fun editTags(trackIds: List<String>, changes: TagChanges, group: String = ""): List<LocalFileEdit>
    suspend fun replaceArtwork(trackId: String, bytes: ByteArray, group: String = ""): LocalFileEdit
    suspend fun rename(trackId: String, name: String): LocalFileEdit
    suspend fun delete(trackId: String): LocalFileEdit
    suspend fun undo(editId: String)
    suspend fun restoreOriginal(editId: String)
}
