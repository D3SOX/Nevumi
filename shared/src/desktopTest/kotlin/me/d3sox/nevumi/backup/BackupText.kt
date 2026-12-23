package me.d3sox.nevumi.backup

import okio.Buffer

/** Backups as text, for tests that look into them or write their own. */
internal fun backupFile(text: String) = BackupFile { Buffer().writeUtf8(text) }

internal suspend fun MusicBackup.export(appVersion: String = "", sections: Set<BackupSection> = BackupSection.entries.toSet()): String =
    Buffer().also { export(it, appVersion, sections) }.readUtf8()

internal suspend fun MusicBackup.sections(text: String): Set<BackupSection> = sections(backupFile(text))

internal suspend fun MusicBackup.restore(text: String, sections: Set<BackupSection> = BackupSection.entries.toSet()): RestoreSummary =
    restore(backupFile(text), sections)
