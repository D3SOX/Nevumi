package me.d3sox.nevumi.history

import me.d3sox.nevumi.library.MusicLibrary
import me.d3sox.nevumi.library.isPodcastEpisode
import me.d3sox.nevumi.library.inLibrary
import me.d3sox.nevumi.library.isRadio
import me.d3sox.nevumi.library.TrackMetadata
import me.d3sox.nevumi.library.Track
import me.d3sox.nevumi.playback.PlaybackStatus
import me.d3sox.nevumi.settings.MusicSettings
import me.d3sox.nevumi.storage.MusicStore
import me.d3sox.nevumi.sync.LibrarySync
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.count
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
data class Listen(val id: String, val trackId: String, val playbackId: String, val startedAt: Long,
    val metadata: TrackMetadata, val listenedMs: Long = 0, val playedMs: Long = 0, val durationMs: Long = 0, val ended: Boolean = false,
    val originDeviceId: String? = null,
    /** When this device first received the listen from a paired device; local, never shared. Omitted when absent so
     *  shared snapshots keep the wire format that previous versions accept. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val importedAt: Long? = null) {
    val qualified: Boolean get() = playedMs >= (if (durationMs > 0) minOf(durationMs / 2, 240_000) else 240_000).coerceAtLeast(1)
    internal val hasValidTimes: Boolean get() = listenedMs >= 0 && playedMs >= 0 && durationMs >= 0 && startedAt >= 0
}

data class ListeningStatistics(val playCount: Int, val listenedMs: Long, val lastPlayedAt: Long)

fun listeningStatistics(listens: List<Listen>): Map<String, ListeningStatistics> = listens.groupBy { it.trackId }.mapValues { (_, events) ->
    ListeningStatistics(events.count { it.qualified }, events.sumOf { it.listenedMs }, events.maxOf { it.startedAt })
}

internal suspend fun remapListeningHistory(store: MusicStore, mapping: Map<String, String>) {
    if (mapping.isEmpty()) return
    store.forEach<Listen>("listens") { event ->
        mapping[event.trackId]?.let { to -> store.put("listen:${event.id}", "listens", event.copy(trackId = to)) }
    }
}

private fun createElapsedClock(): () -> Long {
    val origin = TimeSource.Monotonic.markNow()
    return { origin.elapsedNow().inWholeMilliseconds }
}

class ListeningHistory(private val store: MusicStore, private val library: MusicLibrary,
    private val wallClock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val elapsedClock: () -> Long = createElapsedClock()) {
    /** Takes over the plays of Spotify's data exports. */
    val spotify = SpotifyHistory(store)
    private val recording = Mutex()
    // Only the running listen changes between reads; keep the decoded history and decode changed records.
    private val decoding = Mutex()
    private val decoded = me.d3sox.nevumi.storage.decodedRecords<Listen>(store.json) { it.shared() }
    private val sharedSongs = HashMap<TrackMetadata, TrackMetadata>()
    private val sharedIds = HashMap<String, String>()
    /** Years of listens repeat the same songs. Tags and IDs of their own for each would take most of the memory Android allows. */
    private fun Listen.shared() = copy(trackId = sharedIds.getOrPut(trackId) { trackId }, playbackId = if (playbackId == id) id else playbackId,
        metadata = sharedSongs.getOrPut(metadata) { metadata })
    private var loadedRevision: Long? = null
    private var loaded = false
    private var sorted = emptyList<Listen>()
    // Plays from scrobbling services are linked to songs again only when they or the library change, which takes a moment for years of them.
    private val servicePlays = me.d3sox.nevumi.storage.decodedRecords<ServicePlays>(store.json)
    private class LinkedPlays(val revision: Long, val tracks: List<Track>, val listens: List<Listen>)
    private class Merged(val linked: LinkedPlays, val recorded: List<Listen>, val new: List<Listen>, val all: List<Listen>)
    private var linked: LinkedPlays? = null
    private var merged: Merged? = null
    private fun List<Listen>.newestFirst() = sortedWith(compareByDescending<Listen> { it.startedAt }.thenBy { it.id })
    private suspend fun load(): List<Listen> = decoding.withLock {
        val revision = store.revision("listens")
        if (loaded && revision == loadedRevision) return@withLock sorted
        sorted = decoded.read(store, "listens").newestFirst()
        if (sorted.isEmpty()) { sharedSongs.clear(); sharedIds.clear() }
        loadedRevision = revision
        // A transaction may roll back after this read, so its result is checked against the store again outside it.
        loaded = !store.inTransaction()
        sorted
    }
    /** The recorded listens together with those from scrobbling services that Nevumi did not record itself. */
    private suspend fun loadAll(): List<Listen> {
        val recorded = load()
        return decoding.withLock {
            val revision = store.revision(SERVICE_PLAYS)
            val plays = servicePlays.read(store, SERVICE_PLAYS)
            if (plays.isEmpty()) { linked = null; merged = null; return@withLock recorded }
            val tracks = library.tracks()
            val linked = linked?.takeIf { it.revision == revision && sameSongs(it.tracks, tracks) }
                ?: LinkedPlays(revision, tracks, serviceListens(plays.flatMap { it.plays }.distinct(), tracks))
            val before = merged?.takeIf { it.linked === linked }
            if (before != null && before.recorded === recorded) return@withLock before.all
            // The running listen changes all the time, but never its song or start, so the same plays stay new until it is stopped early.
            val new = before?.takeIf { it.recorded.size == recorded.size && it.recorded.firstOrNull()?.id == recorded.firstOrNull()?.id &&
                it.recorded.count(Listen::mayBeScrobbled) == recorded.count(Listen::mayBeScrobbled) }?.new ?: newListens(linked.listens, recorded)
            val all = (recorded + new).newestFirst()
            if (!store.inTransaction()) { this.linked = linked; merged = Merged(linked, recorded, new, all) }
            all
        }
    }
    /** Whether plays link to the same songs in both; a favorite or rating changes a track, but not that. */
    private fun sameSongs(a: List<Track>, b: List<Track>) = a === b || a.size == b.size && a.indices.all {
        a[it] === b[it] || a[it].id == b[it].id && a[it].metadata == b[it].metadata && a[it].inLibrary == b[it].inLibrary
    }
    private data class Recording(var listen: Listen, var previous: PlaybackStatus,
        var observedAt: Long, var writtenAt: Long)
    private val sessions = mutableMapOf<String, Recording>()

    /** [scrobbling] holds the scrobbling threshold, so a listen that crosses it is saved at once. */
    suspend fun record(playback: PlaybackStatus, enabled: Boolean = true, scrobbling: MusicSettings? = null) = recording.withLock {
        val now = elapsedClock()
        val observed = listOfNotNull(playback.copy(fadingOut = null), playback.fadingOut?.copy(fadingOut = null))
            .filter { it.playbackId != null && it.trackId != null }.distinctBy { it.playbackId }
            .associateBy { requireNotNull(it.playbackId) }
        for ((id, session) in sessions.toMap()) {
            val current = observed[id]?.let { it.copy(playing = it.playing && enabled) }
                ?: session.previous.copy(playing = false, ended = true)
            val heard = if (session.previous.playing) (now - session.observedAt).coerceAtLeast(0) else 0
            val speed = session.previous.speed.takeIf { it.isFinite() && it > 0 } ?: 1.0
            val event = session.listen
            val updated = event.copy(listenedMs = event.listenedMs + heard, playedMs = event.playedMs + (heard * speed).toLong(),
                durationMs = current.durationMs.takeIf { it > 0 } ?: event.durationMs, ended = current.ended)
            // Every write wakes every history reader (statistics, smart playlists, Home, scrobbling), so a running listen is only
            // checkpointed once a minute; starting, pausing, qualifying as a play or for scrobbling and ending still save it at once,
            // so the app being stopped meanwhile cannot lose a scrobble.
            if (current.ended || session.previous.playing != current.playing || updated.qualified != event.qualified ||
                scrobbling != null && updated.qualifiesForScrobbling(scrobbling) != event.qualifiesForScrobbling(scrobbling) ||
                now - session.writtenAt >= RUNNING_CHECKPOINT_MS) {
                // A failed write keeps the last saved listen, so the next update still sees the change and saves it again.
                session.listen = persist(updated)
                session.writtenAt = now
            } else session.listen = updated
            session.previous = current
            session.observedAt = now
            if (current.ended) sessions.remove(id)
        }
        for ((id, current) in observed) {
            if (id !in sessions && enabled && current.playing && !current.ended && current.error == null) {
                // A station never ends and an episode is no song, so neither counts as a listen or a scrobble.
                library.findTrack(requireNotNull(current.trackId))?.takeUnless { it.isRadio || it.isPodcastEpisode }?.let { track ->
                    val event = Listen(Uuid.random().toString(), track.id, id, wallClock(), track.metadata.copy(folder = ""),
                        durationMs = current.durationMs.takeIf { it > 0 } ?: track.metadata.durationMs)
                    sessions[id] = Recording(persist(event), current, now, now)
                }
            }
        }
    }

    private suspend fun persist(event: Listen): Listen = store.transaction {
        val saved = event.copy(trackId = store.read<Listen>("listen:${event.id}")?.trackId ?: event.trackId)
        store.put("listen:${event.id}", "listens", saved)
        saved
    }

    /** Adds listens recorded elsewhere, such as from a backup, skipping those already present; returns how many were added. */
    suspend fun import(listens: Flow<Listen>): Int = recording.withLock {
        store.transaction {
            listens.count { listen ->
                require(listen.hasValidTimes) { "Invalid listening history" }
                (store.database.records().read("listen:${listen.id}") == null).also { missing -> if (missing) store.put("listen:${listen.id}", "listens", listen) }
            }
        }
    }
    suspend fun import(listens: List<Listen>): Int = import(listens.asFlow())
    /** The whole history, including what scrobbling services and Spotify know from elsewhere. */
    suspend fun all(): List<Listen> = loadAll()
    /** Only what Nevumi recorded, here or on another device. */
    suspend fun recorded(): List<Listen> = load()
    suspend fun clear() = recording.withLock {
        store.transaction {
            val received = store.list<me.d3sox.nevumi.sync.SyncSnapshot>("sync-received")
            val ids = (recorded().map { it.id } + received.flatMap { it.listens }.map { it.id }).toMutableSet()
            store.forEach<List<Listen>>(LibrarySync.WAITING_LISTENS) { waiting -> waiting.mapTo(ids) { it.id } }
            store.database.records().deleteKind(LibrarySync.WAITING_LISTENS)
            for (id in ids) store.put("listen-suppressed:$id", "listen-suppressed", id)
            for (snapshot in received) store.put("sync:received:${snapshot.deviceId}", "sync-received", snapshot.copy(listens = emptyList()))
            store.database.records().deleteKind("listens")
            spotify.remove()
        }
        sessions.clear()
    }
    fun observe(): Flow<List<Listen>> = combine(store.database.records().observeRevision("listens").distinctUntilChanged(),
        store.database.records().observeRevision(SERVICE_PLAYS).distinctUntilChanged()) { _, _ -> }.map { loadAll() }
    suspend fun statistics(): Map<String, ListeningStatistics> = listeningStatistics(all())
    suspend fun report(tracks: List<Track>, period: ListeningPeriod = ListeningPeriod.ALL_TIME): ListeningReport =
        listeningReport(all(), tracks, period, wallClock())
    suspend fun recommendations(tracks: List<Track>, limit: Int = 20): List<ListeningRecommendation> =
        listeningRecommendations(all(), tracks, limit, wallClock())

    private companion object {
        const val RUNNING_CHECKPOINT_MS = 60_000L
    }
}
