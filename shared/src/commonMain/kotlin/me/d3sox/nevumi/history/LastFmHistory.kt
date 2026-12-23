package me.d3sox.nevumi.history

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import me.d3sox.nevumi.app.rethrowCancellation
import me.d3sox.nevumi.downloads.DownloadNetwork
import me.d3sox.nevumi.storage.MusicStore
import kotlin.uuid.Uuid

/** One page of a user's plays, newest first; [total] and [pages] count those of the requested time that are not older pages of it. */
data class LastFmPage(val plays: List<LastFmPlay>, val pages: Int, val total: Int)

/** An account whose plays belong to the history; [plays] of about [expected] are here, and [checkedAt] is 0 until all are. */
data class LastFmHistoryStatus(val profileId: String, val plays: Int, val expected: Int, val importing: Boolean, val checkedAt: Long, val error: String? = null)

/** Reading [page] of the plays from [from] until before [cursor], in epoch seconds. Once it reaches [from], every play up to [started] is here. */
@Serializable
private data class LastFmPass(val from: Long, val started: Long, val cursor: Long, val page: Int = 1)

/** Exists for each account whose plays are included. Everything up to [complete] is here, apart from plays reported late. */
@Serializable
private data class LastFmIncluded(val profileId: String, val plays: Int = 0, val expected: Int = 0, val complete: Long = 0,
    val pass: LastFmPass? = null, val checkedAt: Long = 0,
    /** Tells an import from the one before, when the account was removed and included again. */
    val id: String = Uuid.random().toString())

private fun key(profileId: String) = "lastfm-included:$profileId"
private fun key(profileId: String, span: Long) = "lastfm-plays:$profileId:$span"

/**
 * Copies the plays of connected Last.fm accounts here, for those accounts the user includes. They are kept apart from the recorded
 * listens, which [ListeningHistory] adds them to when it is read, so they are never scrobbled, synced or backed up, and can be
 * removed again. An interrupted import goes on where it stopped.
 */
class LastFmHistory(private val store: MusicStore, private val now: () -> Long,
    /** Reads a page, counted from 1, of the plays of an account that started from the first time until before the second, in epoch seconds. */
    private val read: suspend (profileId: String, from: Long, until: Long, page: Int) -> LastFmPage) {
    private val reading = Mutex()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    /** What went wrong at the last attempt, by account. */
    private val errors = MutableStateFlow<Map<String, String>>(emptyMap())

    fun observe(): Flow<List<LastFmHistoryStatus>> = combine(store.database.records().observe(INCLUDED).distinctUntilChanged(), errors) { records, errors ->
        records.map { store.json.decodeFromString<LastFmIncluded>(it.value) }.map { LastFmHistoryStatus(it.profileId, it.plays, it.expected, it.pass != null || it.checkedAt == 0L, it.checkedAt, errors[it.profileId]) }
    }.distinctUntilChanged()

    /** Adds the plays of [profileId], unless the user disconnected it meanwhile: connecting it again must not start an import by itself. */
    suspend fun include(profileId: String) {
        store.transaction {
            if (store.read<ScrobblingProfile>("scrobbling-profile:$profileId") != null && included(profileId) == null) save(LastFmIncluded(profileId))
        }
        wake.trySend(Unit)
    }

    /** Removes the plays of [profileId] again, or those of every account. */
    suspend fun remove(profileId: String? = null) {
        store.transaction {
            for (account in store.list<LastFmIncluded>(INCLUDED)) if (profileId == null || account.profileId == profileId)
                store.database.records().delete(key(account.profileId))
            for (span in store.list<LastFmPlays>(LASTFM_PLAYS)) if (profileId == null || span.profileId == profileId)
                store.database.records().delete(key(span.profileId, span.span))
        }
        errors.update { if (profileId == null) emptyMap() else it - profileId }
    }

    /** Keeps the included accounts up to date until it is cancelled. */
    internal suspend fun run(network: StateFlow<DownloadNetwork>) {
        var failures = 0
        while (true) {
            if (network.value.connected) failures = if (refresh()) 0 else failures + 1
            withTimeoutOrNull(60_000L shl failures.coerceAtMost(5)) { wake.receive() }
        }
    }

    /**
     * Fetches what is new since the last check, a few hours ago or longer, and finishes an import that was interrupted. False when
     * an account could not be read, which does not keep the others from being.
     */
    suspend fun refresh(): Boolean = reading.withLock {
        var complete = true
        for (account in store.list<LastFmIncluded>(INCLUDED)) {
            if (account.pass == null && now() - account.checkedAt in 0..<CHECK_EVERY_MS) continue
            val started = now() / 1_000
            // Scrobblers that were offline report plays up to two weeks late.
            val pass = account.pass ?: LastFmPass(maxOf(account.complete - LATE_SECONDS, FIRST_SECOND), started, started + 1)
            try {
                read(account.copy(pass = pass))
                errors.update { it - account.profileId }
            } catch (error: Exception) {
                rethrowCancellation(error)
                // An account the user disconnected meanwhile has nothing left to report.
                if (included(account.profileId) == null) continue
                complete = false
                errors.update { it + (account.profileId to ((error as? ScrobbleException)?.message ?: "Your Last.fm history could not be read")) }
            }
        }
        complete
    }

    private suspend fun read(account: LastFmIncluded) {
        var current = account
        val gathered = mutableListOf<LastFmPlay>()
        try {
            while (true) {
                val pass = current.pass ?: return
                if (included(account.profileId)?.id != account.id) return
                val page = read(account.profileId, pass.from, pass.cursor, pass.page)
                gathered += page.plays.filter { it.at in FIRST_SECOND..pass.started }
                if (current.checkedAt == 0L && current.expected == 0) current = current.copy(expected = page.total)
                current = if (page.pages <= pass.page) current.copy(pass = null, complete = pass.started, checkedAt = pass.started * 1_000)
                    else current.copy(pass = pass.after(page))
                // Every save makes the app work out its statistics again, so a long import saves only now and then.
                if (current.pass == null || gathered.size >= SAVE_EVERY) {
                    current = save(current, gathered) ?: return
                    gathered.clear()
                }
                delay(PAUSE_MS)
            }
        } catch (error: Exception) {
            rethrowCancellation(error)
            save(current, gathered)
            throw error
        }
    }

    /** What to read after [read]. New plays shift later pages, so the time moves on instead, unless one second fills the whole page. */
    private fun LastFmPass.after(read: LastFmPage): LastFmPass {
        val oldest = read.plays.minOfOrNull { it.at } ?: throw ScrobbleException(ScrobbleFailure.UNCERTAIN, "Last.fm sent plays without their time")
        // The rest of the oldest second may be on the next page.
        return if (oldest + 1 < cursor) copy(cursor = oldest + 1, page = 1) else copy(page = page + 1)
    }

    /** Adds [gathered] to the plays here; null when the user removed the account meanwhile, even if it is back. */
    private suspend fun save(account: LastFmIncluded, gathered: List<LastFmPlay>): LastFmIncluded? = store.transaction {
        if (included(account.profileId)?.id != account.id) return@transaction null
        var added = 0
        for ((span, plays) in gathered.groupBy { it.at / SPAN_SECONDS }) {
            val key = key(account.profileId, span)
            val before = store.read<LastFmPlays>(key)?.plays.orEmpty()
            val after = (before + plays).distinct()
            added += after.size - before.size
            if (after.size > before.size) store.put(key, LASTFM_PLAYS, LastFmPlays(account.profileId, span, after))
        }
        account.copy(plays = account.plays + added).also { save(it) }
    }

    private suspend fun included(profileId: String) = store.read<LastFmIncluded>(key(profileId))
    private suspend fun save(account: LastFmIncluded) = store.put(key(account.profileId), INCLUDED, account)

    private companion object {
        const val INCLUDED = "lastfm-included"
        const val CHECK_EVERY_MS = 6 * 3_600_000L
        const val LATE_SECONDS = 14 * 86_400L
        const val SPAN_SECONDS = 30 * 86_400L
        /** The start of 2002, the year Last.fm's predecessor started; earlier plays come from devices without a set clock. */
        const val FIRST_SECOND = 1_009_843_200L
        const val SAVE_EVERY = 2_000
        /** Last.fm asks for at most five requests a second. */
        const val PAUSE_MS = 250L
    }
}
