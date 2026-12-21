package me.d3sox.nevumi.navidrome

import kotlinx.coroutines.CancellationException

class NavidromeException(val code: Int) : Exception(when (code) {
    40 -> "The music server rejected the username or password"
    50 -> "This account does not have permission for that action"
    41 -> "This account cannot use token authentication. Use a local music-server account"
    60 -> "The music server requires an active Subsonic license"
    70 -> "The requested music server item was not found"
    20, 30 -> "The music server does not support this API version"
    else -> "The music server rejected that request"
})

class NavidromeRequestException(message: String = "Could not complete the music server request. Check your connection and server address.", val httpStatus: Int? = null,
    /** The request never reached the server, so repeating it later is safe. */
    val unreachable: Boolean = false,
    /** The connection itself failed (unreachable host, timeout, TLS or socket error), so every request would fail the same way. */
    val connectionFailure: Boolean = unreachable) : Exception(message)

/** Resolution and connection failures happen before any request is sent. */
internal fun Throwable.isUnreachableHost(): Boolean = this::class.simpleName in setOf("UnknownHostException", "ConnectException",
    "NoRouteToHostException", "ConnectTimeoutException", "UnresolvedAddressException")

/** Ktor wraps a failure while reading a response body, such as a read timeout, in a ClosedByteChannelException. */
private fun Throwable.withCauses(): Sequence<Throwable> = generateSequence(this) { it.cause }.take(8)

/** Failures of the connection rather than of one request: nothing else will succeed against this server right now. */
internal fun Throwable.isConnectionFailure(): Boolean = isUnreachableHost() || withCauses().any { it::class.simpleName in setOf("SocketTimeoutException",
    "HttpRequestTimeoutException", "SocketException", "SSLException", "SSLHandshakeException", "SSLPeerUnverifiedException",
    "EOFException", "IOException", "ProtocolException", "StreamResetException", "ConnectionShutdownException") }

internal const val SLOW_SERVER = "The music server took too long to respond. Try again later."

private fun Throwable.isTimeout(): Boolean = withCauses().any { it::class.simpleName in setOf("SocketTimeoutException", "HttpRequestTimeoutException") }

/** Timeouts, dropped connections and gateway errors, which a busy server or its proxy often clears within seconds. */
internal val NavidromeRequestException.transient: Boolean get() = connectionFailure && !unreachable || httpStatus in setOf(502, 503, 504)

private class DownloadCallbackFailure(val failure: Exception) : Exception()

internal suspend fun <T> serverRequest(block: suspend () -> T): T = try { block() }
    catch (cancelled: CancellationException) { throw cancelled }
    catch (local: DownloadCallbackFailure) { throw local.failure }
    catch (rejected: NavidromeException) { throw rejected }
    catch (safe: NavidromeRequestException) { throw safe }
    catch (error: Exception) {
        if (error.isTimeout()) throw NavidromeRequestException(SLOW_SERVER, connectionFailure = true)
        throw NavidromeRequestException(unreachable = error.isUnreachableHost(), connectionFailure = error.isConnectionFailure())
    }

internal suspend fun downloadCallback(block: suspend () -> Unit) {
    try { block() }
    catch (cancelled: CancellationException) { throw cancelled }
    catch (error: Exception) { throw DownloadCallbackFailure(error) }
}
