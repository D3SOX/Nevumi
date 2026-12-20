package me.d3sox.nevumi.baselineprofile

import android.Manifest
import android.content.ContentValues
import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.TagOptionSingleton
import java.io.File

const val PACKAGE = "me.d3sox.nevumi"
private const val SONGS = 600
private const val FOLDER = "Music/NevumiBaselineProfile/"

/**
 * Gives the app a library of [SONGS] songs the way a user would: tagged files in the device's music, the audio permission, and
 * a scan from the Local music settings. Runs before a collection, which resets the app's profile, so the scan stays out of it.
 */
fun seedDeviceLibrary(device: UiDevice) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val context = instrumentation.context
    val resolver = context.contentResolver
    // Songs an earlier installation added belong to no app now, so only the permission shows them.
    instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.READ_MEDIA_AUDIO)
    val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    val existing = resolver.query(collection, arrayOf(MediaStore.Audio.Media._ID), "${MediaStore.Audio.Media.RELATIVE_PATH} = ?",
        arrayOf(FOLDER), null)?.use { it.count } ?: 0
    if (existing != SONGS) {
        // Deleting songs this installation doesn't own would need the user's consent; the shell may.
        device.executeShellCommand("rm -rf /sdcard/$FOLDER")
        TagOptionSingleton.getInstance().isAndroid = true
        val file = File(context.cacheDir, "song.flac")
        repeat(SONGS) { index ->
            context.assets.open("song.flac").use { input -> file.outputStream().use { input.copyTo(it) } }
            AudioFileIO.read(file).apply {
                tagOrCreateAndSetDefault.apply {
                    setField(FieldKey.TITLE, "Song ${index.toString().padStart(3, '0')}")
                    // 30 artists with 2 albums of 10 songs each.
                    setField(FieldKey.ARTIST, "Artist ${(index / 20).toString().padStart(2, '0')}")
                    setField(FieldKey.ALBUM, "Album ${(index / 10).toString().padStart(2, '0')}")
                    setField(FieldKey.TRACK, (index % 10 + 1).toString())
                    setField(FieldKey.GENRE, listOf("Ambient", "Jazz", "Rock")[index / 10 % 3])
                }
                commit()
            }
            val uri = requireNotNull(resolver.insert(collection, ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, "Song ${index.toString().padStart(3, '0')}.flac")
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/flac")
                put(MediaStore.Audio.Media.RELATIVE_PATH, FOLDER)
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }))
            requireNotNull(resolver.openOutputStream(uri)).use { output -> file.inputStream().use { it.copyTo(output) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
        }
        file.delete()
    }
    device.executeShellCommand("pm grant $PACKAGE android.permission.READ_MEDIA_AUDIO")
    device.executeShellCommand("pm grant $PACKAGE android.permission.POST_NOTIFICATIONS")
    device.executeShellCommand("am start -W -n $PACKAGE/.MainActivity")
    device.wait(Until.findObject(By.desc("Settings")), 30_000).click()
    device.wait(Until.findObject(By.text("Local music")), 10_000).click()
    device.wait(Until.findObject(By.text("Scan music")), 10_000).click()
    check(device.wait(Until.hasObject(By.textStartsWith("Scan complete")), 300_000)) { "The music scan did not finish" }
    device.executeShellCommand("am force-stop $PACKAGE")
}
