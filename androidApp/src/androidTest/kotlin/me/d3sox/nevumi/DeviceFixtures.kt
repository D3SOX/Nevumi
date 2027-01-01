package me.d3sox.nevumi

import android.Manifest
import android.app.Instrumentation
import android.content.ComponentName
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Runs an adb shell command and returns its output. */
internal fun Instrumentation.shell(command: String): String =
    ParcelFileDescriptor.AutoCloseInputStream(uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText() }

internal fun Instrumentation.awaitMediaStoreIdle() {
    // Data-clear broadcasts and file publishing both update MediaStore asynchronously.
    for ((command, completed) in listOf(
        "am wait-for-broadcast-idle" to "All broadcast queues are idle!",
        "content call --uri content://media --method wait_for_idle" to "Result:"
    )) {
        val output = shell(command)
        check(completed in output) { output }
    }
}

internal fun Instrumentation.grantAudioPermission() {
    val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
    shell("pm grant ${targetContext.packageName} $permission")
}

/** Adds the [asset] to the [folder] of Android's media library. */
internal fun Instrumentation.addDeviceSong(asset: String, folder: String, name: String = asset): Uri {
    val resolver = targetContext.contentResolver
    val uri = requireNotNull(resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
        put(MediaStore.Audio.Media.DISPLAY_NAME, name)
        put(MediaStore.Audio.Media.RELATIVE_PATH, folder)
        put(MediaStore.Audio.Media.IS_PENDING, 1)
    }))
    context.assets.open(asset).use { input -> requireNotNull(resolver.openOutputStream(uri)).use(input::copyTo) }
    resolver.update(uri, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
    return uri
}

/** Copies the [asset] to a new file in the app's cache. */
internal fun Instrumentation.fixtureFile(asset: String): File =
    File(targetContext.cacheDir, "${UUID.randomUUID()}-$asset").also { file ->
        context.assets.open(asset).use { input -> file.outputStream().use(input::copyTo) }
    }

/** How long a keyboard that is not running yet may take to appear. On a busy CI emulator it took almost five seconds. */
internal const val KEYBOARD_TIMEOUT_MS = 15_000L

/** Deletes a song of the test. Android can refuse that to the app after it renamed the file and undid it, so then the shell does it. */
internal fun Instrumentation.deleteDeviceSong(uri: Uri) {
    try { targetContext.contentResolver.delete(uri, null, null) }
    catch (_: SecurityException) { shell("content delete --uri $uri") }
}

internal fun Instrumentation.connectMediaController(): MediaController {
    lateinit var connection: ListenableFuture<MediaController>
    runOnMainSync { connection = MediaController.Builder(targetContext,
        SessionToken(targetContext, ComponentName(targetContext, PlaybackService::class.java))).buildAsync() }
    return connection.get(10, TimeUnit.SECONDS)
}
