package me.d3sox.nevumi.library

import com.sun.nio.file.ExtendedWatchEventModifier
import me.d3sox.nevumi.system.DesktopSystem
import me.d3sox.nevumi.system.SystemNative
import me.d3sox.nevumi.system.systemService
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.StandardWatchEventKinds.ENTRY_DELETE
import java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
import java.nio.file.StandardWatchEventKinds.OVERFLOW
import java.util.concurrent.TimeUnit
import kotlin.io.path.isDirectory

/** Watches whole folder trees with one watch each, which Windows and macOS support and Linux does not. */
internal interface FolderTreeWatcher : AutoCloseable {
    /** Turns false when a root stopped being watched, such as one that was deleted and created again. */
    val complete: Boolean get() = true
    /** Waits up to [timeoutMs] and returns the changed paths. A root itself means that anything inside it may have changed. */
    fun poll(timeoutMs: Long): List<Path>
}

internal fun folderTreeWatcher(roots: List<Path>): FolderTreeWatcher =
    if (DesktopSystem.current == DesktopSystem.WINDOWS) WindowsFolderTreeWatcher(roots) else systemService { MacFolderTreeWatcher(roots) }

/** A watch per folder would keep Explorer from renaming or deleting any folder in the library. */
private class WindowsFolderTreeWatcher(roots: List<Path>) : FolderTreeWatcher {
    override var complete = true
        private set
    private val service = FileSystems.getDefault().newWatchService()

    init {
        for (root in roots) try { root.register(service, arrayOf(ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE), ExtendedWatchEventModifier.FILE_TREE) }
            // Some network drives cannot report changes. The other folders are still watched.
            catch (error: IOException) { System.err.println("Not watching $root for music changes: ${error.message}") }
    }

    override fun poll(timeoutMs: Long): List<Path> {
        val key = service.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: return emptyList()
        val root = key.watchable() as Path
        val changed = key.pollEvents().mapNotNull { event ->
            if (event.kind() == OVERFLOW) return@mapNotNull root
            val path = root.resolve(event.context() as Path)
            // A folder also counts as modified whenever a file inside it changes, which is reported on its own.
            path.takeUnless { event.kind() == ENTRY_MODIFY && it.isDirectory() }
        }
        if (!key.reset()) complete = false
        return changed
    }

    override fun close() = service.close()
}

/** Java polls every file on macOS, so this uses FSEvents. */
private class MacFolderTreeWatcher(roots: List<Path>) : FolderTreeWatcher {
    private val handle = SystemNative.openFolderWatch(roots.map { it.toString() }.toTypedArray())
    override fun poll(timeoutMs: Long): List<Path> = SystemNative.readFolderWatch(handle, timeoutMs).map(Path::of)
    override fun close() = SystemNative.closeFolderWatch(handle)
}
