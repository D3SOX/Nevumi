package me.d3sox.nevumi.security

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** A credential store that is reached through a command-line tool, which is too slow to run for every read. */
abstract class CachedCredentialVault(private val cacheFor: Duration = 15.seconds,
    private val keepFoundFor: Duration = 10.minutes) : CredentialVault {
    private data class Cached(val secret: String?, val readAt: TimeMark)
    // Background workers read the same key every few seconds. Saves and deletes through this vault update it at once, so a found
    // secret is read again only after [keepFoundFor], for changes made in another keyring app. A missing one is looked up again
    // after [cacheFor], in case the keyring was locked.
    private val recent = mutableMapOf<String, Cached>()
    private val recentLock = Mutex()
    // Bumped by every save or delete so a lookup that overlapped a change cannot cache the stale secret.
    private var generation = 0L

    protected abstract suspend fun store(key: String, secret: String)
    /** Returns null only for a missing secret and throws when the store could not be read, so callers never replace a secret they could not read. */
    protected abstract suspend fun lookup(key: String): String?
    protected abstract suspend fun remove(key: String)

    private suspend fun invalidate(key: String) = recentLock.withLock { recent.remove(key); generation++ }
    override suspend fun save(key: String, secret: String) {
        invalidate(key)
        try { store(key, secret) } finally { withContext(NonCancellable) { invalidate(key) } }
    }
    override suspend fun read(key: String): String? {
        val started = recentLock.withLock {
            recent[key]?.takeIf { it.readAt.elapsedNow() < if (it.secret != null) keepFoundFor else cacheFor }?.let { return it.secret }
            generation
        }
        val secret = lookup(key)
        recentLock.withLock { if (generation == started) recent[key] = Cached(secret, TimeSource.Monotonic.markNow()) }
        return secret
    }
    override suspend fun delete(key: String) {
        invalidate(key)
        try { remove(key) } finally { withContext(NonCancellable) { invalidate(key) } }
    }

    /** Runs the store's tool and returns its exit code, output and errors. */
    protected suspend fun execute(command: List<String>, input: String? = null): Triple<Int, String, String> = withContext(Dispatchers.IO) {
        val process = ProcessBuilder(command).start()
        try {
            // Both streams are drained while it runs, or a full pipe would block it until the unlock timeout.
            val output = async { process.inputStream.bufferedReader().readText() }
            val errors = async { process.errorStream.bufferedReader().readText() }
            process.outputStream.bufferedWriter().use { if (input != null) it.write(input) }
            check(process.waitFor(30, TimeUnit.SECONDS)) { "Unlock the desktop credential store and try again" }
            Triple(process.exitValue(), output.await(), errors.await())
        } finally { if (process.isAlive) process.destroyForcibly() }
    }
}
