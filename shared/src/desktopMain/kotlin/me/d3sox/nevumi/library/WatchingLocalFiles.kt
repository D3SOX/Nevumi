package me.d3sox.nevumi.library

import me.d3sox.nevumi.artwork.ArtworkLibrary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.retryWhen
import me.d3sox.nevumi.system.DesktopSystem
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.NoSuchFileException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardWatchEventKinds.*
import java.nio.file.WatchKey
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit

class WatchingLocalFiles(private val library: MusicLibrary, artwork: ArtworkLibrary? = null) : LocalSources {
    private val scanner = LocalFiles(library, artwork)
    override suspend fun roots(): List<String> = (scanner.roots() + library.localFolderRules().included).distinct()
    override suspend fun pendingRefreshLocations(): List<String> =
        (scanner.pendingRefreshLocations() + (roots() - scanner.roots().toSet())).distinct()
    override suspend fun scan(location: String, force: Boolean, onProgress: suspend (LocalScanProgress) -> Unit): List<Track> = scanner.scan(location, force, onProgress)
    override suspend fun scanSong(location: String): List<Track> = scanner.scanSong(location)

    /**
     * The folders to scan again: each one that had a music file or a subfolder change, emitted once its changes pause for
     * 300 ms (or after a second of steady writes). A cover, a sidecar or a partial download changes nothing in the library, so it
     * is ignored, and an unrelated change no longer rescans every library folder. While the system refuses to watch, such as when all
     * of its watchers are in use, the folders are compared with the library now and then instead.
     */
    override val changes: Flow<List<String>> = (if (DesktopSystem.current == DesktopSystem.LINUX) folderWatches else treeWatches)
        .retryWhen { error, _ ->
            System.err.println("Watching for music changes failed: ${error.message}")
            delay(RETRY_MS)
            val changed = try { pendingRefreshLocations() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { emptyList() }
            if (changed.isNotEmpty()) emit(changed)
            failed = true
            true
        }.flowOn(Dispatchers.IO)

    /** Whether watching failed before, so that new watches have to look for what changed without them. */
    @Volatile private var failed = false

    private val folderWatches: Flow<List<String>> get() = flow {
        FileSystems.getDefault().newWatchService().use { watcher ->
            val directories = mutableMapOf<Path, WatchKey>()
            // Folders that cannot be watched, such as an unreadable lost+found or any past the inotify watch limit, are skipped
            // and reported once, rather than stopping the watcher or being retried every second.
            val unwatchable = mutableSetOf<Path>()
            fun skip(path: Path, error: IOException) {
                if (unwatchable.add(path)) System.err.println("Not watching $path for music changes: ${error.message}")
            }
            fun registerTree(root: Path): Boolean {
                if (!Files.isDirectory(root)) return false
                var added = false
                // Scans follow linked folders, so the watcher does too.
                Files.walkFileTree(root, setOf(FileVisitOption.FOLLOW_LINKS), Int.MAX_VALUE, object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(directory: Path, attributes: BasicFileAttributes): FileVisitResult {
                        // Tag edits stage their files here, so watching it would rescan for every edit.
                        if (directory.fileName?.toString() == ".nevumi-edits") return FileVisitResult.SKIP_SUBTREE
                        if (directory !in directories && directory !in unwatchable) try {
                            directories[directory] = directory.register(watcher, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE)
                            added = true
                        } catch (error: IOException) { skip(directory, error) }
                        return FileVisitResult.CONTINUE
                    }
                    override fun visitFileFailed(file: Path, error: IOException): FileVisitResult {
                        // A file removed while the folder is read is no failure.
                        if (error !is NoSuchFileException) skip(file, error)
                        return FileVisitResult.CONTINUE
                    }
                    // A folder that fails while its entries are listed keeps its watch on what was read, instead of ending the walk.
                    override fun postVisitDirectory(directory: Path, error: IOException?): FileVisitResult {
                        if (error != null && error !is NoSuchFileException) skip(directory, error)
                        return FileVisitResult.CONTINUE
                    }
                })
                return added
            }
            var watched = emptyList<Path>()
            var started = failed
            val pending = LinkedHashSet<Path>()
            var pendingSince = 0L
            suspend fun flush() {
                val folders = foldersToScan(pending, watched)
                pending.clear()
                if (folders.isNotEmpty()) emit(folders)
            }
            while (currentCoroutineContext().isActive) {
                val roots = roots().map { Path.of(it) }
                if (roots != watched) {
                    // A folder removed from the library stops being watched instead of rescanning on every change.
                    directories.entries.removeAll { (directory, key) -> roots.none { directory.startsWith(it) }.also { if (it) key.cancel() } }
                    unwatchable.removeAll { path -> roots.none { path.startsWith(it) } }
                    watched = roots
                }
                val added = roots.filter { it !in directories && it !in unwatchable && registerTree(it) }
                // At startup the controller scans what changed while the app was closed; a folder added later, or watched again after
                // a failure, may have changed before its watch existed.
                if (started && added.isNotEmpty()) {
                    val changed = scanner.pendingRefreshLocations().toSet()
                    pending.addAll(added.filter { it.toString() in changed })
                }
                started = true
                val now = System.currentTimeMillis()
                if (pending.isNotEmpty() && pendingSince == 0L) pendingSince = now
                val key = watcher.poll(if (pending.isEmpty()) 1_000 else 300, TimeUnit.MILLISECONDS)
                if (key == null || pending.isNotEmpty() && now - pendingSince >= 1_000) {
                    flush(); pendingSince = 0L
                    if (key == null) continue
                }
                val directory = key.watchable() as? Path
                for (event in key.pollEvents()) {
                    if (directory == null) continue
                    // Lost events can hide anything, including new subfolders, so every library folder is walked and scanned.
                    if (event.kind() == OVERFLOW) { roots.forEach { registerTree(it) }; pending.addAll(roots); continue }
                    val name = event.context() as? Path ?: continue
                    val path = directory.resolve(name)
                    val folder = Files.isDirectory(path)
                    val removedFolder = event.kind() == ENTRY_DELETE && path in directories
                    // A renamed folder keeps its watches, which still report the old path; dropping them lets the new name register afresh.
                    // A move seen at its destination first already mapped the new path to the old watch, so that alias registers again too.
                    if (removedFolder) {
                        val dropped = directories.filterKeys { it.startsWith(path) }.values.toSet()
                        dropped.forEach { it.cancel() }
                        val aliases = directories.filterValues { it in dropped }.keys.filterNot { it.startsWith(path) }
                        directories.values.removeAll(dropped)
                        aliases.forEach { registerTree(it) }
                    }
                    if (event.kind() == ENTRY_CREATE && folder) registerTree(path)
                    if (affectsLibrary(name.toString()) || folder || removedFolder) pending.add(directory)
                }
                // A deleted folder takes its subfolders' watches with it.
                if (!key.reset()) directories.entries.removeAll { (path, watch) ->
                    watch == key || directory != null && path.startsWith(directory) && !Files.isDirectory(path)
                }
            }
        }
    }

    private val treeWatches: Flow<List<String>> get() = flow {
        var watched = emptyList<Path>()
        var watcher: FolderTreeWatcher? = null
        var started = failed
        val pending = LinkedHashSet<Path>()
        var pendingSince = 0L
        try {
            while (currentCoroutineContext().isActive) {
                // A library folder on a disconnected drive is watched once it returns.
                val chosen = roots().map { Path.of(it) }
                val roots = chosen.filter { Files.isDirectory(it) }
                if (roots != watched || watcher?.complete == false) {
                    watcher?.close()
                    watcher = if (roots.isEmpty()) null else try { folderTreeWatcher(roots) }
                        catch (error: IllegalStateException) { System.err.println("Not watching for music changes: ${error.message}"); null }
                    // At startup the controller scans what changed while the app was closed. A folder added later may have changed before its
                    // watch existed, and one that was watched before while the watch was replaced.
                    if (started) pending.addAll(scanner.pendingRefreshLocations().map { Path.of(it) }.filter { it in roots })
                    // A vanished library folder is scanned as it was, which marks its songs unavailable. One that was removed from the
                    // library must not be, since a scan would add it again.
                    pending.addAll(watched.filter { it in chosen && it !in roots })
                    watched = roots
                }
                started = true
                val now = System.currentTimeMillis()
                if (pending.isNotEmpty() && pendingSince == 0L) pendingSince = now
                val changed = watcher?.poll(if (pending.isEmpty()) 1_000 else 300) ?: emptyList<Path>().also { delay(1_000) }
                if (changed.isEmpty() || pending.isNotEmpty() && now - pendingSince >= 1_000) {
                    val folders = foldersToScan(pending, watched)
                    pending.clear()
                    pendingSince = 0L
                    if (folders.isNotEmpty()) emit(folders)
                }
                for (path in changed) when {
                    path in watched -> pending.add(path)
                    // Tag edits stage their files here, so a scan would follow every edit.
                    path.any { it.toString() == ".nevumi-edits" } -> Unit
                    affectsLibrary(path.fileName.toString()) || Files.isDirectory(path) || heldSongs(path) -> pending.add(path.parent)
                }
            }
        } finally { watcher?.close() }
    }

    /** Whether [path] vanished and was a folder with songs. The systems do not tell whether a deleted path was a folder. */
    private suspend fun heldSongs(path: Path): Boolean = !Files.exists(path) && library.tracks().any { track ->
        track.sources.any { it.kind == SourceKind.LOCAL && it.available && it.location.startsWith(path.toString() + path.fileSystem.separator) }
    }

    /** A new or changed cover image changes the artwork of the folder's songs without embedded artwork. */
    private fun affectsLibrary(name: String) = name.substringAfterLast('.', "").lowercase() in localMusicExtensions || isFolderCoverName(name)

    private fun foldersToScan(pending: Set<Path>, watched: List<Path>): List<String> {
        // A folder deleted since its change is scanned through its nearest remaining parent inside the library, which notices
        // its songs left; a vanished library folder itself is scanned as it was, which marks its songs unavailable.
        fun remaining(path: Path): Path {
            val root = watched.filter { path.startsWith(it) }.minByOrNull { it.nameCount } ?: return path
            return generateSequence(path) { it.parent }.takeWhile { it.startsWith(root) }.firstOrNull { Files.isDirectory(it) } ?: path
        }
        // A folder inside another pending one is covered by that folder's scan.
        return pending.map(::remaining).distinct().sortedBy { it.nameCount }.fold(mutableListOf<Path>()) { kept, path ->
            kept.apply { if (none { path.startsWith(it) }) add(path) }
        }.map { it.toString() }
    }

    private companion object { const val RETRY_MS = 30_000L }
}
