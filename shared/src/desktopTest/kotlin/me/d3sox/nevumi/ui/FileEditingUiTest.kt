package me.d3sox.nevumi.ui

import me.d3sox.nevumi.testing.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.library.*
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import kotlinx.coroutines.runBlocking
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class FileEditingUiTest {
    private fun TestLibrary.copiedSong(): Path = Files.copy(northernLight, directory.resolve("song.flac"))

    /** Copies the songs of the fixture album and adds them to the library by title. */
    private fun TestLibrary.copiedAlbum(): Map<String, Track> {
        val music = Files.createDirectory(directory.resolve("music"))
        for (name in listOf("01 Northern Light.flac", "02 Long Way Home.mp3", "03 Night Walk.wav")) Files.copy(fixtureAlbum.resolve(name), music.resolve(name))
        return runBlocking { LocalFiles(library).scan(music.toString()) }.associateBy { it.metadata.title }
    }

    private fun TestLibrary.editingApp() = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"),
        fileEdits = LocalFileEdits(store, library, directory.resolve("edits").toString()), preferences = MusicPreferences(store).withOptionsButtons()).closing()

    private fun ComposeUiTest.openFileAction(action: String, song: String = "Northern Light") {
        onNodeWithContentDescription("Track options: $song").performClick()
        onNodeWithText("File actions").performClick()
        onNodeWithText(action).performClick()
    }

    @Test
    fun editingALinkedSongStartsWithTheTagsInItsLocalFileAndKeepsUnchangedFields() = withUiLibrary {
        val audio = copiedSong()
        val track = runBlocking {
            val server = library.importTrack(TrackMetadata("Server title", "Server artist", "Server album"),
                TrackSource("server:song", SourceKind.SERVER, "song"))
            library.importTrack(TrackMetadata("Northern Light", "Fixture Artist", "Fixture Album"),
                TrackSource("local:$audio", SourceKind.LOCAL, audio.toString()), linkTo = server.id)
        }
        val controller = editingApp()
        runComposeUiTest {
            setContent { MusicPlayerApp(controller) }
            waitForStartup(controller)
            openFileAction("Edit tags", "Server title")
            waitUntil(timeoutMillis = 3_000) {
                onAllNodes(hasText("Northern Light") and hasSetTextAction()).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText("Nevumi can't write to the copy on your server.", substring = true).assertIsDisplayed()
            onNode(hasText("Artist") and hasSetTextAction()).assertTextContains("Fixture Artist")
            onNode(hasText("Album") and hasSetTextAction()).performTextReplacement("Edited local album")
            onNodeWithText("Save changes").performClick()
            waitUntil(timeoutMillis = 5_000) { controller.state.value.fileEdits.any { it.applied } }
            val tags = AudioFileIO.read(audio.toFile()).tag
            assertEquals("Northern Light", tags.getFirst(FieldKey.TITLE))
            assertEquals("Fixture Artist", tags.getFirst(FieldKey.ARTIST))
            assertEquals("Edited local album", tags.getFirst(FieldKey.ALBUM))
            assertEquals(2024, controller.state.value.tracks.single().metadata.year)
            assertEquals(track.id, controller.state.value.tracks.single().id)
        }
    }

    @Test
    fun swipingBetweenSongAndFileActionsKeepsTheCoverVisible() = withUiLibrary {
        val audio = copiedSong()
        runBlocking { library.importTrack(TrackMetadata("Northern Light", "Fixture Artist", "Fixture Album"),
            TrackSource("local:$audio", SourceKind.LOCAL, audio.toString())) }
        val controller = editingApp()
        runComposeUiTest {
            setContent { MusicPlayerApp(controller) }
            waitForStartup(controller)
            onNodeWithContentDescription("Track options: Northern Light").performClick()
            fun coverOffset() = onNodeWithTag("track-action-artwork").getUnclippedBoundsInRoot().top -
                onNodeWithTag("track-actions").getUnclippedBoundsInRoot().top
            waitForIdle()
            val songActionsCover = coverOffset()
            onNodeWithText("Play next").performTouchInput { swipe(center, center.copy(y = center.y - 600f), 300) }
            onNodeWithText("Edit tags").assertIsDisplayed()
            onNodeWithText("Play next").assertDoesNotExist()
            onNodeWithTag("track-action-artwork").assertIsDisplayed()
            assertEquals(songActionsCover.value, coverOffset().value, .5f)
            onNodeWithText("Edit tags").performTouchInput { swipe(center, center.copy(y = center.y + 600f), 300) }
            onNodeWithText("Play next").assertIsDisplayed()
            onNodeWithText("Edit tags").assertDoesNotExist()
            onNodeWithText("File actions").performClick()
            onNodeWithTag("track-action-artwork").assertIsDisplayed()
            onNodeWithContentDescription("Back to song actions").performClick()
            onNodeWithText("Play next").assertIsDisplayed()
            onNodeWithContentDescription("Back to song actions").assertDoesNotExist()
        }
    }

    @Test
    fun anUnappliedEditCanBeDiscardedAfterRestartWithoutChangingTheSong() = withUiLibrary {
        val audio = copiedSong()
        val track = runBlocking { LocalFiles(library).scan(audio.toString()).single() }
        val prepared = runBlocking { LocalFileEdits(store, library, directory.resolve("edits").toString())
            .prepareTags(track.id, track.metadata.copy(title = "Unsaved title")) }
        reopen()
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"),
            fileEdits = LocalFileEdits(store, library, directory.resolve("edits").toString())).closing()
        runComposeUiTest {
            setContent { MusicPlayerApp(controller) }
            waitForStartup(controller)
            onNodeWithContentDescription("Settings").performClick()
            onNodeWithText("Files & recovery").performScrollTo().performClick()
            onNodeWithText("Review interrupted edit").performClick()
            onNodeWithText("Discard prepared edit").performClick()
            waitUntil(timeoutMillis = 5_000) { controller.state.value.fileEdits.isEmpty() }
            assertEquals(-1L, Files.mismatch(northernLight, audio))
            assertEquals(false, File(prepared.backupPath).exists())
            assertEquals(false, File(prepared.stagedPath).exists())
            assertEquals(track.id, controller.state.value.tracks.single().id)
        }
    }

    @Test
    fun deletingAFileRequiresConfirmationAndTheTrackMenuCanRestoreIt() = withUiLibrary {
        val audio = copiedSong()
        val track = runBlocking { LocalFiles(library).scan(audio.toString()).single() }
        val controller = editingApp()
        runComposeUiTest {
            setContent { MusicPlayerApp(controller) }
            waitForStartup(controller)
            openFileAction("Delete local file")
            onNodeWithText("Delete local file?").assertIsDisplayed()
            assertEquals(-1L, Files.mismatch(northernLight, audio))
            onNodeWithText("Cancel").performClick()
            assertEquals(-1L, Files.mismatch(northernLight, audio))
            openFileAction("Delete local file")
            onNodeWithText("Delete", substring = false).performClick()
            waitUntil(timeoutMillis = 5_000) { controller.state.value.fileEdits.any { it.applied } }
            assertFalse(Files.exists(audio))
            onNodeWithText("Local file deleted").assertIsDisplayed()
            openFileAction("Undo file edit")
            waitUntil(timeoutMillis = 5_000) { controller.state.value.fileEdits.single().undone }
            assertEquals(-1L, Files.mismatch(northernLight, audio))
            assertEquals(true, controller.state.value.tracks.single { it.id == track.id }.sources.single().available)
        }
    }

    @Test
    fun aMusicFileCanBeRenamedAndRestoredThroughTheTrackMenu() = withUiLibrary {
        val audio = copiedSong()
        val track = runBlocking { LocalFiles(library).scan(audio.toString()).single() }
        val controller = editingApp()
        runComposeUiTest {
            setContent { MusicPlayerApp(controller) }
            waitForStartup(controller)
            openFileAction("Rename file")
            waitUntil(timeoutMillis = 3_000) { onAllNodes(hasText("song.flac") and hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
            onNode(hasText("File name") and hasSetTextAction()).performTextReplacement("My song.flac")
            onNodeWithText("Rename", substring = false).performClick()
            waitUntil(timeoutMillis = 5_000) { controller.state.value.fileEdits.any { it.applied } }
            assertEquals(track.id, controller.state.value.tracks.single().id)
            assertEquals(-1L, Files.mismatch(northernLight, directory.resolve("My song.flac")))
            openFileAction("Undo file edit")
            waitUntil(timeoutMillis = 5_000) { controller.state.value.fileEdits.single().undone }
            assertEquals(-1L, Files.mismatch(northernLight, audio))
        }
    }

    @Test
    fun aChosenImageCanBeEmbeddedAndUndoneThroughTheTrackMenu() = withUiLibrary {
        val audio = copiedSong()
        val track = runBlocking { LocalFiles(library).scan(audio.toString()).single() }
        val image = Files.readAllBytes(testAssets.resolve("cover.png"))
        val controller = editingApp()
        runComposeUiTest {
            setContent { MusicPlayerApp(controller, artworkPicker = ArtworkPicker { image }) }
            waitForStartup(controller)
            openFileAction("Replace artwork")
            waitUntil(timeoutMillis = 5_000) { controller.state.value.fileEdits.any { it.applied } }
            assertTrue(AudioFileIO.read(audio.toFile()).tag.firstArtwork.binaryData.contentEquals(image))
            openFileAction("Undo file edit")
            waitUntil(timeoutMillis = 5_000) { controller.state.value.fileEdits.single().undone }
            assertEquals(-1L, Files.mismatch(northernLight, audio))
        }
    }

    @Test
    fun successfulBulkEditsRemainVisibleForUndoWhenAnotherFileFails() = withUiLibrary {
        val tracks = copiedAlbum()
        val controller = editingApp()
        runComposeUiTest {
            setContent { MusicPlayerApp(controller) }
            waitForStartup(controller)
            onNodeWithContentDescription("Track options: Northern Light").performClick()
            onNodeWithText("Select song").performClick()
            for (title in listOf("Long Way Home", "Night Walk")) onNodeWithTag("track-row:${tracks.getValue(title).id}").performClick()
            onNodeWithText("3 songs selected").assertIsDisplayed()
            onNodeWithContentDescription("Selection actions").performClick()
            onNodeWithText("Edit tags").performClick()
            onNodeWithText("Change album").performClick()
            onNode(hasText("Album") and hasSetTextAction()).performTextReplacement("Shared album")
            Files.delete(directory.resolve("music/02 Long Way Home.mp3"))
            onNodeWithText("Save changes").performClick()
            waitUntil(timeoutMillis = 5_000) { controller.state.value.error != null && controller.state.value.fileEdits.count { it.applied } == 2 }
            assertTrue(controller.state.value.error!!.contains("02 Long Way Home.mp3"))
            onNodeWithText("Cancel").performClick()
            onNodeWithText("3 songs selected").assertIsDisplayed()
            onNodeWithContentDescription("Clear selection").performClick()
            onNodeWithContentDescription("Track options: Northern Light").performClick()
            onNodeWithText("File actions").performClick()
            onNodeWithText("Undo file edit").assertIsDisplayed()
        }
    }

    @Test
    fun selectingTwoSongsLetsTheirAlbumChangeTogetherWithoutChangingTheOtherSong() = withUiLibrary {
        val tracks = copiedAlbum()
        val controller = editingApp()
        runComposeUiTest {
            setContent { MusicPlayerApp(controller) }
            waitForStartup(controller)
            onNodeWithContentDescription("Track options: Northern Light").performClick()
            onNodeWithText("Select song").performClick()
            onNodeWithTag("track-row:${tracks.getValue("Long Way Home").id}").performClick()
            onNodeWithText("2 songs selected").assertIsDisplayed()
            onNodeWithContentDescription("Selection actions").performClick()
            onNodeWithText("Edit tags").performClick()
            onNodeWithText("Change album").performClick()
            onNode(hasText("Album") and hasSetTextAction()).performTextReplacement("Shared album")
            onNodeWithText("Change year").performScrollTo().performClick()
            onNode(hasText("Year") and hasSetTextAction()).performScrollTo().performTextReplacement("2026")
            onNodeWithText("Save changes").performClick()
            waitUntil(timeoutMillis = 5_000) { controller.state.value.fileEdits.count { it.applied && !it.undone } == 2 }
        }
        val albums = runBlocking { library.tracks() }.associate { it.metadata.title to it.metadata.album }
        assertEquals(mapOf("Northern Light" to "Shared album", "Long Way Home" to "Shared album", "Night Walk" to "Fixture Album"), albums)
        val years = runBlocking { library.tracks() }.associate { it.metadata.title to it.metadata.year }
        assertEquals(mapOf("Northern Light" to 2026, "Long Way Home" to 2026, "Night Walk" to 2024), years)
    }

    @Test
    fun anInterruptedEditIsOfferedForReviewAndRestorationWhenTheAppReopens() = withUiLibrary {
        val audio = copiedSong()
        class ProcessExit : Error()
        val interruptedProvider = object : FileEditAccess by FileSystemEditAccess {
            override suspend fun replace(location: String, staged: File, originalHash: String?) {
                Files.write(Path.of(location), staged.inputStream().use { it.readNBytes(128) })
                throw ProcessExit()
            }
        }
        runBlocking {
            val track = LocalFiles(library).scan(audio.toString()).single()
            val edits = LocalFileEdits(store, library, directory.resolve("edits").toString(), files = interruptedProvider)
            assertFailsWith<ProcessExit> { edits.editTags(track.id, track.metadata.copy(title = "Interrupted edit")) }
        }
        reopen()
        val edits = LocalFileEdits(store, library, directory.resolve("edits").toString())
        val controller = MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), fileEdits = edits).closing()
        runComposeUiTest {
            setContent { MusicPlayerApp(controller) }
            waitUntil(timeoutMillis = 15_000) { !controller.state.value.loading && controller.state.value.fileEdits.any { it.needsRecovery } }
            onNodeWithContentDescription("Settings").performClick()
            onNodeWithText("Files & recovery").performScrollTo().performClick()
            onNodeWithText("Review interrupted edit").performClick()
            onNodeWithText("Restore original file").performClick()
            waitUntil(timeoutMillis = 5_000) { controller.state.value.fileEdits.none { it.needsRecovery } }
            onNodeWithText("Review interrupted edit").assertDoesNotExist()
        }
        assertEquals(-1L, Files.mismatch(northernLight, audio))
        assertEquals("Northern Light", runBlocking { library.tracks().single() }.metadata.title)
    }

    @Test
    fun tagsCanBeSavedToTheMusicFileAndUndoneFromTheTrackMenu() = withUiLibrary {
        val audio = copiedSong()
        val track = runBlocking { LocalFiles(library).scan(audio.toString()).single() }
        val controller = editingApp()
        runComposeUiTest {
            setContent { MusicPlayerApp(controller) }
            waitForStartup(controller)
            openFileAction("Edit tags")
            waitUntil(timeoutMillis = 3_000) { onAllNodes(hasText("Year") and hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
            onNode(hasText("Title") and hasSetTextAction()).performTextReplacement("An edited song")
            onNode(hasText("Artist") and hasSetTextAction()).performTextReplacement("Edited artist")
            onNode(hasText("Year") and hasSetTextAction()).performScrollTo().performTextReplacement("10000")
            onNodeWithText("Save changes").assertIsNotEnabled()
            onNode(hasText("Year") and hasSetTextAction()).performTextReplacement("2026")
            onNodeWithText("Save changes").performClick()
            waitUntil(timeoutMillis = 5_000) { controller.state.value.tracks.single().metadata.title == "An edited song" }
            assertEquals("2026", AudioFileIO.read(audio.toFile()).tag.getFirst(FieldKey.YEAR))
            assertEquals(2026, controller.state.value.tracks.single().metadata.year)
            openFileAction("Undo file edit", "An edited song")
            waitUntil(timeoutMillis = 5_000) { controller.state.value.tracks.single().metadata.title == "Northern Light" }
        }
        assertEquals(-1L, Files.mismatch(northernLight, audio))
        assertEquals(track.id, runBlocking { library.tracks().single() }.id)
    }
}
