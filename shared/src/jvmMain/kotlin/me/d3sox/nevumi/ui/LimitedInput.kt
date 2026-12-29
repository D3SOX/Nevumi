package me.d3sox.nevumi.ui

import okio.buffer
import okio.source
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/** Everything this stream holds, or an error with [message] once that is more than [limit] bytes. */
internal fun InputStream.readLimited(limit: Long, message: String): ByteArray {
    val input = source().buffer()
    require(!input.request(limit + 1)) { message }
    return input.readByteArray()
}

internal fun readArtwork(input: InputStream): ByteArray = input.readLimited(64L shl 20, "Choose a valid artwork image")

internal fun readEqualizer(input: InputStream): String =
    input.readLimited(64L shl 10, "Choose an equalizer file smaller than 64 KiB").decodeToString()

internal fun readPlaylist(input: InputStream): String {
    val bytes = input.readLimited(16L shl 20, "Choose a playlist smaller than 16 MiB")
    // A new decoder reports what is not UTF-8 instead of replacing it.
    return try { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString() }
        catch (_: CharacterCodingException) { throw IllegalArgumentException("Save the playlist as UTF-8 and try again") }
}
