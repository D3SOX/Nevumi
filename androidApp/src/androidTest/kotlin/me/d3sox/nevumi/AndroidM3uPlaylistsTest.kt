package me.d3sox.nevumi

import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.d3sox.nevumi.library.AndroidLocalSources
import me.d3sox.nevumi.library.SourceResolver
import me.d3sox.nevumi.playlists.M3uPlaylists
import me.d3sox.nevumi.playlists.Playlists
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AndroidM3uPlaylistsTest {
    @Test
    fun anM3uFilePathResolvesToTheIndexedDeviceSongAndKeepsItsPlaybackUri() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as MusicApplication
        val resolver = app.contentResolver
        val uri = instrumentation.addDeviceSong("fixture.flac", "Music/Nevumi-m3u-${UUID.randomUUID()}")
        try {
            val path = requireNotNull(resolver.query(uri, arrayOf(MediaStore.Audio.Media.DATA), null, null, null)).use {
                check(it.moveToFirst()); it.getString(0)
            }
            val library = app.controller.library
            val song = AndroidLocalSources(app, library).scan(uri.toString()).single()
            val files = M3uPlaylists(library, Playlists(app.store))
            val imported = files.import("Device songs", "#EXTM3U\n$path\n")
            assertEquals(listOf(song.id), imported.playlist.trackIds)
            assertTrue(path in files.export(imported.playlist.id))
            assertEquals(uri.toString(), SourceResolver.resolve(library.findTrack(song.id)!!.sources)!!.location)
        } finally { resolver.delete(uri, null, null) }
    }
}
