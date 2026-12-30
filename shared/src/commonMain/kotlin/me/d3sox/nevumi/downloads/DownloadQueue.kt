package me.d3sox.nevumi.downloads

import me.d3sox.nevumi.navidrome.NavidromeClient
import me.d3sox.nevumi.navidrome.NavidromeException
import me.d3sox.nevumi.navidrome.ServerSong
import me.d3sox.nevumi.storage.MusicStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration.Companion.seconds

/**
 * Downloads several songs, a few at a time. Songs are looked up in [catalogue], the server's songs by their ID, or one by one
 * without it.
 */
internal class DownloadQueue(private val store: MusicStore, private val downloads: AudioDownloads, private val client: NavidromeClient,
    private val catalogue: Map<String, ServerSong>? = null) {
    /**
     * Downloads [songs], the server's song IDs by track ID. A song that fails gets a second attempt after the others. Once several
     * fail in a row, the rest stay queued for a later pass, since the server is probably out of reach. Returns whether no song
     * needs another attempt soon.
     */
    suspend fun download(songs: Map<String, String>): Boolean {
        val failedBefore = showQueued(songs.keys)
        val lock = Mutex()
        // Songs that keep failing go last, so they cannot end every pass before the others had their turn.
        val waiting = ArrayDeque(songs.entries.sortedBy { it.key in failedBefore })
        val failed = mutableSetOf<String>()
        var failuresInARow = 0
        coroutineScope {
            repeat(minOf(PARALLEL_DOWNLOADS, songs.size)) { launch {
                val releases = mutableMapOf<String, String>()
                while (true) {
                    val next = lock.withLock { waiting.removeFirstOrNull() } ?: break
                    val retryable = download(next.key, next.value, releases).retryable()
                    val pause = lock.withLock {
                        if (retryable) {
                            if (failed.add(next.key)) waiting.addLast(next)
                            if (++failuresInARow == FAILURES_IN_A_ROW) waiting.clear()
                        } else {
                            failed -= next.key
                            failuresInARow = 0
                        }
                        if (waiting.isEmpty()) 0 else failuresInARow
                    }
                    // A phone changing networks is back within seconds.
                    if (retryable) delay(2.seconds * pause)
                }
            } }
        }
        return failed.isEmpty()
    }

    /** Shows [trackIds] as waiting for their turn and returns those whose last attempt failed. */
    private suspend fun showQueued(trackIds: Set<String>): Set<String> = store.transaction {
        trackIds.filterTo(HashSet()) { trackId ->
            val record = downloads.state(trackId)
            // A song the server lacks keeps saying so while it is looked up again, or the pass would never settle.
            if (record != null && record.status !in setOf(DownloadStatus.COMPLETE, DownloadStatus.PENDING) && record.problem != DownloadProblem.NOT_ON_SERVER)
                store.put("download:$trackId", "downloads", record.queued())
            record?.status == DownloadStatus.FAILED
        }
    }

    private suspend fun download(trackId: String, songId: String, releases: MutableMap<String, String>): DownloadRecord {
        val song = try { if (catalogue != null) catalogue[songId] else client.song(songId, releases) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (rejected: NavidromeException) { return fail(trackId, DownloadProblem.NOT_ON_SERVER.takeIf { rejected.code == 70 }) }
            catch (_: Exception) { return fail(trackId, null) }
        if (song == null) return fail(trackId, DownloadProblem.NOT_ON_SERVER)
        return downloads.download(trackId, song).also { if (it.status == DownloadStatus.COMPLETE) store.database.records().delete("request:$trackId") }
    }

    private suspend fun fail(trackId: String, problem: DownloadProblem?): DownloadRecord {
        // Keeping the source, size and validator lets the next attempt resume the partial file.
        val record = (downloads.state(trackId) ?: DownloadRecord(trackId, DownloadStatus.FAILED)).copy(status = DownloadStatus.FAILED, problem = problem)
        store.put("download:$trackId", "downloads", record)
        return record
    }

    private companion object {
        // Most of a small file's download is spent waiting for the server, so a few at once finish sooner without starving playback.
        const val PARALLEL_DOWNLOADS = 3
        const val FAILURES_IN_A_ROW = 2 * PARALLEL_DOWNLOADS
    }
}

/** This download waiting for another attempt, which resumes its partial file. */
internal fun DownloadRecord.queued() = copy(status = DownloadStatus.PENDING, problem = null)
