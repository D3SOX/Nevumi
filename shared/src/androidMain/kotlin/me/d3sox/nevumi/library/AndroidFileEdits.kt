package me.d3sox.nevumi.library

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.provider.MediaStore
import android.content.ContentValues
import android.os.Bundle
import me.d3sox.nevumi.storage.MusicStore
import java.io.File
import java.io.FileNotFoundException
import me.d3sox.nevumi.artwork.ArtworkLibrary

class AndroidFileEdits(context: Context, store: MusicStore, library: MusicLibrary, backupDirectory: String,
    requestWriteAccess: suspend (Uri) -> Boolean = { false }, artwork: ArtworkLibrary? = null) : MusicFileEdits by
    LocalFileEdits(store, library, backupDirectory, files = AndroidFileEditAccess(context, File(backupDirectory, ".staging"), requestWriteAccess),
        localSources = AndroidLocalSources(context, library, artwork))

private class AndroidFileEditAccess(private val context: Context, private val staging: File,
    private val requestWriteAccess: suspend (Uri) -> Boolean) : FileEditAccess {
    private val resolver get() = context.contentResolver
    /** Runs [change], asking for permission to [action] the file when Android refuses it. */
    private suspend fun <T> withWriteAccess(uri: Uri, action: String, change: () -> T): T = try { change() } catch (_: SecurityException) {
        check(requestWriteAccess(uri)) { "Android did not grant permission to $action this file." }
        change()
    }
    private fun column(location: String, column: String): String =
        requireNotNull(resolver.query(Uri.parse(location), arrayOf(column), null, null, null)).use {
            check(it.moveToFirst()) { "The music file is missing" }
            it.getString(0)
        }
    override fun normalize(location: String) = location
    override fun name(location: String) = column(location, OpenableColumns.DISPLAY_NAME)
    override fun folder(location: String) = column(location, MediaStore.Audio.Media.RELATIVE_PATH)
    override fun exists(location: String): Boolean =
        try { resolver.openInputStream(Uri.parse(location))?.use { true } ?: false } catch (_: FileNotFoundException) { false }
    override fun open(location: String) = requireNotNull(resolver.openInputStream(Uri.parse(location))) { "The music file is missing" }
    override fun copy(location: String, destination: File) {
        open(location).use { input -> destination.outputStream().use { input.copyTo(it) } }
    }
    override fun stagingDirectory(location: String) = staging
    override suspend fun replace(location: String, staged: File, originalHash: String?) {
        val uri = Uri.parse(location)
        val descriptor = withWriteAccess(uri, "edit") { resolver.openFileDescriptor(uri, "rw") }
        requireNotNull(descriptor) { "The music file cannot be edited" }
        ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
            check(originalHash == null || contentHash(location) == originalHash) {
                "The music file changed while Android edit permission was pending. Review the file before applying this edit."
            }
            output.channel.truncate(0)
            output.channel.position(0)
            staged.inputStream().use { it.copyTo(output) }
            output.fd.sync()
        }
        resolver.notifyChange(uri, null)
    }
    override fun scanLocation(location: String) = location
    override fun renamedLocation(location: String, name: String) = location
    override suspend fun rename(location: String, name: String) {
        val uri = Uri.parse(location)
        requireNotNull(resolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Audio.Media._ID),
            "${MediaStore.Audio.Media.RELATIVE_PATH} = ? AND ${MediaStore.Audio.Media.DISPLAY_NAME} = ?",
            arrayOf(folder(location), name), null)).use { check(!it.moveToFirst()) { "A file with that name already exists" } }
        val values = ContentValues().apply { put(MediaStore.Audio.Media.DISPLAY_NAME, name) }
        val updated = withWriteAccess(uri, "rename") { resolver.update(uri, values, null, null) }
        check(updated == 1 && this.name(location) == name) { "The music file could not be renamed" }
    }
    private fun includeTrashed() = Bundle().apply {
        putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
    }
    override fun deleted(location: String): Boolean =
        requireNotNull(resolver.query(Uri.parse(location), arrayOf(MediaStore.Audio.Media.IS_TRASHED), includeTrashed(), null)).use {
            !it.moveToFirst() || it.getInt(0) == 1
        }
    override suspend fun delete(location: String) = setTrashed(location, true)
    override suspend fun restoreDeleted(location: String, original: File, name: String, folder: String,
        reserve: suspend (String) -> Unit): String {
        if (exists(location)) {
            reserve(location)
            setTrashed(location, false)
            return location
        }
        requireNotNull(resolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Audio.Media._ID),
            "${MediaStore.Audio.Media.RELATIVE_PATH} = ? AND ${MediaStore.Audio.Media.DISPLAY_NAME} = ?",
            arrayOf(folder, name), null)).use { check(!it.moveToFirst()) { "A file with the original name already exists" } }
        val uri = requireNotNull(resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, name)
            put(MediaStore.Audio.Media.RELATIVE_PATH, folder)
            put(MediaStore.Audio.Media.MIME_TYPE, when (name.substringAfterLast('.').lowercase()) {
                "mp3" -> "audio/mpeg"; "wav" -> "audio/wav"; "m4a" -> "audio/mp4"; else -> "audio/flac"
            })
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        })) { "The original music file cannot be restored" }
        reserve(uri.toString())
        val descriptor = requireNotNull(resolver.openFileDescriptor(uri, "rwt"))
        ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
            original.inputStream().use { it.copyTo(output) }; output.fd.sync()
        }
        completeRestoration(uri.toString())
        return uri.toString()
    }
    override suspend fun completeRestoration(location: String) {
        val uri = Uri.parse(location)
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.IS_PENDING, 0)
            put(MediaStore.Audio.Media.IS_TRASHED, 0)
        }
        val updated = withWriteAccess(uri, "restore") { resolver.update(uri, values, includeTrashed()) }
        check(updated == 1) { "The restored music file could not be published" }
    }
    private suspend fun setTrashed(location: String, value: Boolean) {
        val uri = Uri.parse(location)
        val values = ContentValues().apply { put(MediaStore.Audio.Media.IS_TRASHED, if (value) 1 else 0) }
        val updated = withWriteAccess(uri, "change") { resolver.update(uri, values, includeTrashed()) }
        check(updated == 1 && deleted(location) == value) { "The music file could not be ${if (value) "deleted" else "restored"}" }
        resolver.notifyChange(uri, null)
    }
}
