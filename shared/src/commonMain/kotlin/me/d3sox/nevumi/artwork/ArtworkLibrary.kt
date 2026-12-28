package me.d3sox.nevumi.artwork

import me.d3sox.nevumi.navidrome.NavidromeClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import kotlin.uuid.Uuid
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.channels.BufferOverflow

class ArtworkLibrary(private val directory: String) {
    private val mutableChanges = MutableSharedFlow<Pair<String, String?>>(extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST)
    internal val changes = mutableChanges.asSharedFlow()
    suspend fun fetch(trackId: String, client: NavidromeClient, coverId: String) = fetch(listOf(trackId), client, coverId)

    /** Downloads a cover once and stores it for every track that shares it, such as all songs of an album. */
    suspend fun fetch(trackIds: Collection<String>, client: NavidromeClient, coverId: String) {
        if (trackIds.isEmpty()) return
        val original = client.coverArt(coverId)
        storedPaths().writes.withLock { withContext(Dispatchers.IO) {
            val bytes = artworkPreview(original)
            trackIds.toSet().forEach { store(it, bytes) }
        } }
    }

    /**
     * Like [fetch], but skips tracks that already hold this server cover, and returns whether it downloaded the cover. Use it
     * only where cover IDs change with the image, as on Navidrome, so a library refresh downloads new or changed covers and an
     * interrupted refresh resumes where it stopped.
     *
     * A song whose image came from elsewhere, such as its file on this device, keeps that image: only its server cover ID is
     * noted, so the server's cover replaces it once that changes. Downloading it would fetch the same image again in most cases.
     */
    suspend fun fetchChanged(trackIds: Collection<String>, client: NavidromeClient, coverId: String): Boolean {
        val (missing, unnoted) = withCoverIds { paths, covers ->
            val outdated = trackIds.toSet().filter { id -> key(id).let { paths[it] == null || coverId !in covers[it].orEmpty() } }
            outdated.partition { id -> key(id).let { paths[it] == null || covers[it] != null } }
        }
        // An ID without the image's hash still changes when the server adds it, so it would not tell a changed cover.
        if (unnoted.isNotEmpty() && '_' in coverId) storedPaths().writes.withLock { withContext(Dispatchers.IO) {
            unnoted.forEach { noteCoverIds(it, setOf(coverId)) }
        } }
        if (missing.isEmpty()) return false
        val (original, versionedId) = client.versionedCoverArt(coverId)
        // Both IDs name this image: the server lists the versioned one once it has hashed the cover, and keeps listing the
        // requested one for covers it never hashes, such as disc covers served from the album's image.
        val ids = setOf(coverId, versionedId)
        storedPaths().writes.withLock { withContext(Dispatchers.IO) {
            val bytes = artworkPreview(original)
            missing.forEach {
                store(it, bytes)
                noteCoverIds(it, ids)
            }
        } }
        return true
    }

    private suspend fun noteCoverIds(trackId: String, ids: Set<String>) {
        FileSystem.SYSTEM.write(coverIdFile(trackId)) { writeUtf8(ids.joinToString("\n")) }
        coverIdsStored(key(trackId), ids)
    }

    /** Stores an image from elsewhere. The song's server cover ID stays, so a refresh downloads that cover only once it changes. Without [replace], an image the song already has stays. */
    suspend fun save(trackId: String, original: ByteArray, replace: Boolean = true) = storedPaths().writes.withLock { withContext(Dispatchers.IO) {
        if (replace || storedPath(trackId) == null) store(trackId, artworkPreview(original))
    } }

    private fun key(trackId: String) = trackId.encodeUtf8().sha256().hex()
    private fun coverIdFile(trackId: String) = directory.toPath() / "${key(trackId)}.cover"

    /**
     * Runs [lookup] on the stored paths, which are read once; later saves and removals keep the index current.
     * Concurrent fetches save while others look up, so every access to the map holds the index's lock.
     */
    private suspend fun <T> withIndex(lookup: (Map<String, String>) -> T): T {
        val index = storedPaths()
        // Loading moves and removes image files, so it holds the write lock like any other writer, which always takes it first.
        if (index.lock.withLock { index.paths == null }) index.writes.withLock {
            if (index.lock.withLock { index.paths == null }) {
                val paths = withContext(Dispatchers.IO) { loadIndex() }
                index.lock.withLock { index.paths = paths }
            }
        }
        return index.lock.withLock { lookup(requireNotNull(index.paths)) }
    }

    /**
     * Like [withIndex], along with the server cover IDs last seen for each song. They are read from disk once, on the
     * first refresh that needs them, instead of once per song and refresh; saves and removals keep them current.
     */
    private suspend fun <T> withCoverIds(lookup: (Map<String, String>, Map<String, Set<String>>) -> T): T {
        val index = storedPaths()
        withIndex { }
        if (index.lock.withLock { index.coverIds == null }) index.writes.withLock {
            if (index.lock.withLock { index.coverIds == null }) {
                val ids = withContext(Dispatchers.IO) { loadCoverIds() }
                index.lock.withLock { index.coverIds = ids }
            }
        }
        return index.lock.withLock { lookup(requireNotNull(index.paths), requireNotNull(index.coverIds)) }
    }

    private fun loadCoverIds(): HashMap<String, Set<String>> {
        val fs = FileSystem.SYSTEM
        val ids = HashMap<String, Set<String>>()
        for (file in fs.listOrNull(directory.toPath()).orEmpty()) {
            if (!file.name.endsWith(".cover")) continue
            // A file that cannot be read counts as no server cover, so the next refresh downloads it again.
            runCatching { fs.read(file) { readUtf8() } }.getOrNull()?.let { ids[file.name.removeSuffix(".cover")] = it.lines().toSet() }
        }
        return ids
    }

    /**
     * Reads every song's current image. Songs that share a cover share one `<hash>.image` file. Copies stored per song by
     * earlier versions (`<song>-<hash>.image`) move to the shared name, and images no song uses any more are deleted.
     */
    private fun loadIndex(): HashMap<String, String> {
        val fs = FileSystem.SYSTEM
        val root = directory.toPath()
        val names = fs.listOrNull(root)?.map { it.name }.orEmpty()
        val images = names.filterTo(HashSet()) { it.endsWith(".image") }
        val paths = HashMap<String, String>()
        val used = HashSet<String>()
        // Some covers, such as custom playlist covers, cannot be downloaded again, so nothing is swept after a failed read.
        var complete = true
        for (name in names) {
            if (!name.endsWith(".current")) continue
            val key = name.removeSuffix(".current")
            val hash = runCatching { fs.read(root / name) { readUtf8() } }.getOrNull()
            if (hash == null) { complete = false; continue }
            if (!hash.matches(hashPattern)) continue
            val shared = "$hash.image"
            val legacy = "$key-$hash.image"
            val moved = legacy !in images ||
                runCatching { if (shared in images) fs.delete(root / legacy) else fs.atomicMove(root / legacy, root / shared) }.isSuccess
                    .also { if (it) { images -= legacy; images += shared } }
            // A copy that could not move keeps serving its song under the old name.
            val current = if (moved) shared else legacy
            if (current in images) { paths[key] = (root / current).toString(); used += current }
        }
        if (complete) for (name in images) if (name !in used) runCatching { fs.delete(root / name) }
        return paths
    }

    private suspend fun indexed(key: String, path: String?) = storedPaths().let { index -> index.lock.withLock {
        index.paths?.let { if (path == null) it.remove(key) else it[key] = path }
    } }

    private suspend fun coverIdsStored(key: String, ids: Set<String>?) = storedPaths().let { index -> index.lock.withLock {
        index.coverIds?.let { if (ids == null) it.remove(key) else it[key] = ids }
    } }

    /** The index and write lock of this directory, shared by every library that stores covers there. */
    private suspend fun storedPaths(): StoredPaths = registry.withLock {
        indexes.getOrPut(directory.toPath().normalized().toString()) { StoredPaths() }
    }

    private suspend fun store(trackId: String, bytes: ByteArray) {
        val fs = FileSystem.SYSTEM
        val root = directory.toPath()
        fs.createDirectories(root)
        val key = key(trackId)
        val hash = bytes.toByteString().sha256().hex()
        // Named by content alone, so every song of an album points at one file and the memory cache decodes it once.
        val destination = root / "$hash.image"
        val index = root / "$key.current"
        val previous = storedPath(trackId)
        val temporary = root / "${Uuid.random()}.part"
        try {
            if (fs.metadataOrNull(destination)?.isRegularFile != true) {
                fs.write(temporary) { write(bytes) }
                fs.atomicMove(temporary, destination)
            }
            fs.write(temporary) { writeUtf8(hash) }
            fs.atomicMove(temporary, index)
            // Another song may still use a shared image, so only a per-song copy goes now; the next index load sweeps the rest.
            if (previous != null && previous != destination && previous.isLegacy()) fs.delete(previous, mustExist = false)
            indexed(key, destination.toString())
            mutableChanges.tryEmit(trackId to destination.toString())
        } finally { fs.delete(temporary, mustExist = false) }
    }

    suspend fun paths(trackIds: List<String>): Map<String, String> =
        withIndex { index -> trackIds.mapNotNull { id -> index[key(id)]?.let { id to it } }.toMap() }

    suspend fun path(trackId: String): String? = withIndex { it[key(trackId)] }

    /** The stored image according to the files on disk, for writers that must see other writers' changes. */
    private fun storedPath(trackId: String): Path? {
        val key = key(trackId)
        val fs = FileSystem.SYSTEM
        val root = directory.toPath()
        val index = root / "$key.current"
        if (fs.metadataOrNull(index)?.size != 64L) return null
        val hash = fs.read(index) { readUtf8() }
        if (!hash.matches(hashPattern)) return null
        return listOf(root / "$hash.image", root / "$key-$hash.image").firstOrNull { fs.metadataOrNull(it)?.isRegularFile == true }
    }

    private fun Path.isLegacy() = name.removeSuffix(".image").contains('-')

    suspend fun read(trackId: String): ByteArray? = withContext(Dispatchers.IO) {
        path(trackId)?.let { file -> FileSystem.SYSTEM.read(file.toPath()) { readByteArray() } }
    }

    suspend fun remove(trackId: String) = storedPaths().writes.withLock { withContext(Dispatchers.IO) {
        val previous = storedPath(trackId)
        FileSystem.SYSTEM.delete(coverIdFile(trackId), mustExist = false)
        coverIdsStored(key(trackId), null)
        FileSystem.SYSTEM.delete(directory.toPath() / "${key(trackId)}.current", mustExist = false)
        if (previous != null && previous.isLegacy()) FileSystem.SYSTEM.delete(previous, mustExist = false)
        indexed(key(trackId), null)
        mutableChanges.tryEmit(trackId to null)
    } }

    // The library asks for every song's cover after each refresh; one directory listing answers all of them.
    private class StoredPaths {
        /** Serializes saves and removals, so the index ends with the image the last write stored. */
        val writes = Mutex()
        val lock = Mutex()
        var paths: HashMap<String, String>? = null
        /** The server cover IDs last seen for each song, by song key, once a refresh has read them. */
        var coverIds: HashMap<String, Set<String>>? = null
    }

    private companion object {
        val hashPattern = Regex("[0-9a-f]{64}")
        val registry = Mutex()
        val indexes = HashMap<String, StoredPaths>()
    }
}
