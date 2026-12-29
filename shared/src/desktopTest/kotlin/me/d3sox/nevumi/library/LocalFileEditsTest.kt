package me.d3sox.nevumi.library

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.artwork.ArtworkLibrary
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.playlists.Playlists
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.storage.MusicStore
import me.d3sox.nevumi.storage.openMusicStore
import me.d3sox.nevumi.system.DesktopSystem
import me.d3sox.nevumi.testing.*
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.wav.WavTag
import org.junit.Assume.assumeTrue
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalFileEditsTest {
    /** The editor of this library. After [TestLibrary.reopen], a new one finds the edits that the last one left. */
    private fun TestLibrary.editor(now: () -> Long = System::currentTimeMillis, files: FileEditAccess = FileSystemEditAccess,
        localSources: LocalSources = LocalFiles(library)) = LocalFileEdits(store, library, directory.resolve("edits").toString(), now, files, localSources)

    @Test
    fun tagsCanBeReadFromMusicInAReadOnlyFolder() = withLibrary {
        assumeTrue("Requires POSIX permissions", DesktopSystem.current != DesktopSystem.WINDOWS)
        val music = Files.createDirectory(directory.resolve("music"))
        try {
            val song = Files.copy(northernLight, music.resolve("song.flac"))
            val track = LocalFiles(library).scan(song.toString()).single()
            Files.setPosixFilePermissions(music, PosixFilePermissions.fromString("r-xr-xr-x"))
            val tags = LocalFileEdits(store, library, directory.resolve("private-backups").toString()).readTags(track.id)
            assertEquals("Northern Light", tags.title)
            assertEquals("Fixture Artist", tags.artist)
            assertEquals(-1L, Files.mismatch(northernLight, song))
        } finally {
            Files.setPosixFilePermissions(music, PosixFilePermissions.fromString("rwx------"))
        }
    }

    @Test
    fun editedFilesKeepTheirGroupAndPermissions() = withLibrary {
        assumeTrue("Requires POSIX permissions", DesktopSystem.current != DesktopSystem.WINDOWS)
        val song = Files.copy(northernLight, directory.resolve("song.flac"))
        // A new file gets the user's primary group, so the song is moved to another group the user belongs to.
        val primary = Files.readAttributes(song, PosixFileAttributes::class.java).group().name
        val other = ProcessBuilder("id", "-Gn").start().inputStream.bufferedReader().readText().split(' ', '\n')
            .firstOrNull { it.isNotBlank() && it != primary }
        assumeTrue("Requires a user in more than one group", other != null)
        val group = song.fileSystem.userPrincipalLookupService.lookupPrincipalByGroupName(other)
        Files.getFileAttributeView(song, PosixFileAttributeView::class.java).setGroup(group)
        val permissions = PosixFilePermissions.fromString("rw-r-----")
        Files.setPosixFilePermissions(song, permissions)
        val track = LocalFiles(library).scan(song.toString()).single()
        editor().editTags(track.id, track.metadata.copy(title = "Edited"))
        val edited = Files.readAttributes(song, PosixFileAttributes::class.java)
        assertEquals(group, edited.group())
        assertEquals(permissions, edited.permissions())
    }

    @Test
    fun linkingAnEditedLocalCopyToAServerSongKeepsItsFileUndoAfterRestart() = withLibrary {
        val file = Files.copy(northernLight, directory.resolve("song.flac"))
        val local = LocalFiles(library).scan(file.toString()).single()
        val server = library.importTrack(local.metadata, TrackSource("server:fixture:song", SourceKind.SERVER, "song"))
        val edit = editor().rename(local.id, "renamed.flac")
        library.linkTracks(server.id, local.id)
        reopen()
        val edits = editor()
        edits.undo(edit.id)
        assertEquals(-1L, Files.mismatch(northernLight, file))
        assertEquals(server.id, edits.history().single().trackId)
        assertEquals(listOf(server.id), library.tracks().map { it.id })
        assertEquals(setOf(SourceKind.LOCAL, SourceKind.SERVER), library.findTrack(server.id)!!.sources.map { it.kind }.toSet())
    }

    @Test
    fun aChangedFileAfterAnInterruptedRenameCanBeReviewedAndRestoredAtItsOriginalName() = withLibrary {
        val file = Files.copy(northernLight, directory.resolve("song.flac"))
        val renamed = directory.resolve("renamed.flac")
        val track = LocalFiles(library).scan(file.toString()).single()
        library.setFavorite(track.id, true)
        val provider = object : FileEditAccess by FileSystemEditAccess {
            override suspend fun rename(location: String, name: String) {
                FileSystemEditAccess.rename(location, name)
                val audio = AudioFileIO.read(renamed.toFile())
                audio.tag.setField(FieldKey.TITLE, "External change")
                audio.commit()
                throw SimulatedProcessExit()
            }
        }
        val edits = editor(files = provider)
        assertFailsWith<SimulatedProcessExit> { edits.rename(track.id, "renamed.flac") }
        val changedCopy = directory.resolve("external-copy.flac")
        Files.copy(renamed, changedCopy)
        reopen()
        val recovered = editor().apply { recover() }
        val edit = recovered.history().single()
        assertEquals(true, edit.needsRecovery)
        assertEquals(-1L, Files.mismatch(changedCopy, renamed))
        recovered.restoreOriginal(edit.id)
        assertEquals(-1L, Files.mismatch(northernLight, file))
        assertEquals(false, Files.exists(renamed))
        assertEquals(listOf(track.id), library.tracks().map { it.id })
        assertEquals(true, library.findTrack(track.id)!!.favorite)
        assertEquals(file.toString(), library.findTrack(track.id)!!.sources.single().location)
        assertEquals(true, recovered.history().single().undone)
    }

    @Test
    fun anInterruptedRestorationDoesNotClaimAnUnusedFileNameAfterRestart() = withLibrary {
        val original = northernLight
        val file = Files.copy(original, directory.resolve("song.flac"))
        val restored = directory.resolve("restored.flac")
        val track = LocalFiles(library).scan(file.toString()).single()
        library.setFavorite(track.id, true)
        val provider = object : FileEditAccess by FileSystemEditAccess {
            override suspend fun restoreDeleted(location: String, original: File, name: String, folder: String,
                reserve: suspend (String) -> Unit): String {
                reserve(restored.toString())
                throw SimulatedProcessExit()
            }
        }
        val edits = editor(files = provider)
        val edit = edits.delete(track.id)
        assertFailsWith<SimulatedProcessExit> { edits.undo(edit.id) }
        reopen()
        val recovered = editor().apply { recover() }
        Files.copy(original, restored)
        val newTrack = LocalFiles(library).scan(restored.toString()).single()
        assertEquals(2, library.tracks().size)
        assertEquals(false, newTrack.favorite)
        assertEquals(false, library.findTrack(track.id)!!.sources.single().available)
        assertEquals(file.toString(), library.findTrack(track.id)!!.sources.single().location)
        assertEquals("", recovered.history().single().destinationPath)
        recovered.undo(edit.id)
        assertEquals(-1L, Files.mismatch(original, file))
    }

    @Test
    fun aRejectedRenameDoesNotForgetAnotherSongsIdentityDuringRecovery() = withLibrary {
        val music = Files.createDirectory(directory.resolve("music"))
        val firstFile = music.resolve("first.flac")
        val otherFile = music.resolve("other.flac")
        Files.copy(northernLight, firstFile); Files.copy(northernLight, otherFile)
        val tracks = LocalFiles(library).scan(music.toString())
        val first = tracks.single { it.sources.single().location == firstFile.toString() }
        val other = tracks.single { it.sources.single().location == otherFile.toString() }
        library.setFavorite(other.id, true)
        Files.delete(otherFile)
        LocalFiles(library).scan(music.toString())
        val edits = editor()
        assertFailsWith<IllegalStateException> { edits.rename(first.id, "other.flac") }
        reopen()
        editor().recover()
        Files.copy(northernLight, otherFile)
        LocalFiles(library).scan(music.toString())
        assertEquals(setOf(first.id, other.id), library.tracks().map { it.id }.toSet())
        assertEquals(true, library.findTrack(other.id)!!.favorite)
        assertEquals(true, library.findTrack(other.id)!!.sources.single().available)
    }

    @Test
    fun aPartialRestorationAtANewLocationCanBeReviewedAndRepairedAfterRestart() = withLibrary {
        val original = northernLight
        val file = Files.copy(original, directory.resolve("song.flac"))
        val restored = directory.resolve("restored.flac")
        val track = LocalFiles(library).scan(file.toString()).single()
        val provider = object : FileEditAccess by FileSystemEditAccess {
            override suspend fun restoreDeleted(location: String, original: File, name: String, folder: String,
                reserve: suspend (String) -> Unit): String {
                reserve(restored.toString())
                original.inputStream().use { Files.write(restored, it.readNBytes(128)) }
                throw SimulatedProcessExit()
            }
        }
        val edits = editor(files = provider)
        val edit = edits.delete(track.id)
        assertFailsWith<SimulatedProcessExit> { edits.undo(edit.id) }
        val partialCopy = directory.resolve("partial-copy.flac")
        Files.copy(restored, partialCopy)
        reopen()
        val recovered = editor().apply { recover() }
        assertEquals(true, recovered.history().single().needsRecovery)
        assertEquals(-1L, Files.mismatch(partialCopy, restored))
        recovered.restoreOriginal(edit.id)
        assertEquals(-1L, Files.mismatch(original, restored))
        assertEquals(true, recovered.history().single().undone)
        assertEquals(false, recovered.history().single().needsRecovery)
        assertEquals(restored.toString(), library.findTrack(track.id)!!.sources.single().location)
        assertEquals(true, library.findTrack(track.id)!!.sources.single().available)
    }

    @Test
    fun aRestorationAtANewLocationIsFinishedAfterAnInterruptedUndoAndRestart() = withLibrary {
        val original = northernLight
        val file = Files.copy(original, directory.resolve("song.flac"))
        val restored = directory.resolve("restored.flac")
        val track = LocalFiles(library).scan(file.toString()).single()
        library.setFavorite(track.id, true)
        val provider = object : FileEditAccess by FileSystemEditAccess {
            override suspend fun restoreDeleted(location: String, original: File, name: String, folder: String,
                reserve: suspend (String) -> Unit): String {
                reserve(restored.toString())
                Files.copy(original.toPath(), restored)
                throw SimulatedProcessExit()
            }
        }
        val edits = editor(files = provider)
        val edit = edits.delete(track.id)
        assertFailsWith<SimulatedProcessExit> { edits.undo(edit.id) }
        reopen()
        val recovered = editor().apply { recover() }
        assertEquals(true, recovered.history().single().undone)
        assertEquals(listOf(track.id), library.tracks().map { it.id })
        assertEquals(restored.toString(), library.findTrack(track.id)!!.sources.single().location)
        assertEquals(true, library.findTrack(track.id)!!.favorite)
        assertEquals(true, library.findTrack(track.id)!!.sources.single().available)
        assertEquals(-1L, Files.mismatch(original, restored))
    }

    @Test
    fun expiredUndoHistoryIsCleanedWhenThePlayerRestartsWithoutChangingItsMusic() = withLibrary {
        val file = Files.copy(northernLight, directory.resolve("song.flac"))
        val track = LocalFiles(library).scan(file.toString()).single()
        library.setFavorite(track.id, true)
        val edit = editor(now = { System.currentTimeMillis() - 40 * 86_400_000L })
            .editTags(track.id, track.metadata.copy(title = "Keep my music"))
        val editedCopy = directory.resolve("edited-copy.flac")
        Files.copy(file, editedCopy)
        reopen()
        val controller = MusicController(library,
            PlaybackQueue(store), MpvPlaybackEngine("null"),
            preferences = MusicPreferences(store),
            fileEdits = editor()).closing()
        controller.awaitStartup()
        withTimeout(3_000) { while (Files.exists(Path.of(edit.backupPath))) delay(10) }
        // Trimming follows startup, which publishes the shorter history once the trim is done.
        withTimeout(3_000) { controller.state.first { it.fileEdits.isEmpty() } }
        assertFalse(Files.exists(Path.of(edit.backupPath)))
        assertEquals(true, controller.state.value.tracks.single().favorite)
        assertEquals(-1L, Files.mismatch(editedCopy, file))
    }

    @Test
    fun aBackupSizeLimitDropsOlderUndoButKeepsTheMostRecentEditRestorable() = withLibrary {
        val file = Files.copy(northernLight, directory.resolve("song.flac"))
        val track = LocalFiles(library).scan(file.toString()).single()
        var time = 100L
        val edits = editor(now = { time })
        val first = edits.editTags(track.id, track.metadata.copy(title = "First edit"))
        val firstVersion = directory.resolve("first-version.flac")
        Files.copy(file, firstVersion)
        time = 200
        val second = edits.editTags(track.id, track.metadata.copy(title = "Second edit"))
        assertEquals(listOf(first.id to 100L, second.id to 200L), edits.history().map { it.id to it.createdAt })
        edits.trimHistory(maxAgeMs = 1_000, maxBytes = 1)
        assertEquals(listOf(second.id), edits.history().map { it.id })
        assertFalse(Files.exists(Path.of(first.backupPath)))
        edits.undo(second.id)
        assertEquals(-1L, Files.mismatch(firstVersion, file))
    }

    @Test
    fun trimmingHistoryRemovesAnAbandonedPreparationBackupAndKeepsUnrelatedFiles() = withLibrary {
        val file = Files.copy(northernLight, directory.resolve("song.flac"))
        val backupDirectory = Files.createDirectory(directory.resolve("edits"))
        val unrelated = backupDirectory.resolve("keep.flac")
        Files.writeString(unrelated, "Unrelated file")
        val track = LocalFiles(library).scan(file.toString()).single()
        var abandoned: File? = null
        val provider = object : FileEditAccess by FileSystemEditAccess {
            override fun image(location: String, destination: File) {
                FileSystemEditAccess.image(location, destination)
                abandoned = destination
                throw SimulatedProcessExit()
            }
        }
        val edits = LocalFileEdits(store, library, backupDirectory.toString(), files = provider)
        assertFailsWith<SimulatedProcessExit> { edits.prepareTags(track.id, track.metadata.copy(title = "Prepared edit")) }
        edits.trimHistory(maxAgeMs = 0, maxBytes = 0)
        assertFalse(requireNotNull(abandoned).exists())
        assertEquals("Unrelated file", Files.readString(unrelated))
        assertEquals(-1L, Files.mismatch(northernLight, file))
    }

    @Test
    fun expiredUndoBackupsCanBeRemovedWithoutLosingAPreparedEditOrChangingMusic() = withLibrary {
        val music = Files.createDirectory(directory.resolve("music"))
        for (name in listOf("first.flac", "second.flac", "prepared.flac")) Files.copy(northernLight, music.resolve(name))
        val tracks = LocalFiles(library).scan(music.toString()).associateBy { Path.of(it.sources.single().location).fileName.toString() }
        var time = 100L
        val edits = editor(now = { time })
        val first = edits.editTags(tracks.getValue("first.flac").id, tracks.getValue("first.flac").metadata.copy(title = "First edit"))
        time = 200
        val second = edits.editTags(tracks.getValue("second.flac").id, tracks.getValue("second.flac").metadata.copy(title = "Second edit"))
        time = 300
        val pending = edits.prepareTags(tracks.getValue("prepared.flac").id, tracks.getValue("prepared.flac").metadata.copy(title = "Prepared edit"))
        val editedBeforeTrim = directory.resolve("edited-before-trim.flac")
        Files.copy(music.resolve("first.flac"), editedBeforeTrim)
        time = 1_000
        edits.trimHistory(maxAgeMs = 100, maxBytes = 0)
        assertEquals(listOf(pending.id), edits.history().map { it.id })
        assertFalse(Files.exists(Path.of(first.backupPath)))
        assertFalse(Files.exists(Path.of(second.backupPath)))
        assertTrue(Files.exists(Path.of(pending.backupPath)))
        assertTrue(Files.exists(Path.of(pending.stagedPath)))
        assertEquals(-1L, Files.mismatch(editedBeforeTrim, music.resolve("first.flac")))
        edits.apply(pending.id); edits.undo(pending.id)
        assertEquals(-1L, Files.mismatch(northernLight, music.resolve("prepared.flac")))
    }

    @Test
    fun recoveryDuringAnActiveRenameDoesNotReleaseItsLibraryIdentity() = withLibrary {
        val released = CompletableDeferred<Unit>()
        try {
            val music = Files.createDirectory(directory.resolve("music"))
            Files.copy(northernLight, music.resolve("song.flac"))
            val track = LocalFiles(library).scan(music.toString()).single()
            library.setFavorite(track.id, true)
            val moving = CompletableDeferred<Unit>()
            val provider = object : FileEditAccess by FileSystemEditAccess {
                override suspend fun rename(location: String, name: String) {
                    moving.complete(Unit); released.await()
                    FileSystemEditAccess.rename(location, name)
                    LocalFiles(library).scan(music.toString())
                }
            }
            val edits = editor(files = provider)
            val rename = async(Dispatchers.Default) { edits.rename(track.id, "Renamed.flac") }
            withTimeout(3_000) { moving.await() }
            val recovery = async(Dispatchers.Default) { edits.recover() }
            withTimeoutOrNull(250) { recovery.await() }
            released.complete(Unit)
            withTimeout(3_000) { rename.await(); recovery.await() }
            assertEquals(listOf(track.id), library.tracks().map { it.id })
            assertEquals(true, library.tracks().single().favorite)
            assertEquals(false, edits.history().single().undone)
        } finally { released.complete(Unit) }
    }

    @Test
    fun aBulkEditChangesOnlyChosenTagsWhenTheLocalFileIsLinkedToDifferentServerMetadata() = withLibrary {
        val file = Files.copy(northernLight, directory.resolve("song.flac"))
        val server = library.importTrack(TrackMetadata("Server title", "Server artist", "Server album"),
            TrackSource("server:fixture:song", SourceKind.SERVER, "song"))
        library.importTrack(TrackMetadata("Northern Light", "Fixture Artist", "Fixture Album"),
            TrackSource("local:$file", SourceKind.LOCAL, file.toString()), linkTo = server.id)
        library.setFavorite(server.id, true)
        editor().editTags(listOf(server.id), TagChanges(album = "Changed album"))
        val tag = AudioFileIO.read(file.toFile()).tag
        assertEquals("Changed album", tag.getFirst(FieldKey.ALBUM))
        assertEquals("Northern Light", tag.getFirst(FieldKey.TITLE))
        assertEquals("Fixture Artist", tag.getFirst(FieldKey.ARTIST))
        assertEquals("2024", tag.getFirst(FieldKey.YEAR))
        assertEquals(true, library.findTrack(server.id)!!.favorite)
    }

    @Test
    fun aBulkEditUpdatesRealTagsInAllSupportedFormatsAndCanBeUndone() = withLibrary {
        val fixtures = fixtureAlbum
        val music = Files.createDirectory(directory.resolve("music"))
        val names = listOf("01 Northern Light.flac", "02 Long Way Home.mp3", "03 Night Walk.wav")
        names.forEach { Files.copy(fixtures.resolve(it), music.resolve(it)) }
        val tracks = LocalFiles(library).scan(music.toString())
        val before = names.associateWith { decodedAudioHash(music.resolve(it)) }
        val edits = editor()
        val changed = edits.editTags(tracks.map { it.id }, TagChanges(album = "Compilation", genres = listOf("Jazz"), year = 2026))
        names.forEach { name ->
            val audio = AudioFileIO.read(music.resolve(name).toFile())
            val container = audio.tag
            val tag = if (container is WavTag) container.getID3Tag() else container
            assertEquals("2026", tag.getFirst(FieldKey.YEAR))
            assertEquals(before.getValue(name), decodedAudioHash(music.resolve(name)))
        }
        for (track in tracks) assertEquals(track.metadata.copy(album = "Compilation", genres = listOf("Jazz"), year = 2026),
            library.findTrack(track.id)!!.metadata)
        changed.reversed().forEach { edits.undo(it.id) }
        names.forEach { assertEquals(-1L, Files.mismatch(fixtures.resolve(it), music.resolve(it))) }
    }

    @Test
    fun aDeletionInterruptedAfterRemovingTheFileIsRecognizedAndCanBeUndoneAfterRestart() = withLibrary {
        val file = Files.copy(northernLight, directory.resolve("song.flac"))
        val track = LocalFiles(library).scan(file.toString()).single()
        val provider = object : FileEditAccess by FileSystemEditAccess {
            override suspend fun delete(location: String) {
                FileSystemEditAccess.delete(location)
                throw SimulatedProcessExit()
            }
        }
        val edits = editor(files = provider)
        assertFailsWith<SimulatedProcessExit> { edits.delete(track.id) }
        reopen()
        val restoredEdits = editor().apply { recover() }
        val edit = restoredEdits.history().single()
        assertEquals(true, edit.applied)
        assertEquals(false, edit.needsRecovery)
        assertEquals(false, library.findTrack(track.id)!!.sources.single().available)
        restoredEdits.undo(edit.id)
        assertEquals(-1L, Files.mismatch(northernLight, file))
    }

    @Test
    fun deletedMusicCanBeRestoredAfterRestartWithItsFavoriteQueueAndPlaylistIntact() = withLibrary {
        val fixtures = fixtureAlbum
        val music = Files.createDirectory(directory.resolve("music"))
        val names = listOf("01 Northern Light.flac", "02 Long Way Home.mp3", "03 Night Walk.wav")
        names.forEach { Files.copy(fixtures.resolve(it), music.resolve(it)) }
        val tracks = LocalFiles(library).scan(music.toString())
        tracks.forEach { library.setFavorite(it.id, true) }
        val queue = PlaybackQueue(store)
        queue.replace(tracks.map { it.id }); queue.setPosition(1_200)
        val playlists = Playlists(store)
        val playlist = playlists.create("My music", tracks.map { it.id })
        val edits = editor()
        val deleted = tracks.map { edits.delete(it.id) }
        names.forEach { assertFalse(Files.exists(music.resolve(it))) }
        assertTrue(library.tracks().all { it.sources.none { source -> source.available } })
        reopen()
        val restoredEdits = editor().apply { recover() }
        deleted.reversed().forEach { restoredEdits.undo(it.id) }
        names.forEach { assertEquals(-1L, Files.mismatch(fixtures.resolve(it), music.resolve(it))) }
        assertEquals(tracks.map { it.id }.toSet(), library.tracks().map { it.id }.toSet())
        assertTrue(library.tracks().all { it.favorite && it.sources.single().available })
        val restoredQueue = PlaybackQueue(store).snapshot()
        assertEquals(tracks.map { it.id }, restoredQueue.entries.map { it.trackId })
        assertEquals(1_200L, restoredQueue.positionMs)
        assertEquals(tracks.map { it.id }, Playlists(store).get(playlist.id)!!.trackIds)
    }

    @Test
    fun aNewFileAtTheOldNameDoesNotTakeOverTheRenamedSongAfterRestart() = withLibrary {
        val fixtures = fixtureAlbum
        val music = Files.createDirectory(directory.resolve("music"))
        val file = music.resolve("song.flac")
        Files.copy(fixtures.resolve("01 Northern Light.flac"), file)
        val track = LocalFiles(library).scan(music.toString()).single()
        library.setFavorite(track.id, true)
        editor().rename(track.id, "Renamed.flac")
        reopen()
        Files.copy(fixtures.resolve("01 Northern Light.flac"), file)
        LocalFiles(library).scan(music.toString())
        val renamed = library.findTrack(track.id)!!
        assertEquals(listOf(music.resolve("Renamed.flac").toString()), renamed.sources.map { it.location })
        assertEquals(true, renamed.favorite)
        val replacement = library.tracks().single { it.sources.any { source -> source.location == file.toString() } }
        assertNotEquals(track.id, replacement.id)
        assertEquals(false, replacement.favorite)
    }

    @Test
    fun aFolderRefreshDuringRenameKeepsOneSongAndItsFavorite() = withLibrary {
        var observer: Job? = null
        try {
            val music = Files.createDirectory(directory.resolve("music"))
            Files.copy(northernLight, music.resolve("song.flac"))
            val watching = WatchingLocalFiles(library)
            val track = watching.scan(music.toString()).single()
            library.setFavorite(track.id, true)
            val ready = CompletableDeferred<Unit>()
            val refreshedAfterMove = CompletableDeferred<Unit>()
            observer = launch(Dispatchers.Default) {
                watching.changes.collect {
                    watching.scan(music.toString())
                    ready.complete(Unit)
                    if (Files.exists(music.resolve("Renamed.flac"))) refreshedAfterMove.complete(Unit)
                }
            }
            // A clean folder emits changes only after an actual filesystem event.
            // Only music files and folders count as changes, so a folder is the probe.
            val probe = music.resolve("watcher-ready")
            withTimeout(3_000) {
                while (!ready.isCompleted) {
                    Files.deleteIfExists(probe)
                    Files.createDirectory(probe)
                    delay(50)
                }
            }
            Files.deleteIfExists(probe)
            val provider = object : FileEditAccess by FileSystemEditAccess {
                override suspend fun rename(location: String, name: String) {
                    FileSystemEditAccess.rename(location, name)
                    withTimeout(3_000) { refreshedAfterMove.await() }
                }
            }
            editor(files = provider).rename(track.id, "Renamed.flac")
            assertEquals(1, library.tracks().size)
            assertEquals(track.id, library.tracks().single().id)
            assertEquals(true, library.tracks().single().favorite)
            assertEquals(1, library.tracks().single().sources.size)
        } finally { observer?.cancelAndJoin() }
    }

    @Test
    fun anUndoInterruptedBeforeRenamingKeepsTheNewNameAndCanBeRetriedAfterRestart() = withLibrary {
        val file = Files.copy(northernLight, directory.resolve("song.flac"))
        val track = LocalFiles(library).scan(file.toString()).single()
        val interruptUndo = AtomicBoolean(false)
        val provider = object : FileEditAccess by FileSystemEditAccess {
            override suspend fun rename(location: String, name: String) {
                if (interruptUndo.get()) throw SimulatedProcessExit()
                FileSystemEditAccess.rename(location, name)
            }
        }
        val edits = editor(files = provider)
        val edit = edits.rename(track.id, "Renamed.flac")
        interruptUndo.set(true)
        assertFailsWith<SimulatedProcessExit> { edits.undo(edit.id) }
        reopen()
        val restoredEdits = editor().apply { recover() }
        assertEquals(directory.resolve("Renamed.flac").toString(), library.findTrack(track.id)!!.sources.single().location)
        assertEquals(false, restoredEdits.history().single().writing)
        restoredEdits.undo(edit.id)
        assertEquals(-1L, Files.mismatch(northernLight, file))
    }

    @Test
    fun renamingAMusicFilePreservesItsLibraryQueuePlaylistAndFavoriteAcrossRestartAndUndo() = withLibrary {
        val music = Files.createDirectory(directory.resolve("music"))
        val file = music.resolve("song.flac")
        Files.copy(northernLight, file)
        val track = LocalFiles(library).scan(music.toString()).single()
        library.setFavorite(track.id, true)
        val queue = PlaybackQueue(store)
        queue.replace(listOf(track.id)); queue.setPosition(1_200)
        val playlists = Playlists(store)
        val playlist = playlists.create("My music", listOf(track.id))
        val edits = editor()
        val edit = edits.rename(track.id, "A renamed song.flac")
        assertFalse(Files.exists(file))
        assertEquals(-1L, Files.mismatch(northernLight, music.resolve("A renamed song.flac")))
        assertEquals(track.id, library.tracks().single().id)
        assertEquals(true, library.findTrack(track.id)!!.favorite)
        assertEquals(music.resolve("A renamed song.flac").toString(), library.findTrack(track.id)!!.sources.single().location)
        reopen()
        val restoredEdits = editor().apply { recover() }
        LocalFiles(library).scan(music.toString())
        assertEquals(track.id, library.tracks().single().id)
        assertEquals(1_200L, PlaybackQueue(store).snapshot().positionMs)
        assertEquals(listOf(track.id), Playlists(store).get(playlist.id)!!.trackIds)
        restoredEdits.undo(edit.id)
        assertEquals(-1L, Files.mismatch(northernLight, file))
        assertFalse(Files.exists(music.resolve("A renamed song.flac")))
        assertEquals(track.metadata, library.findTrack(track.id)!!.metadata)
        assertEquals(true, library.findTrack(track.id)!!.favorite)
    }

    @Test
    fun undoingAnArtworkAdditionAlsoRemovesItsCachedCover() = withLibrary {
        val artwork = ArtworkLibrary(directory.resolve("artwork").toString())
        val sources = LocalFiles(library, artwork)
        val file = Files.copy(northernLight, directory.resolve("song.flac"))
        val track = sources.scan(file.toString()).single()
        assertNull(artwork.path(track.id))
        val image = Files.readAllBytes(testAssets.resolve("cover.png"))
        val edits = editor(localSources = sources)
        val edit = edits.replaceArtwork(track.id, image)
        assertTrue(artwork.read(track.id)!!.contentEquals(image))
        edits.undo(edit.id)
        assertNull(artwork.path(track.id))
        assertEquals(-1L, Files.mismatch(northernLight, file))
    }

    @Test
    fun replacingEmbeddedArtworkPreservesTagsAndAudioAndCanRestoreTheOriginalFile() = withLibrary {
        val artwork = coverPng(0x2266CC, size = 48)
        val edits = editor()
        val fixtures = fixtureAlbum
        for (name in listOf("01 Northern Light.flac", "02 Long Way Home.mp3", "03 Night Walk.wav")) {
            val original = fixtures.resolve(name)
            val file = directory.resolve(name)
            Files.copy(original, file)
            val track = LocalFiles(library).scan(file.toString()).single()
            val hash = decodedAudioHash(file)
            val edit = edits.replaceArtwork(track.id, artwork)
            val container = AudioFileIO.read(file.toFile()).tag
            val tag = if (container is WavTag) container.getID3Tag() else container
            assertTrue(tag.firstArtwork.binaryData.contentEquals(artwork))
            assertEquals(track.metadata, library.findTrack(track.id)!!.metadata)
            assertEquals(hash, decodedAudioHash(file))
            edits.undo(edit.id)
            assertEquals(-1L, Files.mismatch(original, file))
        }
    }

    @Test
    fun aMissingFileInABulkEditDoesNotPreventOtherSongsBeingSavedAndUndone() = withLibrary {
        val fixture = northernLight
        val tracks = (1..3).map { index ->
            val file = directory.resolve("song-$index.flac")
            Files.copy(fixture, file)
            LocalFiles(library).scan(file.toString()).single()
        }
        Files.delete(Path.of(tracks[1].sources.single().location))
        val edits = editor()
        val error = assertFailsWith<Exception> { edits.editTags(tracks.map { it.id }, TagChanges(album = "Batch album")) }
        assertEquals("Batch album", library.findTrack(tracks[0].id)!!.metadata.album)
        assertEquals("Batch album", library.findTrack(tracks[2].id)!!.metadata.album)
        assertTrue(error.message.orEmpty().contains("song-2.flac"))
        assertEquals(2, edits.history().count { it.applied })
        for (edit in edits.history().asReversed()) edits.undo(edit.id)
        assertEquals("Fixture Album", library.findTrack(tracks[0].id)!!.metadata.album)
        assertEquals("Fixture Album", library.findTrack(tracks[2].id)!!.metadata.album)
    }

    @Test
    fun recoveryRecognizesAnUndoThatFinishedBeforeItsCompletionWasRecorded() = withLibrary {
        val audio = Files.copy(northernLight, directory.resolve("song.flac"))
        val track = LocalFiles(library).scan(audio.toString()).single()
        val exitAfterWrite = AtomicBoolean(false)
        val interruptedProvider = object : FileEditAccess by FileSystemEditAccess {
            override suspend fun replace(location: String, staged: File, originalHash: String?) {
                FileSystemEditAccess.replace(location, staged)
                if (exitAfterWrite.get()) throw SimulatedProcessExit()
            }
        }
        val edits = editor(files = interruptedProvider)
        val edit = edits.editTags(track.id, track.metadata.copy(title = "Temporary edit"))
        exitAfterWrite.set(true)
        assertFailsWith<SimulatedProcessExit> { edits.undo(edit.id) }
        reopen()
        val reopenedEdits = editor()
        reopenedEdits.recover(); reopenedEdits.repeatScans()
        assertEquals(true, reopenedEdits.history().single().undone)
        assertEquals("Northern Light", library.findTrack(track.id)!!.metadata.title)
        assertEquals(-1L, Files.mismatch(northernLight, audio))
    }

    @Test
    fun anInterruptedProviderWriteIsReportedAfterRestartAndCanRestoreTheVerifiedOriginal() = withLibrary {
        val audio = Files.copy(northernLight, directory.resolve("song.flac"))
        val track = LocalFiles(library).scan(audio.toString()).single()
        val interruptedProvider = object : FileEditAccess by FileSystemEditAccess {
            override suspend fun replace(location: String, staged: File, originalHash: String?) {
                Files.write(Path.of(location), staged.inputStream().use { it.readNBytes(128) })
                throw SimulatedProcessExit()
            }
        }
        val edits = editor(files = interruptedProvider)
        val edit = edits.prepareTags(track.id, track.metadata.copy(title = "Interrupted title"))
        assertFailsWith<SimulatedProcessExit> { edits.apply(edit.id) }
        val interruptedCopy = directory.resolve("interrupted.part")
        Files.copy(audio, interruptedCopy)
        reopen()
        val reopenedEdits = editor().apply { recover() }
        assertEquals(true, reopenedEdits.history().single().needsRecovery)
        assertEquals(-1L, Files.mismatch(interruptedCopy, audio))
        reopenedEdits.restoreOriginal(edit.id)
        assertEquals(-1L, Files.mismatch(northernLight, audio))
        assertEquals("Northern Light", library.findTrack(track.id)!!.metadata.title)
        assertEquals(false, reopenedEdits.history().single().needsRecovery)
    }

    @Test
    fun aFailedUndoRestoresTheEditedVersionAndCanBeRetried() = withLibrary {
        val audio = Files.copy(northernLight, directory.resolve("song.flac"))
        val track = LocalFiles(library).scan(audio.toString()).single()
        val failNextWrite = AtomicBoolean(false)
        val failingFileSystem = object : FileEditAccess by FileSystemEditAccess {
            override suspend fun replace(location: String, staged: File, originalHash: String?) {
                if (failNextWrite.compareAndSet(true, false)) {
                    Files.writeString(Path.of(location), "An interrupted undo write")
                    throw IOException("The provider stopped undoing")
                }
                FileSystemEditAccess.replace(location, staged)
            }
        }
        val edits = editor(files = failingFileSystem)
        val edit = edits.editTags(track.id, track.metadata.copy(title = "Keep this edit"))
        val editedCopy = directory.resolve("edited-copy.flac")
        Files.copy(audio, editedCopy)
        failNextWrite.set(true)
        assertFailsWith<IOException> { edits.undo(edit.id) }
        assertEquals(-1L, Files.mismatch(editedCopy, audio))
        assertEquals(false, edits.history().single().undone)
        edits.undo(edit.id)
        assertEquals(-1L, Files.mismatch(northernLight, audio))
    }

    @Test
    fun aFailedWriteRestoresTheOriginalFileAndKeepsThePreparedEditRetryable() = withLibrary {
        val audio = Files.copy(northernLight, directory.resolve("song.flac"))
        val track = LocalFiles(library).scan(audio.toString()).single()
        val failed = AtomicBoolean(false)
        val failingFileSystem = object : FileEditAccess by FileSystemEditAccess {
            override suspend fun replace(location: String, staged: File, originalHash: String?) {
                if (failed.compareAndSet(false, true)) {
                    Files.writeString(Path.of(location), "An interrupted provider write")
                    throw IOException("The provider stopped writing")
                }
                FileSystemEditAccess.replace(location, staged)
            }
        }
        val edits = editor(files = failingFileSystem)
        val edit = edits.prepareTags(track.id, track.metadata.copy(title = "Retryable title"))
        assertFailsWith<IOException> { edits.apply(edit.id) }
        assertEquals(-1L, Files.mismatch(northernLight, audio))
        assertEquals(false, edits.history().single().applied)
        edits.apply(edit.id)
        assertEquals("Retryable title", library.findTrack(track.id)!!.metadata.title)
        edits.undo(edit.id)
        assertEquals(-1L, Files.mismatch(northernLight, audio))
    }

    @Test
    fun undoRefusesADamagedBackupAndLeavesTheEditedSongPlayable() = withLibrary {
        val audio = Files.copy(northernLight, directory.resolve("song.flac"))
        val track = LocalFiles(library).scan(audio.toString()).single()
        val edits = editor()
        val edit = edits.editTags(track.id, track.metadata.copy(title = "Edited title"))
        val before = decodedAudioHash(audio)
        Files.writeString(Path.of(edit.backupPath), "Damaged backup")
        assertFailsWith<IllegalStateException> { edits.undo(edit.id) }
        assertEquals(before, decodedAudioHash(audio))
        assertEquals("Edited title", library.findTrack(track.id)!!.metadata.title)
    }

    @Test
    fun recoveryFinishesAnEditWhenTheFileChangedBeforeItsCompletionWasRecorded() = withLibrary {
        val audio = Files.copy(northernLight, directory.resolve("song.flac"))
        val track = LocalFiles(library).scan(audio.toString()).single()
        val edit = editor()
            .prepareTags(track.id, track.metadata.copy(title = "Recovered title"))
        // Reproduce a process exit after the filesystem replacement and before the database completion.
        Files.move(Path.of(edit.stagedPath), audio, StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING)
        reopen()
        val reopenedEdits = editor()
        reopenedEdits.recover(); reopenedEdits.repeatScans()
        assertEquals(true, reopenedEdits.history().single().applied)
        assertEquals("Recovered title", library.findTrack(track.id)!!.metadata.title)
        reopenedEdits.undo(edit.id)
        assertEquals(-1L, Files.mismatch(northernLight, audio))
    }

    @Test
    fun preparingTagsLeavesTheSongUntouchedAndCanBeAppliedAfterRestart() = withLibrary {
        val music = Files.createDirectory(directory.resolve("music"))
        val audio = music.resolve("song.flac")
        Files.copy(northernLight, audio)
        val track = LocalFiles(library).scan(music.toString()).single()
        val edit = editor()
            .prepareTags(track.id, track.metadata.copy(title = "Prepared title"))
        assertEquals(-1L, Files.mismatch(northernLight, audio))
        assertEquals(listOf("Northern Light"), LocalFiles(library).scan(music.toString()).map { it.metadata.title })
        reopen()
        val reopenedEdits = editor()
        assertEquals(false, reopenedEdits.history().single().applied)
        reopenedEdits.apply(edit.id)
        assertEquals("Prepared title", library.findTrack(track.id)!!.metadata.title)
        assertEquals(true, reopenedEdits.history().single().applied)
        reopenedEdits.undo(edit.id)
        assertEquals(-1L, Files.mismatch(northernLight, audio))
    }

    @Test
    fun editingASongCreditedToSeveralArtistsKeepsThemUntilTheArtistChanges() = withLibrary {
        val music = Files.createDirectory(directory.resolve("music"))
        val audio = music.resolve("song.flac")
        Files.copy(northernLight, audio)
        AudioFileIO.read(audio.toFile()).also {
            it.tag.setField(FieldKey.ARTIST, "Pulse"); it.tag.addField(FieldKey.ARTIST, "Echo"); it.commit()
        }
        val edits = editor()
        val track = LocalFiles(library).scan(music.toString()).single()
        assertEquals(listOf("Pulse", "Echo"), track.metadata.artists)
        edits.apply(edits.prepareTags(track.id, track.metadata.copy(title = "Renamed")).id)
        assertEquals(listOf("Pulse", "Echo"), LocalFiles(library).scan(music.toString(), force = true).single().metadata.artists)
        AudioFileIO.read(audio.toFile()).also {
            it.tag.deleteField(FieldKey.ARTIST); it.tag.setField(FieldKey.ARTIST, "Pulse feat. Echo")
            it.tag.setField(FieldKey.ARTISTS, "Pulse"); it.tag.addField(FieldKey.ARTISTS, "Echo"); it.commit()
        }
        assertEquals(listOf("Pulse", "Echo"), LocalFiles(library).scan(music.toString(), force = true).single().metadata.artists)
        // A new artist tag drops the ARTISTS list that named the old credits.
        edits.apply(edits.prepareTags(track.id, library.findTrack(track.id)!!.metadata.copy(artist = "Pulse feat. Echo feat. Nova")).id)
        assertEquals(emptyList(), LocalFiles(library).scan(music.toString(), force = true).single().metadata.artists)
        edits.apply(edits.prepareTags(track.id, library.findTrack(track.id)!!.metadata.copy(artist = "Nova")).id)
        val renamed = LocalFiles(library).scan(music.toString(), force = true).single().metadata
        assertEquals("Nova" to emptyList<String>(), renamed.artist to renamed.artists)
    }

    @Test
    fun tagEditsKeepAudioGenresFavoriteAndIdentityInEveryFormat() = withLibrary {
        val fixtureDirectory = fixtureAlbum
        val edits = editor()
        for (name in listOf("01 Northern Light.flac", "02 Long Way Home.mp3", "03 Night Walk.wav")) {
            val audio = directory.resolve(name)
            Files.copy(fixtureDirectory.resolve(name), audio)
            val before = decodedAudioHash(audio)
            val track = LocalFiles(library).scan(audio.toString()).single()
            library.setFavorite(track.id, true)
            val metadata = track.metadata.copy(title = "Edited ${audio.fileName}", artist = "Changed artist",
                album = "Changed album", albumArtist = "Various artists", genres = listOf("Jazz", "Ambient"),
                trackNumber = 7, discNumber = 2)
            val edit = edits.editTags(track.id, metadata)
            val reread = LocalFiles(library).scan(audio.toString()).single()
            assertEquals(metadata, reread.metadata)
            assertEquals(track.id to true, reread.id to reread.favorite)
            assertEquals(before, decodedAudioHash(audio))
            edits.undo(edit.id)
            assertEquals(-1L, Files.mismatch(fixtureDirectory.resolve(name), audio))
        }
    }

    @Test
    fun id3v23TagsWithEmptyFieldsCanBeEdited() = withLibrary {
        val audio = directory.resolve("song.mp3")
        val writer = ProcessBuilder("ffmpeg", "-hide_banner", "-loglevel", "error", "-i",
            testAssets.resolve("fixture.mp3").toString(),
            "-c", "copy", "-id3v2_version", "3", "-metadata", "date=", "-metadata", "track=", "-metadata", "album=",
            "-metadata", "album_artist=", audio.toString())
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        check(writer.waitFor() == 0)
        val original = Files.readAllBytes(audio)
        val track = LocalFiles(library).scan(audio.toString()).single()
        val edits = editor()
        val tags = edits.readTags(track.id)
        assertEquals(listOf("", "", 0, 0), listOf(tags.album, tags.albumArtist, tags.year, tags.trackNumber))
        val metadata = tags.copy(title = "Edited title")
        val edit = edits.editTags(track.id, metadata)
        assertEquals(metadata, edits.readTags(track.id))
        val bulk = edits.editTags(listOf(track.id), TagChanges(album = "", year = 0, trackNumber = 0)).single()
        assertEquals(metadata, edits.readTags(track.id))
        edits.undo(bulk.id); edits.undo(edit.id)
        assertEquals(-1L, java.util.Arrays.mismatch(original, Files.readAllBytes(audio)).toLong())
    }

    @Test
    fun id3v23GenresKeepTheirParenthesesAndResolveNumberedOnes() = withLibrary {
        val edits = editor()
        for ((index, genre) in listOf("Techno (Peak Time / Driving)" to "Techno (Peak Time / Driving)", "(18)" to "Techno", "18" to "Techno",
            "(rx)" to "Remix").withIndex()) {
            val audio = directory.resolve("song-$index.mp3")
            val writer = ProcessBuilder("ffmpeg", "-hide_banner", "-loglevel", "error", "-i",
                testAssets.resolve("fixture.mp3").toString(),
                "-c", "copy", "-id3v2_version", "3", "-metadata", "genre=${genre.first}", audio.toString())
                .redirectError(ProcessBuilder.Redirect.INHERIT).start()
            check(writer.waitFor() == 0)
            val track = LocalFiles(library).scan(audio.toString()).single()
            assertEquals(listOf(genre.second), track.metadata.genres)
            // Editing another field writes the genres back.
            edits.editTags(track.id, edits.readTags(track.id).copy(title = "Edited title"))
            assertEquals(listOf(genre.second), LocalFiles(library).scan(audio.toString()).single().metadata.genres)
        }
    }

    /** Local edits whose rescans can be made to fail, as a server's can. */
    private class UnreliableScans(store: MusicStore, val library: MusicLibrary, directory: Path) {
        var failing = false
        /** The file whose scan fails although the others work. */
        var unreadable: Path? = null
        var scans = 0
        private val files = LocalFiles(library)
        val edits = LocalFileEdits(store, library, directory.resolve("edits").toString(), localSources = object : LocalSources by files {
            override suspend fun scan(location: String, force: Boolean, onProgress: suspend (LocalScanProgress) -> Unit): List<Track> {
                if (failing || location == unreadable?.toString()) throw java.io.IOException("Rescan failed")
                scans++
                return files.scan(location, force, onProgress)
            }
        })
        suspend fun import(file: Path) = files.scan(file.toString()).single()
        /** Runs [action] with a failing rescan and returns the edit it recorded anyway. */
        suspend fun withoutRescan(action: suspend () -> Unit): LocalFileEdit {
            failing = true
            assertEquals("Rescan failed", assertFailsWith<java.io.IOException> { action() }.message)
            failing = false
            return edits.history().last()
        }
        suspend fun restart() { edits.recover(); edits.repeatScans() }
    }

    private fun withUnreliableScans(test: suspend UnreliableScans.(directory: Path) -> Unit) = runBlocking {
        val directory = Files.createTempDirectory("local-edit-scan")
        val store = openMusicStore(directory.resolve("library.db").toString())
        try { UnreliableScans(store, MusicLibrary(store), directory).test(directory) }
        finally { store.close(); directory.toFile().deleteRecursively() }
    }
    private fun fixture(name: String) = testAssets.resolve(name)

    @Test
    fun anEditIsRecordedWhenItsRescanFailsAndTheNextStartRepeatsIt() = withUnreliableScans { directory ->
        val audio = Files.copy(fixture("fixture.flac"), directory.resolve("song.flac"))
        val track = import(audio)
        suspend fun unscanned(action: suspend () -> Unit): LocalFileEdit {
            val edit = withoutRescan(action)
            failing = true
            restart()
            assertEquals(edit, edits.history().last())
            failing = false
            scans = 0
            repeat(2) { restart() }
            assertEquals(1, scans)
            return edit
        }
        for (action in listOf<suspend () -> Unit>({ edits.editTags(track.id, track.metadata.copy(title = "Edited")) },
            { edits.rename(track.id, "renamed.flac") }, { edits.delete(track.id) })) {
            val edit = unscanned(action)
            assertEquals(true, edit.applied && !edit.undone)
            assertEquals(if (edit.operation == FileEditOperation.CONTENT) "Edited" else "Northern Light", library.findTrack(track.id)!!.metadata.title)
            assertEquals(true, unscanned { edits.undo(edit.id) }.undone)
            assertEquals(-1L, Files.mismatch(fixture("fixture.flac"), audio))
            val restored = library.findTrack(track.id)!!
            assertEquals("Northern Light" to true, restored.metadata.title to restored.sources.single().available)
        }
    }

    @Test
    fun aRenameThatOnlyMissesItsRescanIsNotTakenForAnInterruptedOne() = withUnreliableScans { directory ->
        val audio = Files.copy(fixture("fixture.flac"), directory.resolve("song.flac"))
        val track = import(audio)
        val rename = withoutRescan { edits.rename(track.id, "renamed.flac") }
        val tags = edits.editTags(track.id, track.metadata.copy(title = "Edited later"))
        restart()
        assertEquals(emptyList(), edits.history().filter { it.needsRecovery })
        assertEquals("Edited later", library.findTrack(track.id)!!.metadata.title)
        for (edit in listOf(tags, rename)) edits.undo(edit.id)
        assertEquals(-1L, Files.mismatch(fixture("fixture.flac"), audio))
    }

    @Test
    fun aRescanThatKeepsFailingDoesNotHoldUpTheRecoveryOfOtherFiles() = withUnreliableScans { directory ->
        val track = import(Files.copy(fixture("fixture.flac"), directory.resolve("song.flac")))
        val edit = edits.editTags(track.id, track.metadata.copy(title = "Edited"))
        withoutRescan { edits.undo(edit.id) }
        val file = Files.copy(fixture("fixture.mp3"), directory.resolve("other.mp3"))
        val other = import(file)
        // The app was closed after the file was replaced and before that was recorded.
        val interrupted = edits.prepareTags(other.id, other.metadata.copy(title = "Interrupted"))
        Files.move(Path.of(interrupted.stagedPath), file, StandardCopyOption.REPLACE_EXISTING)
        failing = true
        restart()
        assertEquals(true, edits.history().single { it.id == interrupted.id }.applied)
        failing = false
        restart()
        assertEquals("Interrupted", library.findTrack(other.id)!!.metadata.title)
        assertEquals("Northern Light", library.findTrack(track.id)!!.metadata.title)
    }

    @Test
    fun aFileThatCannotBeRescannedDoesNotHoldUpTheRescansOfOthers() = withUnreliableScans { directory ->
        val files = listOf("fixture.flac", "fixture.mp3").map { Files.copy(fixture(it), directory.resolve(it)) }
        val tracks = files.map { import(it) }
        for (track in tracks) withoutRescan { edits.editTags(track.id, track.metadata.copy(title = "Edited")) }
        unreadable = files.first()
        restart()
        assertEquals(listOf(files.first().toString(), ""), edits.history().map { it.pendingScan })
        assertEquals("Edited", library.findTrack(tracks.last().id)!!.metadata.title)
    }

    @Test
    fun aRepeatedRescanDoesNotAddAFolderThatTookTheFilesPlace() = withUnreliableScans { directory ->
        val audio = Files.copy(fixture("fixture.flac"), directory.resolve("song.flac"))
        val track = import(audio)
        withoutRescan { edits.editTags(track.id, track.metadata.copy(title = "Edited")) }
        Files.delete(audio)
        Files.copy(fixture("fixture.mp3"), Files.createDirectory(audio).resolve("unrelated.mp3"))
        restart()
        assertEquals(emptyList(), library.localRoots())
        assertEquals(listOf(track.id), library.tracks().map { it.id })
    }

    @Test
    fun trimmingKeepsAnEditWhosePreparedCopyCannotBeDeleted() = withUnreliableScans { directory ->
        val track = import(Files.copy(fixture("fixture.flac"), directory.resolve("song.flac")))
        val edit = withoutRescan { edits.editTags(track.id, track.metadata.copy(title = "Edited")) }
        val blocker = Files.createFile(Files.createDirectory(Path.of(edit.stagedPath)).resolve("open"))
        edits.trimHistory(0, 0)
        assertEquals(listOf(edit), edits.history())
        assertEquals(true, Files.exists(Path.of(edit.backupPath)))
        Files.delete(blocker)
        edits.trimHistory(0, 0)
        assertEquals(emptyList(), edits.history())
        for (path in listOf(edit.stagedPath, edit.backupPath)) assertEquals(false, Files.exists(Path.of(path)))
    }

    @Test
    fun undoRefusesToOverwriteAFileThatAnotherApplicationChanged() = withLibrary {
        val audio = Files.copy(northernLight, directory.resolve("song.flac"))
        val track = LocalFiles(library).scan(audio.toString()).single()
        val edits = editor()
        val edit = edits.editTags(track.id, track.metadata.copy(title = "Nevumi title"))
        val external = directory.resolve("external.flac")
        val writer = ProcessBuilder("ffmpeg", "-hide_banner", "-loglevel", "error", "-i", audio.toString(),
            "-c", "copy", "-metadata", "title=External title", external.toString())
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        check(writer.waitFor() == 0)
        Files.copy(external, audio, StandardCopyOption.REPLACE_EXISTING)
        assertFailsWith<IllegalStateException> { edits.undo(edit.id) }
        assertEquals(-1L, Files.mismatch(external, audio))
        assertEquals(false, edits.history().single().undone)
    }

    private fun decodedAudioHash(file: Path): String {
        val process = ProcessBuilder("ffmpeg", "-hide_banner", "-loglevel", "error", "-i", file.toString(),
            "-vn", "-f", "hash", "-hash", "sha256", "-").redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
        check(process.waitFor() == 0) { "The audio must remain decodable" }
        return output
    }

    private class SimulatedProcessExit : Error("The provider process exited")
}
