package me.d3sox.nevumi.youtube

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.d3sox.nevumi.app.ActionNotice
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.app.NoticeDuration
import me.d3sox.nevumi.library.LocalFiles
import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.library.SourceKind
import me.d3sox.nevumi.playback.MpvPlaybackEngine
import me.d3sox.nevumi.queue.PlaybackQueue
import me.d3sox.nevumi.resources.*
import me.d3sox.nevumi.settings.MusicPreferences
import me.d3sox.nevumi.soundcloud.DirectoryMusicFiles
import me.d3sox.nevumi.soundcloud.ScGateTagChoice
import me.d3sox.nevumi.soundcloud.ScGateTags
import me.d3sox.nevumi.storage.openMusicStore
import me.d3sox.nevumi.ui.MusicPlayerApp
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class YouTubeDownloadsTest {
    private val audio = Files.readAllBytes(Path.of(System.getProperty("nevumi.testRoot"), "androidApp/src/androidTest/assets/youtube-fragmented.m4a"))
    private val track = YouTubeTrack("abcdefghijk", "One More Time", "Daft Punk", 3_000, song = true)

    /** Answers like YouTube: [audio] in byte ranges only, from addresses that [expired] rejects, once [gate] opens. */
    private class FakeYouTube(val audio: ByteArray, val failure: Exception? = null, val mimeType: String = "audio/mp4",
        val gate: CompletableDeferred<Unit>? = null) : YouTubeSource {
        val lookups = Collections.synchronizedList(mutableListOf<Boolean>())
        override suspend fun search(query: String, kind: YouTubeSearchKind, continuation: YouTubeContinuation?) = YouTubePage(emptyList(), null)
        override suspend fun browse(link: YouTubeLink) = YouTubeBrowsePage("")
        override suspend fun page(videoId: String, kind: YouTubeCollectionKind): YouTubeCollection? = null
        override suspend fun browseMore(continuation: YouTubeContinuation) = YouTubePage(emptyList(), null)
        override suspend fun audio(videoId: String, fresh: Boolean): YouTubeAudio {
            gate?.await()
            lookups += fresh
            failure?.let { throw it }
            return YouTubeAudio("https://media.test/${lookups.size}", mimeType, audio.size.toLong(), 48, YouTubeDetails("Discovery", 2001))
        }
        override fun playbackLocation(videoId: String) = "http://127.0.0.1/$videoId"
        override suspend fun artwork(url: String) = ByteArray(0)
    }

    private class Fixture(val directory: Path, val downloads: YouTubeDownloads, val library: MusicLibrary, val requests: MutableList<String>,
        val store: me.d3sox.nevumi.storage.MusicStore, val close: () -> Unit)

    private fun fixture(source: YouTubeSource, expired: Set<String> = emptySet(), expiredStatus: HttpStatusCode = HttpStatusCode.Forbidden, includeFolder: String? = null,
        upload: (suspend (String, String) -> Unit)? = null): Fixture {
        val directory = Files.createTempDirectory("youtube-downloads")
        val store = openMusicStore(directory.resolve("library.db").toString())
        includeFolder?.let { folder -> runBlocking { MusicPreferences(store).update { it.copy(includeFolders = listOf(directory.resolve(folder).toString())) } } }
        val library = MusicLibrary(store)
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val http = HttpClient(MockEngine { request ->
            val range = request.headers[HttpHeaders.Range]
            requests += "${request.url} $range"
            val bytes = range?.removePrefix("bytes=")?.split('-')?.map { it.toInt() }
            when {
                request.url.toString() in expired -> respond("", expiredStatus)
                bytes == null -> respond("", HttpStatusCode.OK)
                else -> respond(audio.copyOfRange(bytes[0], bytes[1] + 1), HttpStatusCode.PartialContent,
                    headersOf(HttpHeaders.ContentRange, "bytes ${bytes[0]}-${bytes[1]}/${audio.size}"))
            }
        })
        val downloads = YouTubeDownloads(store, http, source, directory.resolve("work").toString(),
            DirectoryMusicFiles(directory.resolve("Music/YouTube").toString()), LocalFiles(library), upload = upload, chunkBytes = 4_096)
        return Fixture(directory, downloads, library, requests, store) {
            runBlocking { downloads.closeAndJoin() }; http.close(); store.close(); directory.toFile().deleteRecursively()
        }
    }

    private suspend fun YouTubeDownloads.awaitJob(id: String, check: (YouTubeJob) -> Boolean) =
        withTimeout(10_000) { jobs.first { jobs -> jobs?.firstOrNull { it.id == id }?.let(check) == true } }.orEmpty().first { it.id == id }

    @Test fun aReviewedDownloadIsFetchedInRangesTaggedSavedAndIndexed() = runBlocking {
        val fixture = fixture(FakeYouTube(audio))
        try {
            val job = fixture.downloads.download(track, YouTubeDestination.DEVICE, reviewTags = true)
            val waiting = fixture.downloads.awaitJob(job.id) { it.state == YouTubeJobState.NEEDS_TAGS }
            // Every request asks for a range no larger than a chunk, which YouTube answers at full speed.
            assertTrue(fixture.requests.size > 1)
            assertTrue(fixture.requests.all { it.contains("bytes=") })
            assertEquals(ScGateTags("One More Time", "Daft Punk", "Discovery"), waiting.tags)
            assertEquals(2001, waiting.year)

            fixture.downloads.finishTags(job.id, ScGateTagChoice(ScGateTags("One More Time", "Daft Punk", "Discovery", "House")))
            val done = fixture.downloads.awaitJob(job.id) { it.state == YouTubeJobState.COMPLETE }
            val saved = File(assertNotNull(done.location))
            assertEquals("Daft Punk - One More Time.m4a", saved.name)
            assertEquals("House", AudioFileIO.read(saved).tag.getFirst(FieldKey.GENRE))
            val song = fixture.library.tracks().single { it.id == done.trackId }
            assertEquals(SourceKind.LOCAL, song.sources.single().kind)
            assertEquals("One More Time", song.metadata.title)
            // The work files are gone once the song is saved.
            assertEquals(emptyList(), fixture.directory.resolve("work").toFile().list().orEmpty().toList())
        } finally { fixture.close() }
    }

    @Test fun noticesThatWaitOnTheUserOrReportAFailureStayUntilDismissed() = runBlocking {
        suspend fun noticeFor(source: FakeYouTube, reviewTags: Boolean, includeFolder: String? = null): ActionNotice {
            val fixture = fixture(source, includeFolder = includeFolder)
            val player = MusicController(fixture.library, PlaybackQueue(fixture.store), MpvPlaybackEngine("null"), youTubeDownloads = fixture.downloads)
            try {
                val notice = async(start = CoroutineStart.UNDISPATCHED) { withTimeout(10_000) { player.notices.first() } }
                val job = fixture.downloads.download(track, YouTubeDestination.DEVICE, reviewTags)
                // The controller only announces changes after the first job list it sees, so it must see this job before it ends.
                withTimeout(10_000) { player.state.first { state -> state.youTubeJobs.any { it.id == job.id } } }
                source.gate?.complete(Unit)
                return notice.await()
            } finally { player.closeAndJoin(); fixture.close() }
        }
        val review = noticeFor(FakeYouTube(audio, gate = CompletableDeferred()), reviewTags = true)
        assertEquals(Res.string.notice_soundcloud_check_tags, review.message)
        assertEquals(NoticeDuration.UNTIL_DISMISSED, review.duration)
        val failure = noticeFor(FakeYouTube(audio, YouTubeException("This video is private", retryable = false), gate = CompletableDeferred()),
            reviewTags = false)
        assertEquals(Res.string.notice_soundcloud_failed, failure.message)
        assertEquals(NoticeDuration.UNTIL_DISMISSED, failure.duration)
        val outside = noticeFor(FakeYouTube(audio, gate = CompletableDeferred()), reviewTags = false, includeFolder = "Elsewhere")
        assertEquals(Res.string.notice_soundcloud_saved_outside, outside.message)
        assertEquals(NoticeDuration.LONG, outside.duration)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun anErrorReplacesADownloadNoticeThatWaitsForTheUser() {
        val source = FakeYouTube(audio, gate = CompletableDeferred())
        val fixture = fixture(source)
        val player = MusicController(fixture.library, PlaybackQueue(fixture.store), MpvPlaybackEngine("null"), youTubeDownloads = fixture.downloads)
        try {
            runComposeUiTest {
                setContent { MusicPlayerApp(player) }
                val job = runBlocking { fixture.downloads.download(track, YouTubeDestination.DEVICE, reviewTags = true) }
                waitUntil(timeoutMillis = 10_000) { player.state.value.youTubeJobs.any { it.id == job.id } }
                source.gate?.complete(Unit)
                waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("to finish", substring = true).fetchSemanticsNodes().isNotEmpty() }
                // YouTube is off in Settings, so this download fails with an error.
                player.downloadFromYouTube(track, YouTubeDestination.DEVICE, reviewTags = false)
                waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Turn on YouTube in Settings first").fetchSemanticsNodes().isNotEmpty() }
            }
        } finally { runBlocking { player.closeAndJoin() }; fixture.close() }
    }

    @Test fun aJobThatFinishesBeforeAnyoneListensIsStillAnnounced() = runBlocking {
        val fixture = fixture(FakeYouTube(audio))
        try {
            val job = fixture.downloads.download(track, YouTubeDestination.DEVICE, reviewTags = false)
            fixture.downloads.awaitJob(job.id) { it.state == YouTubeJobState.COMPLETE }
            assertEquals(job.id, withTimeout(2_000) { fixture.downloads.completed.first() }.id)
        } finally { fixture.close() }
    }

    @Test fun aGivenCoverIsUsedInsteadOfTheVideosArtwork() = runBlocking {
        val fixture = fixture(FakeYouTube(audio))
        try {
            val cover = byteArrayOf(1, 2, 3)
            val job = fixture.downloads.download(track, YouTubeDestination.DEVICE, reviewTags = true, cover = cover)
            assertTrue(job.chosenCover)
            fixture.downloads.awaitJob(job.id) { it.state == YouTubeJobState.NEEDS_TAGS }
            assertTrue(cover.contentEquals(fixture.downloads.cover(job.id)))
            // A canceled download that is tried again keeps the cover.
            fixture.downloads.cancel(job.id)
            fixture.downloads.retry(job.id)
            fixture.downloads.awaitJob(job.id) { it.state == YouTubeJobState.NEEDS_TAGS }
            assertTrue(cover.contentEquals(fixture.downloads.cover(job.id)))
        } finally { fixture.close() }
    }

    @Test fun aSongForTheMusicServerIsUploadedEvenWhenTheFolderRulesLeaveItsFolderOut() = runBlocking {
        val uploads = Collections.synchronizedList(mutableListOf<String>())
        val fixture = fixture(FakeYouTube(audio), includeFolder = "Elsewhere", upload = { _, path -> uploads += path })
        try {
            val job = fixture.downloads.download(track, YouTubeDestination.SERVER, reviewTags = false)
            val done = fixture.downloads.awaitJob(job.id) { it.state == YouTubeJobState.COMPLETE }
            assertEquals("Added to your music server", done.message)
            assertEquals(listOf("Uploads/Daft Punk/Discovery/Daft Punk - One More Time.m4a"), uploads.toList())
        } finally { fixture.close() }
    }

    @Test fun aRetriedUploadKeepsItsServerPathAfterTheUploadFolderChanges() = runBlocking {
        val uploads = Collections.synchronizedList(mutableListOf<String>())
        val fixture = fixture(FakeYouTube(audio), upload = { _, path -> uploads += path; check(uploads.size % 2 == 0) { "The rescan failed" } })
        try {
            val job = fixture.downloads.download(track, YouTubeDestination.SERVER, reviewTags = false)
            val failed = fixture.downloads.awaitJob(job.id) { it.state == YouTubeJobState.FAILED }
            MusicPreferences(fixture.store).update { it.copy(uploadFolder = "Elsewhere") }
            fixture.downloads.retry(job.id)
            fixture.downloads.awaitJob(job.id) { it.state == YouTubeJobState.COMPLETE }
            assertEquals(List(2) { "Uploads/Daft Punk/Discovery/Daft Punk - One More Time.m4a" }, uploads.toList())

            // A version without the upload folder stored no path and uploaded to the top of the library.
            uploads.clear()
            uploads += "failed before the update"
            fixture.store.put("youtube-job:${job.id}", "youtube-jobs", failed.copy(serverPath = null))
            fixture.downloads.awaitJob(job.id) { it.state == YouTubeJobState.FAILED }
            fixture.downloads.retry(job.id)
            fixture.downloads.awaitJob(job.id) { it.state == YouTubeJobState.COMPLETE }
            assertEquals("Daft Punk/Discovery/Daft Punk - One More Time.m4a", uploads.last())
        } finally { fixture.close() }
    }

    @Test fun anExpiredStreamAddressIsLookedUpAgainAndTheDownloadContinues() = runBlocking {
        for (status in listOf(HttpStatusCode.Forbidden, HttpStatusCode.NotFound)) {
            val source = FakeYouTube(audio)
            val fixture = fixture(source, expired = setOf("https://media.test/1"), expiredStatus = status)
            try {
                val job = fixture.downloads.download(track, YouTubeDestination.DEVICE, reviewTags = false)
                fixture.downloads.awaitJob(job.id) { it.finished }.let { assertEquals(YouTubeJobState.COMPLETE, it.state, it.message) }
                assertEquals(listOf(false, true), source.lookups.toList())
            } finally { fixture.close() }
        }
    }

    @Test fun anUnavailableVideoFailsWithoutARetryWhileAnOutageCanBeRetried() = runBlocking {
        val removed = fixture(FakeYouTube(audio, YouTubeException("This video is private", retryable = false)))
        try {
            val job = removed.downloads.download(track, YouTubeDestination.DEVICE, reviewTags = false)
            val failed = removed.downloads.awaitJob(job.id) { it.state == YouTubeJobState.FAILED }
            assertEquals("This video is private", failed.message)
            assertTrue(failed.permanent)
        } finally { removed.close() }
        val offline = fixture(FakeYouTube(audio, YouTubeException("Could not reach YouTube. Check your connection.")))
        try {
            val job = offline.downloads.download(track, YouTubeDestination.DEVICE, reviewTags = false)
            assertFalse(offline.downloads.awaitJob(job.id) { it.state == YouTubeJobState.FAILED }.permanent)
        } finally { offline.close() }
    }

    @Test fun aVideoWithoutMp4AudioFailsBeforeDownloadingAnything() = runBlocking {
        val fixture = fixture(FakeYouTube(audio, mimeType = "audio/webm"))
        try {
            val job = fixture.downloads.download(track, YouTubeDestination.DEVICE, reviewTags = false)
            val failed = fixture.downloads.awaitJob(job.id) { it.state == YouTubeJobState.FAILED }
            assertEquals("YouTube offers no M4A audio for this video to save", failed.message)
            assertTrue(failed.permanent)
            assertEquals(emptyList(), fixture.requests.toList())
        } finally { fixture.close() }
    }

    @Test fun cancelingAWaitingDownloadDeletesItsAudioAndRetryingStartsOver() = runBlocking {
        val fixture = fixture(FakeYouTube(audio))
        try {
            val job = fixture.downloads.download(track, YouTubeDestination.DEVICE, reviewTags = true)
            fixture.downloads.awaitJob(job.id) { it.state == YouTubeJobState.NEEDS_TAGS }
            fixture.downloads.cancel(job.id)
            val canceled = fixture.downloads.awaitJob(job.id) { it.state == YouTubeJobState.CANCELLED }
            assertFalse(canceled.downloaded)
            // A writer that was still finishing deletes the files itself once it stops.
            withTimeout(5_000) { while (fixture.directory.resolve("work").toFile().list().orEmpty().isNotEmpty()) kotlinx.coroutines.delay(20) }
            fixture.downloads.retry(job.id)
            fixture.downloads.awaitJob(job.id) { it.state == YouTubeJobState.NEEDS_TAGS }
            fixture.downloads.dismiss(job.id)
            assertNull(withTimeout(5_000) { fixture.downloads.jobs.first { jobs -> jobs?.none { it.id == job.id } == true } }.orEmpty().firstOrNull())
        } finally { fixture.close() }
    }
}
