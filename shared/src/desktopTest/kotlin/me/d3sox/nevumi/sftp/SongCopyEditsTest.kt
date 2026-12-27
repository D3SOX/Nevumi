package me.d3sox.nevumi.sftp

import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.api.createClientPlugin
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.d3sox.nevumi.app.FileEditTarget
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.artwork.ArtworkLibrary
import me.d3sox.nevumi.library.LocalFileEdits
import me.d3sox.nevumi.library.LocalFiles
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.library.TagChanges
import me.d3sox.nevumi.navidrome.NavidromeConnection
import me.d3sox.nevumi.navidrome.ServerCredentials
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.security.CredentialVault
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.storage.openMusicStore
import me.d3sox.nevumi.ui.ArtworkPicker
import me.d3sox.nevumi.ui.MusicPlayerApp
import me.d3sox.nevumi.ui.waitForStartup
import me.d3sox.nevumi.ui.withOptionsButtons
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** Edits of a song that is both on this device and on the server, which change the two files together. */
@OptIn(ExperimentalTestApi::class)
class SongCopyEditsTest {
    private val root = Path.of(System.getProperty("nevumi.testRoot"))
    private val album = root.resolve(".test-environment/sftp-music/Fixture Artist/Fixture Album")
    private val server = album.resolve("01 Northern Light.flac")
    /** Runs when the server is asked to rescan after a file was written. */
    private var onScan: () -> Unit = {}
    private val secrets = mutableMapOf<String, String>()
    /** Starts the app on the library that the last one left behind. */
    private lateinit var start: () -> MusicController
    private lateinit var localEdits: LocalFileEdits
    private lateinit var serverEdits: SftpConnection
    /** The clock that dates the local edits. */
    private var localTime: () -> Long = System::currentTimeMillis
    private val profile by lazy { SftpProfile("127.0.0.1", 14534, System.getProperty("user.name"), root.resolve(".test-environment/sftp-music").toString(),
        Files.readString(root.resolve(".test-environment/sftp-fixture/fingerprint"))) }
    private val authentication by lazy { SftpAuthentication(privateKey = Files.readString(root.resolve(".test-environment/sftp-fixture/client"))) }
    private fun original(extension: String) = root.resolve("androidApp/src/androidTest/assets/fixture.$extension")
    private fun title(file: Path) = AudioFileIO.read(file.toFile()).tag.getFirst(FieldKey.TITLE)
    private fun album(file: Path) = AudioFileIO.read(file.toFile()).tag.getFirst(FieldKey.ALBUM)

    /** Connects to the fixture server with a local copy of "Northern Light" linked to the server's. */
    private fun withSongOnBothSides(test: (controller: MusicController, trackId: String, local: Path) -> Unit) {
        val directory = Files.createTempDirectory("nevumi-song-copies")
        val local = Files.copy(original("flac"), Files.createDirectory(directory.resolve("music")).resolve("local.flac"))
        val store = openMusicStore(directory.resolve("library.db").toString())
        val http = HttpClient(OkHttp) {
            install(createClientPlugin("FixtureScanFailure") {
                onRequest { request, _ -> if (request.url.build().encodedPath.endsWith("/rest/startScan.view")) onScan() }
            })
        }
        val vault = object : CredentialVault {
            override suspend fun save(key: String, secret: String) { secrets[key] = secret }
            override suspend fun read(key: String) = secrets[key]
            override suspend fun delete(key: String) { secrets.remove(key) }
        }
        val library = MusicLibrary(store)
        val navidrome = NavidromeConnection(store, http, vault)
        val files = SftpConnection(store, library, navidrome::client, vault, directory.resolve("server-edits").toString(),
            artwork = ArtworkLibrary(directory.resolve("artwork").toString()))
        localEdits = LocalFileEdits(store, library, directory.resolve("local-edits").toString(), now = { localTime() })
        serverEdits = files
        val trackId = runBlocking {
            val track = LocalFiles(library).scan(local.toString()).single()
            navidrome.connect("http://127.0.0.1:14536", ServerCredentials("fixture", "fixture-password"))
            files.connect(profile, 1, authentication)
            library.tracks().firstOrNull { it.id != track.id && it.metadata.title == "Northern Light" }?.let { library.linkTracks(track.id, it.id) }
            track.id
        }
        start = {
            MusicController(library, PlaybackQueue(store), MpvPlaybackEngine("null"), navidrome, LocalFiles(library),
                fileEdits = localEdits, serverFiles = files,
                preferences = MusicPreferences(store).withOptionsButtons())
        }
        val controller = start()
        val permissions = Files.getPosixFilePermissions(album)
        try {
            runBlocking { withTimeout(10_000) { while (!controller.state.value.started) delay(20) } }
            assertEquals(setOf(SourceKind.LOCAL, SourceKind.SERVER), controller.state.value.tracks.single { it.id == trackId }.sources.map { it.kind }.toSet())
            test(controller, trackId, local)
        } finally {
            onScan = {}
            Files.setPosixFilePermissions(album, permissions)
            local.parent.toFile().setWritable(true)
            runBlocking { controller.closeAndJoin() }
            for ((name, extension) in listOf("01 Northern Light" to "flac", "02 Long Way Home" to "mp3", "03 Night Walk" to "wav"))
                Files.copy(original(extension), album.resolve("$name.$extension"), StandardCopyOption.REPLACE_EXISTING)
            runBlocking {
                val client = navidrome.client()!!
                // The server also scans on its own, and a scan that was already running can have read the files before they were restored.
                withTimeout(60_000) {
                    do client.rescan() while (!client.songs().map { it.metadata.title }.containsAll(listOf("Northern Light", "Long Way Home", "Night Walk")))
                }
                files.disconnect()
            }
            http.close(); store.close(); directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun editingTagsAndArtworkChangesBothFilesAndUndoRevertsBoth() = withSongOnBothSides { controller, _, local ->
        val cover = ByteArrayOutputStream().also { ImageIO.write(BufferedImage(32, 32, BufferedImage.TYPE_INT_RGB), "png", it) }.toByteArray()
        runComposeUiTest {
            setContent { MusicPlayerApp(controller, artworkPicker = ArtworkPicker { cover }) }
            waitForStartup(controller)
            fun fileAction(song: String, action: String) {
                onNodeWithContentDescription("Track options: $song").performClick()
                onNodeWithText("File actions").performClick()
                onNodeWithText(action).performClick()
            }
            fun undo(song: String) {
                fileAction(song, "Undo file edit")
                waitUntil(timeoutMillis = 10_000) { controller.state.value.fileEdits.all { it.undone } }
                assertEquals(-1L, Files.mismatch(original("flac"), server))
                assertEquals(-1L, Files.mismatch(original("flac"), local))
            }
            fileAction("Northern Light", "Edit tags")
            onNodeWithText("Save tags to the files on this device and your server.", substring = true).assertIsDisplayed()
            waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Northern Light") and hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
            onNode(hasText("Title") and hasSetTextAction()).performTextReplacement("Edited in both places")
            onNodeWithText("Save changes").performClick()
            waitUntil(timeoutMillis = 10_000) { controller.state.value.fileEdits.count { it.applied } == 2 }
            assertEquals("Edited in both places", title(server))
            // The app recognizes the local file as the server's by its size, so the two have to stay the same file.
            assertEquals(-1L, Files.mismatch(server, local))
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithContentDescription("Track options: Edited in both places").fetchSemanticsNodes().isNotEmpty() }
            undo("Edited in both places")

            fileAction("Northern Light", "Replace artwork")
            waitUntil(timeoutMillis = 10_000) { controller.state.value.fileEdits.count { it.applied && !it.undone } == 2 }
            for (file in listOf(server, local)) assertContentEquals(cover, AudioFileIO.read(file.toFile()).tag.firstArtwork.binaryData)
            undo("Northern Light")
        }
    }

    @Test
    fun anEditThatFailsForOneCopyLeavesBothUnchanged() = withSongOnBothSides { controller, trackId, local ->
        val metadata = runBlocking { controller.fileTags(trackId) }.copy(title = "Only half saved")
        Files.setPosixFilePermissions(album, Files.getPosixFilePermissions(album) - PosixFilePermission.OWNER_WRITE)
        runBlocking { controller.editTags(trackId, metadata).join() }
        assertEquals(false, controller.state.value.error.isNullOrBlank())
        assertEquals(-1L, Files.mismatch(original("flac"), server))
        assertEquals(-1L, Files.mismatch(original("flac"), local))

        Files.setPosixFilePermissions(album, Files.getPosixFilePermissions(album) + PosixFilePermission.OWNER_WRITE)
        local.parent.toFile().setWritable(false)
        runBlocking { controller.editTags(trackId, metadata).join() }
        assertEquals(false, controller.state.value.error.isNullOrBlank())
        assertEquals(-1L, Files.mismatch(original("flac"), server))
        assertEquals(-1L, Files.mismatch(original("flac"), local))
        assertEquals("Northern Light", controller.state.value.tracks.single { it.id == trackId }.metadata.title)
        assertEquals(emptyList(), controller.state.value.fileEdits.filter { it.applied && !it.undone })
    }

    @Test
    fun aServerEditThatCannotBeTakenBackIsReportedAndCanBeUndone() = withSongOnBothSides { controller, trackId, local ->
        val metadata = runBlocking { controller.fileTags(trackId) }
        val permissions = Files.getPosixFilePermissions(album)
        onScan = { Files.setPosixFilePermissions(album, permissions - PosixFilePermission.OWNER_WRITE) }
        local.parent.toFile().setWritable(false)
        for (save in listOf({ controller.editTags(trackId, metadata.copy(title = "Only on the server")) },
            { controller.editTags(listOf(trackId), TagChanges(title = "Only on the server")) })) {
            runBlocking { save().join() }
            assertContains(controller.state.value.error.orEmpty(), "the file on your server kept the change")
            assertEquals("Only on the server", title(server))
            assertEquals(-1L, Files.mismatch(original("flac"), local))
            Files.setPosixFilePermissions(album, permissions)
            val undo = controller.undoableEdit(controller.state.value.tracks.single { it.id == trackId })!!
            runBlocking { controller.undoFileEdit(undo.id).join() }
            assertEquals(null, controller.state.value.error)
            assertEquals(-1L, Files.mismatch(original("flac"), server))
            Files.setPosixFilePermissions(album, permissions)
        }
    }

    @Test
    fun aServerEditThatWasTakenBackButNotRescannedIsReportedAndRescannedAtTheNextStart() = withSongOnBothSides { controller, trackId, local ->
        fun shownTitle(controller: MusicController) = controller.state.value.tracks.single { it.id == trackId }.metadata.title
        val metadata = runBlocking { controller.fileTags(trackId) }
        local.parent.toFile().setWritable(false)
        for (save in listOf({ controller.editTags(trackId, metadata.copy(title = "Only for a moment")) },
            { controller.editTags(listOf(trackId), TagChanges(title = "Only for a moment")) })) {
            var scans = 0
            onScan = { if (++scans > 1) throw IOException("Fixture disconnected") }
            runBlocking { save().join() }
            assertContains(controller.state.value.error.orEmpty(), "can still show the changed tags until its next rescan")
            for (file in listOf(server, local)) assertEquals(-1L, Files.mismatch(original("flac"), file))
            assertEquals("Only for a moment", shownTitle(controller))
        }
        onScan = {}
        runBlocking { controller.closeAndJoin() }
        val restarted = start()
        try { runBlocking { withTimeout(20_000) { while (!restarted.state.value.started || shownTitle(restarted) != "Northern Light") delay(20) } } }
        finally { runBlocking { restarted.closeAndJoin() } }
    }

    @Test
    fun aSongCannotBeLinkedToAnotherBetweenTheTwoHalvesOfItsSave() = withSongOnBothSides { controller, trackId, local ->
        val other = controller.state.value.tracks.single { it.metadata.title == "Night Walk" }.id
        var refusal: String? = null
        onScan = {
            onScan = {}
            runBlocking { controller.linkTracks(other, trackId).join() }
            refusal = controller.state.value.error
        }
        runBlocking { controller.editTags(trackId, controller.fileTags(trackId).copy(title = "In both places")).join() }
        assertEquals("Finish or recover the file edit before linking these songs", refusal)
        for (file in listOf(server, local)) assertEquals("In both places", title(file))
        runBlocking { controller.linkTracks(other, trackId).join() }
        assertEquals(null, controller.state.value.error)
        assertEquals(emptyList(), controller.state.value.tracks.filter { it.id == trackId })
    }

    @Test
    fun undoLimitsLeaveTheEditsOfASongAloneWhileItIsSavedOrUndone() = withSongOnBothSides { controller, trackId, local ->
        val metadata = runBlocking { controller.fileTags(trackId) }
        // The local edit asks for the time after the server's half is done, when nothing else keeps its record.
        var trims = 0
        localTime = { runBlocking { serverEdits.trimHistory(0, 0) }; trims++; System.currentTimeMillis() }
        // With this folder the local edit gets as far as replacing the file.
        Files.createDirectory(local.resolveSibling(".nevumi-edits"))
        local.parent.toFile().setWritable(false)
        var saves = 0
        for (save in listOf({ controller.editTags(trackId, metadata.copy(title = "Only for a moment")) },
            { controller.editTags(listOf(trackId), TagChanges(title = "Only for a moment")) })) {
            runBlocking { save().join() }
            assertEquals(++saves, trims)
            assertEquals(false, controller.state.value.error.isNullOrBlank())
            for (file in listOf(server, local)) assertEquals(-1L, Files.mismatch(original("flac"), file))
        }
        localTime = System::currentTimeMillis
        local.parent.toFile().setWritable(true)
        runBlocking { controller.editTags(trackId, metadata.copy(title = "In both places")).join() }
        onScan = { runBlocking { localEdits.trimHistory(0, 0) } }
        runBlocking { controller.undoFileEdit(controller.undoableEdit(controller.state.value.tracks.single { it.id == trackId })!!.id).join() }
        assertEquals(null, controller.state.value.error)
        for (file in listOf(server, local)) assertEquals(-1L, Files.mismatch(original("flac"), file))
    }

    @Test
    fun undoGoesByTheBackupsThatAreLeftWhenItStarts() = withSongOnBothSides { controller, trackId, local ->
        fun save() = runBlocking { controller.editTags(trackId, controller.fileTags(trackId).copy(title = "In both places")).join() }
        fun undo() = controller.undoFileEdit(controller.undoableEdit(controller.state.value.tracks.single { it.id == trackId })!!.id)
        save()
        // Trimming asks for the time once it knows which edits it may remove.
        lateinit var undo: Job
        localTime = {
            localTime = System::currentTimeMillis
            undo = undo()
            runBlocking { withTimeout(10_000) { while (title(server) != "Northern Light") delay(20) } }
            System.currentTimeMillis()
        }
        runBlocking { localEdits.trimHistory(0, 0); undo.join() }
        assertEquals(null, controller.state.value.error)
        for (file in listOf(server, local)) assertEquals(-1L, Files.mismatch(original("flac"), file))

        save()
        runBlocking { localEdits.trimHistory(0, 0); undo().join() }
        assertEquals("File edit is missing", controller.state.value.error)
        for (file in listOf(server, local)) assertEquals("In both places", title(file))
        runBlocking { undo().join() }
        assertContains(controller.state.value.error.orEmpty(), "Only the file on your server was restored.")
        assertEquals("Northern Light", title(server))
    }

    @Test
    fun undoingAnEditAgainLeavesTheSongsOtherCopyAlone() = withSongOnBothSides { controller, trackId, local ->
        runBlocking {
            controller.editTags(trackId, controller.fileTags(trackId).copy(title = "In both places")).join()
            fun undoable() = controller.undoableEdit(controller.state.value.tracks.single { it.id == trackId })!!.id
            controller.disconnectServerFiles()
            val edit = undoable()
            controller.undoFileEdit(edit).join()
            assertEquals(null, controller.state.value.error)
            controller.connectServerFiles(profile, 1, authentication)
            controller.undoFileEdit(edit).join()
            assertEquals(null, controller.state.value.error)
            assertEquals(listOf("In both places", "Northern Light"), listOf(server, local).map(::title))
            controller.undoFileEdit(undoable()).join()
            assertEquals(null, controller.state.value.error)
            assertEquals("Northern Light", title(server))
        }
    }

    @Test
    fun undoWaitsForTheRestOfASaveAndCanBeRequestedTwice() = withSongOnBothSides { controller, trackId, local ->
        lateinit var undos: List<Job>
        // A refresh while the server rescans already puts the first half of the save into the song's menu.
        onScan = {
            onScan = {}
            runBlocking { controller.reload().join() }
            val edit = controller.undoableEdit(controller.state.value.tracks.single { it.id == trackId })!!
            undos = List(2) { controller.undoFileEdit(edit.id) }
        }
        runBlocking {
            controller.editTags(trackId, controller.fileTags(trackId).copy(title = "In both places")).join()
            undos.joinAll()
        }
        assertEquals(listOf("Northern Light", "Northern Light"), listOf(server, local).map(::title))
        assertEquals(null, controller.state.value.error)
        assertEquals(listOf(true, true), controller.state.value.fileEdits.map { it.undone })
    }

    @Test
    fun onlyAnUnreachableServerHoldsUpTheRescansOfOtherSongs() = withSongOnBothSides { controller, trackId, _ ->
        val other = controller.state.value.tracks.single { it.metadata.title == "Night Walk" }.id
        var scans = 0
        onScan = { scans++; throw IOException("Fixture disconnected") }
        fun pending() = runBlocking { serverEdits.history().filter { it.pendingScan.isNotEmpty() }.map { it.trackId } }
        for (id in listOf(trackId, other)) runBlocking { controller.editTags(id, controller.fileTags(id).copy(title = "Edited")).join() }
        assertEquals(listOf(trackId, other), pending())
        scans = 0
        runBlocking { serverEdits.repeatScans() }
        assertEquals(1, scans)
        assertEquals(listOf(trackId, other), pending())

        // Navidrome finishes both scans, but the first song's file can't be opened to read its artwork.
        onScan = { scans++ }
        val permissions = Files.getPosixFilePermissions(server)
        Files.setPosixFilePermissions(server, emptySet())
        try { runBlocking { serverEdits.repeatScans() } } finally { Files.setPosixFilePermissions(server, permissions) }
        assertEquals(3, scans)
        assertEquals(listOf(trackId), pending())
        runBlocking { serverEdits.repeatScans() }
        assertEquals(emptyList(), pending())
    }

    @Test
    fun undoSaysWhenOnlyTheServerFileCouldBeRestored() = withSongOnBothSides { controller, trackId, local ->
        runBlocking { controller.editTags(trackId, controller.fileTags(trackId).copy(title = "In both places")).join() }
        val edited = Files.readAllBytes(local)
        Files.write(local, byteArrayOf(0), java.nio.file.StandardOpenOption.APPEND)
        fun undo() = runBlocking { controller.undoFileEdit(controller.undoableEdit(controller.state.value.tracks.single { it.id == trackId })!!.id).join() }
        undo()
        assertContains(controller.state.value.error.orEmpty(), "Undo would overwrite those changes. (the file on your server was already restored)")
        assertEquals("Northern Light", title(server))
        assertEquals("In both places", title(local))
        // Trying again only concerns the file on this device.
        undo()
        assertEquals("The music file changed outside Nevumi. Undo would overwrite those changes.", controller.state.value.error)
        Files.write(local, edited)
        undo()
        assertEquals(null, controller.state.value.error)
        for (file in listOf(server, local)) assertEquals(-1L, Files.mismatch(original("flac"), file))
    }

    @Test
    fun undoLeavesBothFilesEditedWhenTheServerCannotRestoreItsOwn() = withSongOnBothSides { controller, trackId, local ->
        // The server's file goes first even when the clock was set back between the two writes.
        localTime = { System.currentTimeMillis() - 60_000 }
        runBlocking { controller.editTags(trackId, controller.fileTags(trackId).copy(title = "In both places")).join() }
        val permissions = Files.getPosixFilePermissions(album)
        Files.setPosixFilePermissions(album, permissions - PosixFilePermission.OWNER_WRITE)
        fun undo() = runBlocking { controller.undoFileEdit(controller.undoableEdit(controller.state.value.tracks.single { it.id == trackId })!!.id).join() }
        undo()
        assertEquals(false, controller.state.value.error.isNullOrBlank())
        for (file in listOf(server, local)) assertEquals("In both places", title(file))
        Files.setPosixFilePermissions(album, permissions)
        undo()
        assertEquals(null, controller.state.value.error)
        for (file in listOf(server, local)) assertEquals(-1L, Files.mismatch(original("flac"), file))
    }

    @Test
    fun undoSaysWhenTheStorageLimitRemovedTheBackupOfOneCopy() = withSongOnBothSides { controller, trackId, local ->
        // The local backups are whole files and the server's only tags, so just the older local one is over the limit.
        controller.updatePreferences { it.copy(undoBackupBytes = Files.size(local) * 3 / 2) }
        runBlocking {
            withTimeout(5_000) { while (controller.state.value.preferences.undoBackupBytes != Files.size(original("flac")) * 3 / 2) delay(20) }
            for (title in listOf("First", "Second")) controller.editTags(trackId, controller.fileTags(trackId).copy(title = title)).join()
            fun undo() = controller.undoFileEdit(controller.undoableEdit(controller.state.value.tracks.single { it.id == trackId })!!.id)
            undo().join()
            assertEquals(null, controller.state.value.error)
            for (file in listOf(server, local)) assertEquals("First", title(file))
            undo().join()
        }
        assertContains(controller.state.value.error.orEmpty(), "Only the file on your server was restored.")
        assertEquals("Northern Light", title(server))
        assertEquals("First", title(local))
    }

    @Test
    fun theLocalFileFollowsAServerFileThatWasWrittenButNotRescanned() = withSongOnBothSides { controller, trackId, local ->
        val copies = listOf(server, local)
        val metadata = runBlocking { controller.fileTags(trackId) }
        onScan = { throw IOException("Fixture disconnected") }
        runBlocking { controller.editTags(trackId, metadata.copy(title = "Not rescanned")).join() }
        assertEquals(false, controller.state.value.error.isNullOrBlank())
        for (file in copies) assertEquals("Not rescanned", title(file))
        runBlocking { controller.editTags(listOf(trackId), TagChanges(album = "Not rescanned either")).join() }
        assertContains(controller.state.value.error.orEmpty(), "0 songs saved. 1 edits failed")
        for (file in copies) assertEquals("Not rescanned either", album(file))
        fun undo() = runBlocking { controller.undoFileEdit(controller.state.value.fileEdits.last { it.applied && !it.undone }.id).join() }
        undo()
        assertContains(controller.state.value.error.orEmpty(), "Could not complete the music server request")
        for (file in copies) assertEquals("Fixture Album", album(file))
        onScan = {}
        undo()
        assertEquals(null, controller.state.value.error)
        for (file in copies) assertEquals(-1L, Files.mismatch(original("flac"), file))
        assertEquals(true, controller.state.value.fileEdits.all { it.undone })

        runBlocking { controller.deleteFile(trackId, FileEditTarget.SERVER).join() }
        assertEquals(false, Files.exists(server))
        onScan = { throw IOException("Fixture disconnected") }
        undo()
        assertEquals(-1L, Files.mismatch(original("flac"), server))
        assertEquals(true, controller.state.value.fileEdits.all { it.undone })
    }

    @Test
    fun aBulkEditChangesEveryCopyAndSkipsOnlySongsThatFail() = withSongOnBothSides { controller, trackId, local ->
        val deviceOnly = Files.createDirectory(local.parent.resolveSibling("device-only")).resolve("device-only.flac")
        Files.copy(original("flac"), deviceOnly)
        AudioFileIO.read(deviceOnly.toFile()).also {
            it.tag.setField(FieldKey.TITLE, "Only on this device")
            for (key in listOf(FieldKey.MUSICBRAINZ_TRACK_ID, FieldKey.MUSICBRAINZ_RELEASEID)) it.tag.deleteField(key)
            it.commit()
        }
        runBlocking { controller.importSource(deviceOnly.toString()).join() }
        val songs = controller.state.value.tracks.map { it.id }
        assertEquals(4, songs.size)
        runBlocking { controller.editTags(songs, TagChanges(album = "Everywhere")).join() }
        assertEquals(null, controller.state.value.error)
        val copies = listOf(server, local)
        val others = listOf(album.resolve("02 Long Way Home.mp3"), album.resolve("03 Night Walk.wav"), deviceOnly)
        for (file in copies + others) assertEquals("Everywhere", album(file))

        local.parent.toFile().setWritable(false)
        runBlocking { controller.editTags(songs, TagChanges(album = "Not everywhere")).join() }
        assertContains(controller.state.value.error.orEmpty(), "3 songs saved. 1 edits failed")
        for (file in others) assertEquals("Not everywhere", album(file))
        for (file in copies) assertEquals("Everywhere", album(file))

        local.parent.toFile().setWritable(true)
        val edit = controller.state.value.fileEdits.last { it.trackId == trackId && it.applied && !it.undone }
        runBlocking { controller.undoFileEdit(edit.id).join() }
        for (file in copies) assertEquals("Fixture Album", album(file))
        for (file in others) assertEquals("Not everywhere", album(file))

        // Without its credentials the server's songs fail, but not the one that is only on this device.
        secrets.keys.removeAll { it.startsWith("sftp:") }
        runBlocking { controller.editTags(songs, TagChanges(album = "Without the server")).join() }
        assertContains(controller.state.value.error.orEmpty(), "1 songs saved. 3 edits failed")
        assertContains(controller.state.value.error.orEmpty(), "Northern Light: Unlock your credential store")
        assertEquals("Without the server", album(deviceOnly))
        for (file in copies) assertEquals("Fixture Album", album(file))
    }

    @Test
    fun withoutSftpEditsAndUndoChangeOnlyTheLocalFileAndAServerRefreshBringsItsTagsBack() = withSongOnBothSides { controller, trackId, local ->
        fun shownTitle() = controller.state.value.tracks.single { it.id == trackId }.metadata.title
        runBlocking {
            for (title in listOf("In both places before", "In both places"))
                controller.editTags(trackId, controller.fileTags(trackId).copy(title = title)).join()
            controller.disconnectServerFiles()
            // The server's half of the newer save stays, and must not keep the older one from being undone here.
            for (title in listOf("In both places before", "Northern Light")) {
                controller.undoFileEdit(controller.undoableEdit(controller.state.value.tracks.single { it.id == trackId })!!.id).join()
                assertEquals(null, controller.state.value.error)
                assertEquals(title, title(local))
            }
            assertEquals("In both places", title(server))
            controller.editTags(trackId, controller.fileTags(trackId).copy(title = "Only on this device")).join()
            assertEquals(null, controller.state.value.error)
            assertEquals("Only on this device", shownTitle())
            controller.refreshServer().join()
            withTimeout(10_000) { while (shownTitle() != "In both places") delay(20) }
            assertEquals("Only on this device", title(local))
            // That edit never reached the server, so undoing it here is complete even with the server back.
            controller.connectServerFiles(profile, 1, authentication)
            controller.undoFileEdit(controller.undoableEdit(controller.state.value.tracks.single { it.id == trackId })!!.id).join()
            assertEquals(null, controller.state.value.error)
            assertEquals("Northern Light", title(local))
        }
    }
}
