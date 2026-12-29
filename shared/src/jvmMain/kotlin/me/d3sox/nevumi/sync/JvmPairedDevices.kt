package me.d3sox.nevumi.sync

import me.d3sox.nevumi.storage.MusicStore
import me.d3sox.nevumi.security.CredentialVault
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.okio.decodeFromBufferedSource
import kotlinx.serialization.json.okio.encodeToBufferedSink
import okio.Buffer
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

@Serializable
private data class PairInvitation(val version: Int = 1, val deviceId: String, val name: String, val host: String,
    val port: Int, val certificateSha256: String, val secret: String, val expiresAt: Long) {
    override fun toString() = "PairInvitation(<private>)"
}

@Serializable
private data class SyncRequest(val version: Int = 1, val action: String, val deviceId: String, val name: String,
    val listeningPort: Int, val secret: String? = null, val snapshot: SyncSnapshot? = null,
    val playback: PlaybackTransfer? = null, val transferId: String? = null, val positionMs: Long? = null,
    val playWhenReady: Boolean? = null,
    /** Whether the sender understands an answer in several parts, and whether more parts of [snapshot] follow this one. */
    val paged: Boolean = false, val more: Boolean = false) {
    override fun toString() = "SyncRequest($action, <private>)"
}

@Serializable
private data class SyncResponse(val version: Int = 1, val deviceId: String, val name: String, val listeningPort: Int,
    val snapshot: SyncSnapshot? = null, val playback: PlaybackTransfer? = null, val error: String? = null,
    val skippedSongs: Int = 0, val more: Boolean = false)

@OptIn(ExperimentalSerializationApi::class)
class JvmPairedDevices(private val store: MusicStore, override val library: LibrarySync,
    private val vault: CredentialVault, private val name: String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val networkAccess: suspend (String) -> Unit = {}) : PairedDevices {
    private val mutableState = MutableStateFlow(PairedDevicesState())
    override val state = mutableState.asStateFlow()
    // An interface such as a VPN can disappear while it is listed, which throws instead of leaving it out.
    override val localAddresses: List<String> get() = runCatching { java.net.NetworkInterface.getNetworkInterfaces().toList() }
        .getOrDefault(emptyList()).filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }.flatMap { it.inetAddresses.toList() }
        .filter { it is java.net.Inet4Address && !it.isLoopbackAddress && !it.isMulticastAddress }
        .sortedByDescending { it.isSiteLocalAddress }.map { it.hostAddress }.distinct()
    private val supervisor = SupervisorJob()
    private val scope = CoroutineScope(supervisor + Dispatchers.IO)
    private val lifecycle = Mutex()
    private val operations = Mutex()
    private val incoming = Mutex()
    private val slots = Semaphore(4)
    private val offer = AtomicReference<PairInvitation?>()
    /** Open connections with the certificate of the other device, which is blank until it identified itself. */
    private val sockets = ConcurrentHashMap<SSLSocket, String>()
    private val wire = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    @Volatile private var server: SSLServerSocket? = null
    private var acceptor: Job? = null
    private var tls: SyncTls? = null
    private var ownId: String? = null
    @Volatile private var closed = false
    @Volatile private var playbackReceiver: PlaybackReceiver? = null
    override fun setPlaybackReceiver(receiver: PlaybackReceiver) { playbackReceiver = receiver }

    override suspend fun preparePlayback(deviceId: String, playback: PlaybackTransfer): Int =
        playbackRequest(deviceId, "prepare-playback", playback = playback).skippedSongs
    override suspend fun activatePlaybackTransfer(deviceId: String, transferId: String, positionMs: Long, playWhenReady: Boolean) {
        playbackRequest(deviceId, "activate-playback", transferId = transferId, positionMs = positionMs, playWhenReady = playWhenReady)
    }
    override suspend fun returnPlayback(deviceId: String, transferId: String): PlaybackTransfer {
        val response = playbackRequest(deviceId, "return-playback", transferId = transferId)
        // Forgetting the device meanwhile deleted what it shared, so its snapshot must not bring that back.
        incoming.withLock {
            require(state.value.peers.any { it.deviceId == deviceId }) { "This device is no longer paired" }
            library.merge(requireNotNull(response.snapshot))
        }
        return library.remapPlayback(deviceId, requireNotNull(response.playback))
    }
    override suspend fun cancelPlaybackTransfer(deviceId: String, transferId: String) {
        playbackRequest(deviceId, "cancel-playback", transferId = transferId)
    }
    private suspend fun playbackRequest(deviceId: String, action: String, playback: PlaybackTransfer? = null,
        transferId: String? = null, positionMs: Long? = null, playWhenReady: Boolean? = null): SyncResponse = operation {
        val peer = requireNotNull(state.value.peers.firstOrNull { it.deviceId == deviceId }) { "Choose a paired device" }
        networkAccess("")
        lifecycle.withLock {
            requirePaired(peer)
            listen()
        }
        var result: SyncResponse? = null
        val snapshot = playback?.let { library.songs(deviceId, it.queue.entries.map { entry -> entry.trackId }.toSet()) }
        connect(peer.host, peer.port, peer.certificateSha256) { socket ->
            // The other device may read whole song files to identify the songs it receives or returns.
            if (action == "prepare-playback" || action == "return-playback") socket.soTimeout = MATCHING_TIMEOUT_MS
            write(socket, SyncRequest(action = action, deviceId = requireNotNull(ownId), name = name,
                listeningPort = requireNotNull(server).localPort, snapshot = snapshot, playback = playback, transferId = transferId,
                positionMs = positionMs, playWhenReady = playWhenReady))
            val response = read<SyncResponse>(socket)
            validate(response)
            require(response.deviceId == peer.deviceId && (response.snapshot == null || response.snapshot.deviceId == peer.deviceId)) { "Device identity does not match" }
            requirePaired(peer)
            require(response.error == null) { requireNotNull(response.error) }
            result = response
        }
        requireNotNull(result)
    }

    override suspend fun start() = lifecycle.withLock {
        check(!closed) { "Device sync is closed" }
        reloadPeers()
        if (state.value.peers.isNotEmpty()) listen()
    }

    private suspend fun listen() {
        if (server != null) return
        check(!closed) { "Device sync is closed" }
        val id = library.deviceId().also { ownId = it }
        val identity = SyncTls.load(vault, id).also { tls = it }
        val context = identity.context { pin -> state.value.peers.any { it.certificateSha256 == pin } ||
            offer.get()?.let { it.expiresAt > clock() } == true }
        fun bound(port: Int) = (context.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
            reuseAddress = true
            enabledProtocols = supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
            needClientAuth = true
            try { bind(InetSocketAddress(port)) } catch (error: Exception) { close(); throw error }
        }
        val saved = store.read<Int>("sync:listening-port") ?: 0
        // Another program may hold the saved port after a restart; peers learn the new one on the next exchange.
        val listener = try { bound(saved) } catch (error: java.net.BindException) { if (saved == 0) throw error; bound(0) }
        // Leaving the pairing page can cancel the write, which must not leave a port open that nobody answers.
        try {
            store.put("sync:listening-port", "sync-settings", listener.localPort)
            server = listener
            // [close] does not wait for this, so it may have missed the new listener.
            check(!closed) { "Device sync is closed" }
        } finally { if (server == null || closed) listener.close() }
        mutableState.update { it.copy(listeningPort = listener.localPort) }
        acceptor = scope.launch {
            while (isActive && !listener.isClosed) {
                val socket = try { listener.accept() as SSLSocket } catch (_: Exception) {
                    if (listener.isClosed) break
                    // Failures such as running out of file descriptors are temporary, so keep listening after a pause.
                    delay(1_000)
                    continue
                }
                if (!slots.tryAcquire()) { socket.close(); continue }
                sockets[socket] = ""
                // Handlers run outside the accept loop, so stopping the listener only waits for accept to return.
                scope.launch {
                    try { socket.use { handle(it) } }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { /* Untrusted connections receive no library data. */ }
                    finally { sockets.remove(socket); slots.release() }
                }
            }
        }
    }

    override suspend fun createInvitation(host: String): String = lifecycle.withLock {
        require(host.isNotBlank() && host.length <= 253 && host.none { it.isWhitespace() || it == '/' || it == '@' }) {
            "Enter this device’s local network address"
        }
        networkAccess("")
        listen()
        val secret = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })
        val invitation = PairInvitation(deviceId = requireNotNull(ownId), name = name, host = host,
            port = requireNotNull(server).localPort, certificateSha256 = requireNotNull(tls).fingerprint,
            secret = secret, expiresAt = clock() + 300_000)
        offer.set(invitation)
        val link = "nevumi://pair/" + Base64.getUrlEncoder().withoutPadding().encodeToString(wire.encodeToString(invitation).toByteArray(Charsets.UTF_8))
        mutableState.update { it.copy(invitation = link) }
        scope.launch {
            delay(300_000)
            endInvitation(invitation)
        }
        link
    }

    override suspend fun cancelInvitation() = endInvitation()

    private suspend fun endInvitation(expected: PairInvitation? = null) = incoming.withLock {
        lifecycle.withLock {
            if (expected != null && !offer.compareAndSet(expected, null)) return@withLock
            offer.set(null)
            mutableState.update { it.copy(invitation = null) }
            if (state.value.peers.isEmpty()) stopListening()
        }
    }

    private suspend fun stopListening() = withContext(NonCancellable) {
        server?.close()
        server = null
        sockets.keys.forEach(::hangUp)
        // A thread blocked in accept can keep the port listening briefly after close, so wait for it to exit.
        acceptor?.join()
        acceptor = null
        // Accept may have returned another socket after the first close pass.
        sockets.keys.forEach(::hangUp)
        mutableState.update { it.copy(listeningPort = null) }
    }

    override suspend fun pair(invitation: String) = operation {
        require(invitation.startsWith("nevumi://pair/") && invitation.length <= 4096) { "Invalid pairing invitation" }
        val parsed = try { wire.decodeFromString<PairInvitation>(Base64.getUrlDecoder().decode(invitation.removePrefix("nevumi://pair/")).toString(Charsets.UTF_8)) }
            catch (_: Exception) { throw IllegalArgumentException("Invalid pairing invitation") }
        require(parsed.version == 1 && parsed.expiresAt > clock() && parsed.secret.length == 43 &&
            parsed.certificateSha256.matches(Regex("[0-9a-f]{64}")) && parsed.port in 1..65535) { "The pairing invitation is invalid or expired" }
        networkAccess("")
        lifecycle.withLock { listen() }
        try {
            require(parsed.deviceId != ownId) { "Choose a different device" }
            connect(parsed.host, parsed.port, parsed.certificateSha256) { socket ->
                write(socket, SyncRequest(action = "pair", deviceId = requireNotNull(ownId), name = name,
                    listeningPort = requireNotNull(server).localPort, secret = parsed.secret))
                val response = read<SyncResponse>(socket)
                validate(response)
                require(response.deviceId == parsed.deviceId) { "The invitation belongs to a different device" }
                savePeer(SyncPeer(response.deviceId, response.name, parsed.host, response.listeningPort, parsed.certificateSha256, pairedAt = clock()))
            }
        } finally {
            // A failed pairing leaves nothing to listen for on a device without other pairings.
            withContext(NonCancellable) {
                incoming.withLock { lifecycle.withLock { if (state.value.peers.isEmpty() && offer.get() == null) stopListening() } }
            }
        }
    }

    override suspend fun synchronize(deviceId: String) = operation {
        val peer = requireNotNull(state.value.peers.firstOrNull { it.deviceId == deviceId }) { "Choose a paired device" }
        networkAccess("")
        lifecycle.withLock {
            requirePaired(peer)
            listen()
        }
        // What arrives while the parts are read may be missing from them, so the sync only covers the time before.
        val startedAt = clock()
        val pages = library.pages(peer.deviceId, peer.lastSyncedAt)
        var page = pages.next()
        connect(peer.host, peer.port, peer.certificateSha256) { socket ->
            socket.soTimeout = MATCHING_TIMEOUT_MS
            while (true) {
                requirePaired(peer)
                write(socket, SyncRequest(action = "sync", deviceId = requireNotNull(ownId), name = name,
                    listeningPort = requireNotNull(server).localPort, snapshot = page.snapshot, paged = true, more = page.more))
                if (!page.more) break
                when (socket.inputStream.read()) {
                    SYNC_MERGED -> page = pages.next()
                    -1 -> throw java.io.EOFException("The other device ended the sync")
                    // Previous versions take the first part for the whole library and already answer with theirs.
                    else -> throw SyncTransferTooLarge()
                }
            }
            do {
                val response = read<SyncResponse>(socket)
                validate(response)
                if (response.error == TRANSFER_LIMIT) throw SyncTransferTooLarge()
                require(response.deviceId == peer.deviceId && response.snapshot?.deviceId == peer.deviceId) { "Device identity does not match" }
                incoming.withLock {
                    // The peer may have completed a sync of its own meanwhile, whose newer time must not be lost.
                    val current = requirePaired(peer)
                    library.merge(requireNotNull(response.snapshot))
                    if (!response.more) {
                        savePeer(current.copy(name = response.name, port = response.listeningPort,
                            lastSyncedAt = maxOf(startedAt, current.lastSyncedAt ?: 0)))
                        libraryReceived()
                    }
                }
                // Only a merged snapshot counts as delivered. Previous versions have already closed their side; that is harmless.
                try { confirmMerged(socket) } catch (_: java.io.IOException) { /* The peer did not wait. */ }
            } while (response.more)
        }
    }

    /** The stored state of this very pairing, or null once the device was removed, even if it was paired again. */
    private fun stored(peer: SyncPeer) = state.value.peers.firstOrNull {
        it.deviceId == peer.deviceId && it.certificateSha256 == peer.certificateSha256 && it.pairedAt == peer.pairedAt
    }

    private fun requirePaired(peer: SyncPeer): SyncPeer = requireNotNull(stored(peer)) { "This device is no longer paired" }

    private fun libraryReceived() = mutableState.update { it.copy(receivedLibraries = it.receivedLibraries + 1) }

    private fun confirmMerged(socket: SSLSocket) { socket.outputStream.write(SYNC_MERGED); socket.outputStream.flush() }

    /**
     * Merges what the requester shares and answers with this library, each in as many parts as it needs. Waiting for the requester
     * happens outside the shared lock so it can take its own for merging, and simultaneous syncs in both directions cannot block each other.
     */
    private suspend fun answerSync(socket: SSLSocket, pin: String, request: SyncRequest) {
        val peer = requireNotNull(state.value.peers.firstOrNull { it.deviceId == request.deviceId && it.certificateSha256 == pin }) {
            "This device is not paired"
        }
        socket.soTimeout = MATCHING_TIMEOUT_MS
        receiveLibrary(socket, peer, request)
        libraryReceived()
        val startedAt = clock()
        val merged = sendLibrary(socket, peer, request.paged)
        incoming.withLock {
            // Start from the stored peer: the user may have forgotten this device while the handler waited, and another sync
            // may have recorded a newer time meanwhile. A forgotten peer must not come back and a newer time must not be lost.
            val current = stored(peer)
            if (current != null) savePeer(current.copy(host = socket.inetAddress.hostAddress, port = request.listeningPort, name = request.name,
                lastSyncedAt = if (merged) maxOf(startedAt, current.lastSyncedAt ?: 0) else current.lastSyncedAt))
        }
    }

    private suspend fun receiveLibrary(socket: SSLSocket, peer: SyncPeer, first: SyncRequest) {
        var request = first
        while (true) {
            require(request.version == 1 && request.action == "sync" && request.deviceId == peer.deviceId &&
                request.snapshot?.deviceId == peer.deviceId) { "Device identity does not match" }
            incoming.withLock {
                requirePaired(peer)
                library.merge(requireNotNull(request.snapshot))
            }
            if (!request.more) return
            confirmMerged(socket)
            request = read(socket)
        }
    }

    /**
     * Returns whether the requester confirmed that it merged everything. A lost response, a failed merge or a previous version
     * closing its side must keep the earlier sync time, so the next sync shares the same history again.
     */
    private suspend fun sendLibrary(socket: SSLSocket, peer: SyncPeer, paged: Boolean): Boolean {
        // Previous versions expect everything in one message, so leave room in it for what surrounds the library.
        val pages = library.pages(peer.deviceId, peer.lastSyncedAt, if (paged) SYNC_PAGE else MAX_SYNC_MESSAGE - 64L * 1024)
        while (true) {
            val more = incoming.withLock {
                requirePaired(peer)
                val page = pages.next()
                val response = SyncResponse(deviceId = requireNotNull(ownId), name = name, listeningPort = requireNotNull(server).localPort)
                try {
                    if (page.more && !paged) throw SyncTransferTooLarge()
                    write(socket, response.copy(snapshot = page.snapshot, more = page.more))
                } catch (tooLarge: SyncTransferTooLarge) {
                    // Without an answer the other device could only report a failed connection.
                    write(socket, response.copy(error = TRANSFER_LIMIT))
                    throw tooLarge
                }
                page.more
            }
            val merged = try { socket.inputStream.read() == SYNC_MERGED } catch (_: java.io.IOException) { false }
            if (!more || !merged) return merged && !more
        }
    }

    private suspend fun handle(socket: SSLSocket) {
        socket.soTimeout = 15_000
        // The connection holds a slot from before its handshake, so close it unless it identifies itself in time.
        val deadline = scope.launch { delay(AUTHORIZATION_TIMEOUT_MS); runCatching { socket.close() } }
        try {
            socket.startHandshake()
            val pin = SyncTls.fingerprint(socket.session.peerCertificates.single())
            // Recorded before the pairing is checked, so forgetting the device either fails that check or closes this connection.
            sockets[socket] = pin
            // Any certificate passes while an invitation is open, so other devices may only send a pairing request.
            if (state.value.peers.none { it.certificateSha256 == pin }) {
                val request = read<SyncRequest>(socket, MAX_PAIRING_FRAME)
                deadline.cancel()
                return answer(socket, pin, request)
            }
            deadline.cancel()
            // Counted before the request is read, since it already carries part of the library.
            mutableState.update { it.copy(answering = it.answering + 1) }
            try { answer(socket, pin, read(socket, MAX_SYNC_MESSAGE)) }
            finally { mutableState.update { it.copy(answering = it.answering - 1) } }
        } finally { deadline.cancel() }
    }

    private suspend fun answer(socket: SSLSocket, pin: String, request: SyncRequest) {
        require(request.version == 1 && request.deviceId != ownId && validId(request.deviceId) &&
            request.name.length in 1..80 && request.listeningPort in 1..65535) { "Invalid device request" }
        if (request.action == "sync") { answerSync(socket, pin, request); return }
        incoming.withLock {
            when (request.action) {
                "pair" -> {
                    val invitation = offer.get()
                    require(invitation != null && invitation.expiresAt > clock() && request.secret != null &&
                        MessageDigest.isEqual(invitation.secret.toByteArray(Charsets.UTF_8), request.secret.toByteArray(Charsets.UTF_8))) { "Pairing was not authorized" }
                    // A rejected attempt must not use up the invitation, or its expiry could no longer clear it from the screen.
                    require(state.value.peers.none { it.deviceId == request.deviceId && it.certificateSha256 != pin }) { "Remove the previous pairing first" }
                    require(offer.compareAndSet(invitation, null)) { "Pairing was not authorized" }
                    savePeer(SyncPeer(request.deviceId, request.name, socket.inetAddress.hostAddress, request.listeningPort, pin, pairedAt = clock()))
                    mutableState.update { it.copy(invitation = null) }
                    write(socket, SyncResponse(deviceId = requireNotNull(ownId), name = name, listeningPort = requireNotNull(server).localPort))
                }
                "prepare-playback", "activate-playback", "return-playback", "cancel-playback" -> answerPlayback(socket, pin, request)
                else -> error("Unsupported device request")
            }
        }
    }

    private suspend fun answerPlayback(socket: SSLSocket, pin: String, request: SyncRequest) {
        require(state.value.peers.any { it.deviceId == request.deviceId && it.certificateSha256 == pin }) { "This device is not paired" }
        try {
            val receiver = requireNotNull(playbackReceiver) { "Open Nevumi on the receiving device first" }
            var returned: PlaybackTransfer? = null
            var skippedSongs = 0
            when (request.action) {
                "prepare-playback" -> {
                    require(request.snapshot?.deviceId == request.deviceId) { "Device identity does not match" }
                    library.merge(requireNotNull(request.snapshot))
                    skippedSongs = receiver.receive(request.deviceId, library.remapPlayback(request.deviceId, requireNotNull(request.playback)))
                }
                "activate-playback" -> receiver.activate(request.deviceId, requireNotNull(request.transferId),
                    requireNotNull(request.positionMs), requireNotNull(request.playWhenReady))
                "return-playback" -> returned = receiver.release(request.deviceId, requireNotNull(request.transferId))
                else -> receiver.cancel(request.deviceId, requireNotNull(request.transferId))
            }
            write(socket, SyncResponse(deviceId = requireNotNull(ownId), name = name, listeningPort = requireNotNull(server).localPort,
                skippedSongs = skippedSongs, playback = returned,
                snapshot = returned?.let { library.songs(request.deviceId, it.queue.entries.map { entry -> entry.trackId }.toSet()) }))
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            write(socket, SyncResponse(deviceId = requireNotNull(ownId), name = name, listeningPort = requireNotNull(server).localPort,
                error = error.message ?: "The receiving device could not play this queue"))
        }
    }

    // Leaving the settings cancels the caller. A device deleted but still listed could go on syncing and be saved again.
    override suspend fun forget(deviceId: String) {
        val pins = state.value.peers.filter { it.deviceId == deviceId }.map { it.certificateSha256 }
        fun hangUpDevice() = sockets.forEach { (socket, pin) -> if (pin in pins) hangUp(socket) }
        // An answer the device does not read holds the lock until its connection closes.
        withContext(Dispatchers.IO) { hangUpDevice() }
        incoming.withLock { withContext(NonCancellable + Dispatchers.IO) {
            store.database.records().delete("sync:peer:$deviceId")
            reloadPeers()
            // It may have connected again meanwhile. An open connection counts as work, which keeps the app running in the background.
            hangUpDevice()
            library.forgetPeer(deviceId)
            lifecycle.withLock { if (state.value.peers.isEmpty() && offer.get() == null) stopListening() }
        } }
    }

    /** Closes [socket] even while another thread is stuck sending on it, which closing would otherwise wait for. */
    private fun hangUp(socket: SSLSocket) {
        runCatching { socket.setSoLinger(true, 1) }
        runCatching { socket.close() }
    }

    // lastSyncedAt is saved only once the peer merged everything, so later syncs can leave out what it already has.
    private suspend fun savePeer(peer: SyncPeer) {
        store.put("sync:peer:${peer.deviceId}", "sync-peers", peer)
        reloadPeers()
    }
    private suspend fun reloadPeers() {
        val peers = store.list<SyncPeer>("sync-peers").sortedBy { it.name }
        mutableState.update { it.copy(peers = peers) }
    }
    private suspend fun <T> operation(block: suspend () -> T): T = operations.withLock {
        mutableState.update { it.copy(busy = true, error = null) }
        try { withContext(Dispatchers.IO) { block() } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            mutableState.update { it.copy(error = (error as? SyncTransferTooLarge)?.message ?: "Device connection failed. Check the pairing and local network.") }
            throw error
        } finally { mutableState.update { it.copy(busy = false) } }
    }
    private suspend fun <T> connect(host: String, port: Int, pin: String, block: suspend (SSLSocket) -> T): T {
        val socket = lifecycle.withLock {
            check(!closed && server != null) { "Device sync is not listening" }
            (requireNotNull(tls).context { it == pin }.socketFactory.createSocket() as SSLSocket).also { sockets[it] = pin }
        }
        try {
            return socket.use {
                it.enabledProtocols = it.supportedProtocols.filter { protocol -> protocol == "TLSv1.3" || protocol == "TLSv1.2" }.toTypedArray()
                it.soTimeout = 15_000
                it.connect(InetSocketAddress(host, port), 10_000)
                it.startHandshake()
                block(it)
            }
        } finally { sockets.remove(socket) }
    }
    private fun validate(response: SyncResponse) {
        require(response.version == 1 && validId(response.deviceId) && response.name.length in 1..80 &&
            response.listeningPort in 1..65535) { "Invalid device response" }
    }
    private fun validId(value: String) = value.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
    private inline fun <reified T> write(socket: SSLSocket, value: T) {
        // Encoded and decoded as a stream, because a long listening history also needs several times its size in memory as one text.
        val message = Buffer().also { wire.encodeToBufferedSink(value, it) }
        if (message.size > MAX_SYNC_MESSAGE) throw SyncTransferTooLarge()
        DataOutputStream(socket.outputStream).apply { writeInt(message.size.toInt()); message.writeTo(this); flush() }
    }
    private inline fun <reified T> read(socket: SSLSocket, limit: Int = MAX_SYNC_MESSAGE): T {
        val input = DataInputStream(socket.inputStream)
        val size = input.readInt()
        require(size in 1..limit) { "Invalid device message size" }
        return wire.decodeFromBufferedSource<T>(Buffer().readFrom(input, size.toLong()))
    }
    override fun close() {
        closed = true
        offer.set(null)
        server?.close()
        sockets.keys.forEach(::hangUp)
        supervisor.cancel()
    }
    override suspend fun closeAndJoin() = withContext(NonCancellable) { close(); supervisor.join() }

    companion object {
        /** The error that answers a version which cannot receive a library too large for one message. */
        private const val TRANSFER_LIMIT = "transfer-limit"
        /** A pairing request carries only identifiers, a name and the secret. */
        private const val MAX_PAIRING_FRAME = 16 * 1024
        /** How long a connection may take for its handshake and, while an invitation is open, its pairing request. Until then it
         *  holds one of the few connection slots, so anyone on the network could otherwise keep them busy. */
        private const val AUTHORIZATION_TIMEOUT_MS = 5_000L
        private const val MATCHING_TIMEOUT_MS = 5 * 60_000
        /** Single byte that confirms a merged part of a sync. A message starts with its size, whose first byte is at most 2. */
        private const val SYNC_MERGED = 0x06
    }
}
