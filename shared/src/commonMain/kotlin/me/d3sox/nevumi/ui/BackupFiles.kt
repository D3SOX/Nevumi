package me.d3sox.nevumi.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import me.d3sox.nevumi.backup.BackupFile
import okio.BufferedSink

/** Picks backup files, which are read and written as streams because years of listening history do not fit in memory as text. */
interface BackupFiles {
    /** The chosen file, or null when nothing was chosen. */
    suspend fun open(): BackupFile?
    /** Saves what [write] writes to the chosen file, which is only replaced once it is complete; false when nothing was chosen. */
    suspend fun save(name: String, write: suspend (BufferedSink) -> Unit): Boolean
}

internal val LocalBackupFiles = staticCompositionLocalOf<BackupFiles> { error("Backup files are unavailable") }
@Composable internal expect fun rememberBackupFiles(): BackupFiles
