package me.d3sox.nevumi.ui

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.d3sox.nevumi.system.DesktopSystem
import me.d3sox.nevumi.system.SystemNative
import okio.BufferedSink
import okio.buffer
import okio.sink
import java.awt.EventQueue
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** The files a dialog offers: [name] describes them, and their [extensions] match in any case. */
internal class FileTypes(val name: String, vararg val extensions: String)

/** The system's own file dialogs, including their overwrite confirmation. */
internal interface DesktopFileChooser {
    /** Returns the chosen file, or null when the user cancels. [saveName] asks where to save a file with that name. */
    suspend fun choose(title: String, directory: Boolean = false, types: FileTypes? = null, saveName: String? = null): File?

    /** Writes [text] to a file the user chooses, replacing it whole; false when the user cancels. */
    suspend fun save(title: String, types: FileTypes, name: String, text: String): Boolean = save(title, types, name, text.toByteArray())

    /** Writes [content] to a file the user chooses, replacing it whole; false when the user cancels. */
    suspend fun save(title: String, types: FileTypes, name: String, content: ByteArray): Boolean = save(title, types, name) { it.write(content) }

    /** Saves what [write] writes to a file the user chooses, replacing it whole once it is complete; false when the user cancels. */
    suspend fun save(title: String, types: FileTypes, name: String, write: suspend (BufferedSink) -> Unit): Boolean {
        val file = choose(title, types = types, saveName = name) ?: return false
        withContext(Dispatchers.IO) {
            val temporary = Files.createTempFile(file.absoluteFile.parentFile.toPath(), ".nevumi-", ".tmp")
            try {
                temporary.sink().buffer().use { write(it) }
                // Some network and FUSE file systems cannot replace a file atomically; a plain replace still keeps the export whole.
                try { Files.move(temporary, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
                catch (_: AtomicMoveNotSupportedException) { Files.move(temporary, file.toPath(), StandardCopyOption.REPLACE_EXISTING) }
            } finally { Files.deleteIfExists(temporary) }
        }
        return true
    }
}

/** [address] overrides the session bus of the Linux portal in tests. */
internal fun desktopFileChooser(address: String? = null): DesktopFileChooser = when (DesktopSystem.current) {
    DesktopSystem.LINUX -> PortalFileChooser(address)
    DesktopSystem.WINDOWS -> WindowsFileChooser
    DesktopSystem.MACOS -> MacFileChooser
}

/** AWT's file dialogs cannot choose folders or filter types on Windows. */
private object WindowsFileChooser : DesktopFileChooser {
    override suspend fun choose(title: String, directory: Boolean, types: FileTypes?, saveName: String?): File? = withContext(Dispatchers.IO) {
        SystemNative.chooseFile(title, directory, types?.name, types?.extensions?.joinToString(";") { "*.$it" }, saveName)?.let(::File)
    }
}

/** AWT shows macOS's native panels. */
private object MacFileChooser : DesktopFileChooser {
    override suspend fun choose(title: String, directory: Boolean, types: FileTypes?, saveName: String?): File? = withContext(Dispatchers.IO) {
        var chosen: File? = null
        // The property is read while the dialog opens. The event thread keeps dispatching while a modal dialog is shown.
        EventQueue.invokeAndWait {
            if (directory) System.setProperty(FOLDERS, "true")
            try {
                chosen = if (saveName != null) chooseTarget(title, types, saveName) else show(title, FileDialog.LOAD) {
                    if (types != null) setFilenameFilter { _, name -> name.substringAfterLast('.').lowercase() in types.extensions }
                }
            } finally { System.clearProperty(FOLDERS) }
        }
        chosen
    }

    /**
     * macOS keeps a name typed without an extension, which opening would not offer again. It only asked about replacing
     * that exact name, so when the complete one exists, the panel opens again with it.
     */
    private fun chooseTarget(title: String, types: FileTypes?, name: String, folder: String? = null): File? {
        val typed = show(title, FileDialog.SAVE) { file = name; directory = folder } ?: return null
        if (types == null || typed.extension.lowercase() in types.extensions) return typed
        val complete = File("$typed.${types.extensions.first()}")
        return if (complete.exists()) chooseTarget(title, types, complete.name, complete.parent) else complete
    }

    private fun show(title: String, mode: Int, configure: FileDialog.() -> Unit): File? {
        val dialog = FileDialog(Frame.getFrames().firstOrNull { it.isActive }, title, mode).apply(configure)
        dialog.isVisible = true
        return dialog.file?.let { File(dialog.directory, it) }.also { dialog.dispose() }
    }

    private const val FOLDERS = "apple.awt.fileDialogForDirectories"
}
