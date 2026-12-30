package me.d3sox.nevumi.library

import me.d3sox.nevumi.testing.*
import me.d3sox.nevumi.storage.openMusicStore
import me.d3sox.nevumi.system.DesktopSystem
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

class LocalFilesTest {
    @Test
    fun theWatcherScansOnlyTheChangedFolderAndFollowsARenamedOne() = withLibrary {
        org.junit.Assume.assumeTrue("SystemServicesTest covers the other systems", DesktopSystem.current == DesktopSystem.LINUX)
        val fixture = testAssets.resolve("fixture.flac")
        val emitted = kotlinx.coroutines.channels.Channel<List<String>>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        var watcher: kotlinx.coroutines.Job? = null
        try {
            val music = Files.createDirectory(directory.resolve("music"))
            val album = Files.createDirectories(music.resolve("Album"))
            val other = Files.createDirectories(music.resolve("Other"))
            Files.copy(fixture, album.resolve("first.flac"))
            val scanner = WatchingLocalFiles(library)
            scanner.scan(music.toString())
            watcher = launch(kotlinx.coroutines.Dispatchers.IO) { scanner.changes.collect { emitted.send(it) } }
            suspend fun next() = kotlinx.coroutines.withTimeout(10_000) { emitted.receive() }
            // The watch exists once a change in a subfolder reaches the flow; a non-music file there is ignored.
            Files.writeString(other.resolve("cover.txt"), "ignored")
            kotlinx.coroutines.withTimeout(10_000) {
                while (true) {
                    Files.copy(fixture, other.resolve("probe.flac"), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    val folders = kotlinx.coroutines.withTimeoutOrNull(1_500) { emitted.receive() } ?: continue
                    assertEquals(listOf(other.toString()), folders)
                    break
                }
            }
            val renamed = Files.move(album, music.resolve("Renamed"))
            next().forEach { scanner.scan(it) }
            Files.copy(fixture, renamed.resolve("second.flac"))
            val folders = next()
            assertEquals(listOf(renamed.toString()), folders)
            folders.forEach { scanner.scan(it) }
            assertEquals(setOf(renamed.resolve("first.flac").toString(), renamed.resolve("second.flac").toString()),
                library.tracks().flatMap { it.sources }.filter { it.available && it.location.contains("Renamed") }.map { it.location }.toSet())
            // A cover image also changes the folder's songs.
            Files.writeString(renamed.resolve("Cover.jpg"), "image")
            assertEquals(listOf(renamed.toString()), next())
        } finally { watcher?.cancelAndJoin() }
    }

    @Test
    fun configuredFoldersCanBeScannedWithoutASeparateImportPicker() = withLibrary {
        val music = Files.createDirectory(directory.resolve("music"))
        Files.copy(testAssets.resolve("fixture.flac"), music.resolve("song.flac"))
        me.d3sox.nevumi.settings.MusicPreferences(store).update { it.copy(includeFolders = listOf(music.toString())) }
        val scanner = WatchingLocalFiles(library)
        assertEquals(listOf(music.toString()), scanner.roots())
        assertEquals(listOf(music.toString()), scanner.pendingRefreshLocations())
        assertEquals("Northern Light", scanner.scan(scanner.roots().single()).single().metadata.title)
    }

    @Test
    fun scanningReportsProgressWhileNewSongsAreAlreadyAvailable() = withLibrary {
        val music = Files.createDirectory(directory.resolve("music"))
        val fixture = northernLight
        Files.copy(fixture, music.resolve("first.flac")); Files.copy(fixture, music.resolve("second.flac"))
        val progress = mutableListOf<LocalScanProgress>()
        LocalFiles(library).scan(music.toString(), onProgress = {
            progress += it
            if (it.processed == 1) assertEquals(1, library.tracks().size)
        })
        assertEquals(LocalScanProgress(0, 2), progress.firstOrNull())
        kotlin.test.assertTrue(LocalScanProgress(1, 2) in progress)
        assertEquals(LocalScanProgress(2, 2), progress.lastOrNull())
    }

    @Test
    fun rescanningUnchangedMusicKeepsItsCachedCoverAcrossScannerRestart() = withLibrary {
        val fixture = northernLight
        val audio = Files.copy(fixture, directory.resolve("song.flac")).toFile()
        val png = directory.resolve("cover.png").toFile()
        javax.imageio.ImageIO.write(java.awt.image.BufferedImage(32, 32, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", png)
        org.jaudiotagger.audio.AudioFileIO.read(audio).also {
            it.tag.setField(org.jaudiotagger.tag.images.ArtworkFactory.createArtworkFromFile(png)); it.commit()
        }
        val covers = me.d3sox.nevumi.artwork.ArtworkLibrary(directory.resolve("artwork").toString())
        val first = LocalFiles(library, covers).scan(audio.path).single()
        val cached = Path.of(requireNotNull(covers.path(first.id)))
        Files.setLastModifiedTime(cached, java.nio.file.attribute.FileTime.fromMillis(1_000))
        library.setFavorite(first.id, true)
        val again = LocalFiles(library, covers).scan(audio.path).single()
        assertEquals(first.id, again.id)
        assertEquals(true, again.favorite)
        assertEquals(1_000L, Files.getLastModifiedTime(cached).toMillis(), "An unchanged scan must reuse the indexed cover")
    }

    @Test
    fun includeAndExcludeFoldersApplyToSubfoldersAndCanBeReversedWithoutLosingFavorites() = withLibrary {
        val music = Files.createDirectory(directory.resolve("music"))
        val selected = Files.createDirectory(music.resolve("selected"))
        val excluded = Files.createDirectory(selected.resolve("podcasts"))
        val sibling = Files.createDirectory(selected.resolve("podcasts-music"))
        val elsewhere = Files.createDirectory(music.resolve("elsewhere"))
        val fixture = northernLight
        listOf(selected, excluded, sibling, elsewhere).forEach { Files.copy(fixture, it.resolve("song.flac")) }
        val scanner = LocalFiles(library)
        val original = scanner.scan(music.toString())
        val excludedTrack = original.single { it.metadata.folder == excluded.toString() }
        library.setFavorite(excludedTrack.id, true)
        val preferences = me.d3sox.nevumi.settings.MusicPreferences(store)
        preferences.update { it.copy(includeFolders = listOf(selected.toString()), excludeFolders = listOf(excluded.toString())) }
        assertEquals(setOf(selected.toString(), sibling.toString()), scanner.scan(music.toString()).map { it.metadata.folder }.toSet())
        assertEquals(false, library.findTrack(excludedTrack.id)!!.sources.single().available)
        preferences.update { it.copy(includeFolders = emptyList(), excludeFolders = emptyList()) }
        assertEquals(original.map { it.id }.toSet(), scanner.scan(music.toString()).map { it.id }.toSet())
        assertEquals(true, library.findTrack(excludedTrack.id)!!.favorite)
        assertEquals(true, library.findTrack(excludedTrack.id)!!.sources.single().available)
    }

    @Test
    fun recentlyAddedUsesTheFilesModificationTimeAndUpdatesOnRescan() = withLibrary {
        val music = Files.createDirectory(directory.resolve("music"))
        val fixture = northernLight
        val newest = Files.copy(fixture, music.resolve("a-newest.flac"))
        val oldest = Files.copy(fixture, music.resolve("z-oldest.flac"))
        Files.setLastModifiedTime(newest, java.nio.file.attribute.FileTime.fromMillis(2_000))
        Files.setLastModifiedTime(oldest, java.nio.file.attribute.FileTime.fromMillis(1_000))
        val scanner = LocalFiles(library)
        scanner.scan(music.toString())
        assertEquals(listOf(newest.toString(), oldest.toString()), filterTracks(library.tracks(), LibraryQuery(sort = LibrarySort.RECENT)).map { it.sources.single().location })
        Files.setLastModifiedTime(oldest, java.nio.file.attribute.FileTime.fromMillis(3_000))
        scanner.scan(music.toString())
        assertEquals(listOf(oldest.toString(), newest.toString()), filterTracks(library.tracks(), LibraryQuery(sort = LibrarySort.RECENT)).map { it.sources.single().location })
    }

    @Test
    fun scansAndTheTagEditorReadTheSameLength() = withLibrary {
        val file = directory.resolve("song.flac")
        val writer = ProcessBuilder("ffmpeg", "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i", "sine=duration=2.7",
            "-metadata", "artist=Fixture Artist", "-metadata", "title=Short", file.toString())
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        check(writer.waitFor() == 0)
        val track = LocalFiles(library).scan(file.toString()).single()
        val tags = LocalFileEdits(store, library, directory.resolve("edits").toString()).readTags(track.id)
        assertEquals(2_700L, track.metadata.durationMs)
        assertEquals(track.metadata.durationMs, tags.durationMs)
        // The library files the song under its artist, while the editor shows that the file has no album artist.
        assertEquals("Fixture Artist", track.metadata.albumArtist)
        assertEquals("", tags.albumArtist)
    }

    @Test
    fun musicBrainzTagsLinkARealLocalFileToItsIdentifiedServerCopy() = withLibrary {
        val file = directory.resolve("song.flac")
        Files.copy(northernLight, file)
        val audio = org.jaudiotagger.audio.AudioFileIO.read(file.toFile())
        audio.tag.setField(org.jaudiotagger.tag.FieldKey.MUSICBRAINZ_TRACK_ID, "189002e7-3285-4e2e-92a3-7f6c30d407a2")
        audio.tag.setField(org.jaudiotagger.tag.FieldKey.MUSICBRAINZ_RELEASEID, "6e1d48f7-717c-416e-af35-5d2454a13af2")
        audio.commit()
        val server = library.importTrack(TrackMetadata("Northern Light", "Fixture Artist", "Fixture Album", 3_000,
            trackNumber = 1, recordingId = "189002e7-3285-4e2e-92a3-7f6c30d407a2", releaseId = "6e1d48f7-717c-416e-af35-5d2454a13af2"),
            TrackSource("server:fixture:song", SourceKind.SERVER, "song"))
        library.setFavorite(server.id, true)
        val local = LocalFiles(library).scan(file.toString()).single()
        assertEquals(server.id, local.id)
        assertEquals(1, library.tracks().size)
        assertEquals(true, local.favorite)
        assertEquals(setOf(SourceKind.LOCAL, SourceKind.SERVER), local.sources.map { it.kind }.toSet())
        val tags = LocalFileEdits(store, library, directory.resolve("edits").toString()).readTags(local.id)
        assertEquals("189002e7-3285-4e2e-92a3-7f6c30d407a2", tags.recordingId)
        assertEquals("6e1d48f7-717c-416e-af35-5d2454a13af2", tags.releaseId)
    }

    @Test
    fun aLinkBackToAParentFolderIsScannedOnce() = withLibrary {
        val music = Files.createDirectory(directory.resolve("music"))
        val link = music.resolve("again")
        try {
            Files.copy(testAssets.resolve("fixture.flac"),
                music.resolve("song.flac"))
            Files.createSymbolicLink(link, music)
            assertEquals(1, LocalFiles(library).scan(music.toString()).size)
        } finally { Files.deleteIfExists(link) }
    }

    @Test
    fun aMusicFolderThatMovedBehindALinkDoesNotKeepItsOldSongs() = withLibrary {
        val music = Files.createDirectory(directory.resolve("music"))
        Files.copy(testAssets.resolve("fixture.flac"), music.resolve("song.flac"))
        val scanner = LocalFiles(library)
        val before = scanner.scan(music.toString()).single().sources.single()
        val moved = Files.move(music, directory.resolve("moved"))
        Files.createSymbolicLink(music, moved)
        Files.delete(moved.resolve("song.flac"))
        assertEquals(listOf(music.toString()), scanner.pendingRefreshLocations())
        scanner.scan(music.toString())
        assertEquals(false, library.tracks().flatMap { it.sources }.single { it.id == before.id }.available)
    }

    @Test
    fun rescanningAFolderMarksDeletedAudioUnavailableAndKeepsItsFavorite() = withLibrary {
        val music = Files.createDirectory(directory.resolve("music"))
        val file = music.resolve("Northern Light.flac")
        Files.copy(northernLight, file)
        val scanner = LocalFiles(library)
        val original = scanner.scan(music.toString()).single()
        library.setFavorite(original.id, true)
        Files.delete(file)
        scanner.scan(music.toString())
        val missing = library.findTrack(original.id)!!
        assertEquals(null, SourceResolver.resolve(missing.sources, online = false))
        assertEquals(true, missing.favorite)
        assertEquals("Northern Light", missing.metadata.title)
    }

    @Test
    fun aCorruptAudioFileDoesNotPreventTheRestOfAFolderFromBeingImported() = withLibrary {
        val music = Files.createDirectory(directory.resolve("music"))
        Files.writeString(music.resolve("01 unreadable.flac"), "This is not an audio file")
        Files.copy(northernLight, music.resolve("02 valid.flac"))
        val imported = LocalFiles(library).scan(music.toString())
        assertEquals(listOf("Northern Light"), imported.map { it.metadata.title })
        assertEquals(listOf("Northern Light"), library.tracks().map { it.metadata.title })
    }

    @Test
    fun aRelativeAudioFileCanBeImportedWithItsActualFolder() = withLibrary {
        val audio = Files.createTempFile(Path.of("."), "nevumi-relative-", ".flac")
        try {
            Files.copy(northernLight, audio,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            LocalFiles(library).scan(audio.fileName.toString())
            val track = library.tracks().single()
            assertEquals("Northern Light", track.metadata.title)
            assertEquals(Path.of(".").toRealPath().toString(), track.metadata.folder)
            assertEquals(audio.toRealPath().toString(), track.sources.single().location)
        } finally { Files.deleteIfExists(audio) }
    }

    @Test
    fun aLocalFolderAddsMp3WavAndFlacWithTheirEmbeddedMetadata() = withLibrary {
        LocalFiles(library).scan(fixtureMusic.toString())

        assertEquals(mapOf(
            "Northern Light" to ("Fixture Artist" to "Fixture Album"),
            "Long Way Home" to ("Fixture Artist" to "Fixture Album"),
            "Night Walk" to ("Fixture Artist" to "Fixture Album"),
        ), library.tracks().associate { it.metadata.title to (it.metadata.artist to it.metadata.album) })
        assertEquals(mapOf(
            "Northern Light" to Triple("Fixture Artist", 1, "Fixture Album"),
            "Long Way Home" to Triple("Fixture Artist", 2, "Fixture Album"),
            "Night Walk" to Triple("Fixture Artist", 3, "Fixture Album"),
        ), library.tracks().associate { it.metadata.title to Triple(it.metadata.albumArtist,
            it.metadata.trackNumber, Path.of(it.metadata.folder).fileName.toString()) })
    }

    @Test
    fun rescanningASingleFileDoesNotRegisterItAsALibraryRoot() = withLibrary {
        val music = Files.createDirectory(directory.resolve("music"))
        val song = music.resolve("song.flac")
        Files.copy(testAssets.resolve("fixture.flac"), song)
        val scanner = LocalFiles(library)
        scanner.scan(music.toString())
        assertEquals("Northern Light", scanner.scan(song.toString(), force = true).single().metadata.title)
        assertEquals(listOf(music.toFile().canonicalPath), library.localRoots())
    }

    @Test
    fun scanningAFolderInsideALibraryRootIndexesItWithoutAddingAnotherRoot() = withLibrary {
        val music = Files.createDirectory(directory.resolve("music"))
        val album = Files.createDirectory(music.resolve("Album"))
        val scanner = LocalFiles(library)
        scanner.scan(music.toString())
        Files.copy(testAssets.resolve("fixture.flac"), album.resolve("song.flac"))
        assertEquals("Northern Light", scanner.scan(album.toString()).single().metadata.title)
        // Rescans walk every root, so a folder inside one would be scanned twice.
        assertEquals(listOf(music.toFile().canonicalPath), library.localRoots())
    }

    @Test
    fun aDroppedSongInAnExcludedFolderStaysPlayableAfterRescans() = runBlocking {
        val directory = Files.createTempDirectory("dropped-excluded-song").toRealPath()
        val store = openMusicStore(directory.resolve("library.db").toString())
        try {
            val music = Files.createDirectory(directory.resolve("music"))
            val hidden = Files.createDirectory(music.resolve("Hidden"))
            val song = Files.copy(testAssets.resolve("fixture.flac"),
                hidden.resolve("song.flac"))
            me.d3sox.nevumi.settings.MusicPreferences(store).update { it.copy(excludeFolders = listOf(hidden.toString())) }
            val library = MusicLibrary(store)
            val scanner = LocalFiles(library)
            assertEquals(emptyList(), scanner.scan(music.toString()))
            val dropped = scanner.scanSong(song.toString()).single()
            // A change elsewhere in the folder rescans it by its rules; the song the user chose stays.
            assertEquals(listOf(dropped.id), scanner.scan(music.toString()).map { it.id })
            assertEquals(true, library.findTrack(dropped.id)!!.sources.single().available)
            assertEquals(emptyList(), scanner.pendingRefreshLocations())
        } finally { store.close(); directory.toFile().deleteRecursively() }
    }

    @Test
    fun songsWithoutEmbeddedArtworkUseTheCoverInTheirFolder() = withLibrary {
        val fixture = testAssets.resolve("fixture.flac")
        val album = Files.createDirectories(directory.resolve("music").resolve("Album"))
        val bare = Files.createDirectories(directory.resolve("music").resolve("Bare"))
        Files.copy(fixture, album.resolve("song.flac"))
        org.jaudiotagger.audio.AudioFileIO.read(Files.copy(fixture, bare.resolve("song.flac")).toFile()).also {
            it.tag.setField(org.jaudiotagger.tag.FieldKey.TITLE, "Elsewhere"); it.commit()
        }
        javax.imageio.ImageIO.write(java.awt.image.BufferedImage(32, 32, java.awt.image.BufferedImage.TYPE_INT_RGB), "png",
            album.resolve("Folder.PNG").toFile())
        Files.writeString(bare.resolve("cover.txt"), "not an image")
        val covers = me.d3sox.nevumi.artwork.ArtworkLibrary(directory.resolve("artwork").toString())
        val scanner = LocalFiles(library, covers)
        suspend fun scan() = scanner.scan(directory.resolve("music").toString())
            .associateBy { java.io.File(it.sources.single().location).parentFile.name }
        val tracks = scan()
        assertEquals(true, tracks.getValue("Album").sources.single().hasArtwork)
        assertEquals(true, covers.path(tracks.getValue("Album").id) != null)
        assertEquals(false, tracks.getValue("Bare").sources.single().hasArtwork)
        assertEquals(null, covers.path(tracks.getValue("Bare").id))
        assertEquals("Folder.PNG", folderCover(album.toFile())?.name)
        // A cover added later is read by the next scan, although the audio files stay unchanged.
        assertEquals(emptyList(), scanner.pendingRefreshLocations())
        javax.imageio.ImageIO.write(java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_RGB), "jpg",
            bare.resolve("cover.jpg").toFile())
        assertEquals(1, scanner.pendingRefreshLocations().size)
        val rescanned = scan()
        assertEquals(true, rescanned.getValue("Bare").sources.single().hasArtwork)
        assertEquals(true, covers.path(rescanned.getValue("Bare").id) != null)
        assertEquals(emptyList(), scanner.pendingRefreshLocations())
    }

    @Test
    fun separatelyTaggedArtistsAreReadUnlessAnEditLeftThemBehind() {
        val directory = Files.createTempDirectory("artist-tags")
        try {
            val fixture = testAssets.resolve("fixture.flac")
            val file = Files.copy(fixture, directory.resolve("song.flac")).toFile()
            fun tag(change: (org.jaudiotagger.tag.Tag) -> Unit): List<String> {
                org.jaudiotagger.audio.AudioFileIO.read(file).also { change(it.tag); it.commit() }
                return org.jaudiotagger.audio.AudioFileIO.read(file).trackMetadata("song", "").artists
            }
            val key = org.jaudiotagger.tag.FieldKey.ARTIST
            val artists = org.jaudiotagger.tag.FieldKey.ARTISTS
            assertEquals(emptyList(), tag { it.setField(key, "Solo") })
            assertEquals(listOf("A", "B"), tag { it.setField(key, "A"); it.addField(key, "B") })
            assertEquals(listOf("A", "B"), tag { it.deleteField(key); it.setField(key, "A feat. B"); it.setField(artists, "A"); it.addField(artists, "B") })
            assertEquals(emptyList(), tag { it.setField(key, "C") })
            assertEquals(emptyList(), tag { it.deleteField(key); it.setField(key, "ABBA"); it.setField(artists, "A"); it.addField(artists, "B") })
        } finally { directory.toFile().deleteRecursively() }
    }
}
