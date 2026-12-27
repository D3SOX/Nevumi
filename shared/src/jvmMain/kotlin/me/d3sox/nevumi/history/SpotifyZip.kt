package me.d3sox.nevumi.history

import okio.BufferedSource
import okio.buffer
import okio.source
import java.util.zip.ZipInputStream

internal actual fun readZip(zip: BufferedSource, read: (name: String, content: BufferedSource) -> Unit) {
    val entries = ZipInputStream(zip.inputStream())
    while (true) {
        val entry = entries.nextEntry ?: break
        read(entry.name, entries.source().buffer())
    }
}
