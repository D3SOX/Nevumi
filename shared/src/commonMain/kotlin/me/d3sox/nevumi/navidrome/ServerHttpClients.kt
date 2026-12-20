package me.d3sox.nevumi.navidrome

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.Job

internal class ConfiguredClients(val redirecting: HttpClient, val direct: HttpClient) {
    fun close() { redirecting.close(); direct.close() }
}

@OptIn(ExperimentalAtomicApi::class)
private val configuredClients = AtomicReference(mapOf<Pair<HttpClient, Long>, ConfiguredClients>())

/**
 * The clients requests use, configured from [http]. They share its engine's connections and live until [http] closes, so a
 * refresh's thousands of requests set up none, and a replaced or probing [NavidromeClient] leaves nothing open behind.
 */
@OptIn(ExperimentalAtomicApi::class)
internal fun configuredClients(http: HttpClient, idleTimeoutMillis: Long): ConfiguredClients {
    val key = http to idleTimeoutMillis
    configuredClients.load()[key]?.let { return it }
    // OkHttp gives up on a response that takes more than ten seconds to start, long before a busy server answers.
    // Its socket timeout bounds each wait for data, from the first byte of the response to every later read of the body.
    fun configured(followRedirects: Boolean) = http.config {
        this.followRedirects = followRedirects
        install(HttpTimeout) { socketTimeoutMillis = idleTimeoutMillis }
    }
    val created = ConfiguredClients(configured(followRedirects = true), configured(followRedirects = false))
    while (true) {
        val current = configuredClients.load()
        current[key]?.let { created.close(); return it }
        if (configuredClients.compareAndSet(current, current + (key to created))) break
    }
    http.coroutineContext[Job]?.invokeOnCompletion {
        while (true) { val current = configuredClients.load(); if (configuredClients.compareAndSet(current, current - key)) break }
        created.close()
    }
    return created
}
