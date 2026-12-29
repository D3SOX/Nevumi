package me.d3sox.nevumi.visualizer

import me.d3sox.nevumi.system.loadNativeLibrary
import java.io.File
import java.io.IOException

/** Every handle belongs to its OpenGL thread, including destruction. */
object ProjectMNative {
    @Synchronized fun initialize() = loadNativeLibrary("nevumi_visualizer")
    external fun create(width: Int, height: Int, desktop: Boolean, textures: String): Long
    external fun loadData(handle: Long, preset: ByteArray, smooth: Boolean)
    external fun render(handle: Long, pcm: FloatArray, width: Int, height: Int, animate: Boolean = true): Int
    external fun pixels(handle: Long): ByteArray
    external fun destroy(handle: Long)

    /** Loads a preset file, retrying with MilkDrop's line joining when projectM rejects it. */
    fun loadPreset(handle: Long, file: File, smooth: Boolean) {
        // projectM cannot open paths with non-ASCII characters on Windows, so it only gets the file's bytes.
        val preset = try { file.readBytes() } catch (failure: IOException) { throw IllegalStateException(failure.message, failure) }
        try { loadData(handle, preset, smooth) }
        catch (failure: IllegalStateException) {
            // Latin-1 maps every byte to one character, so the retry keeps the file's other bytes unchanged.
            val joined = milkDropJoinedCode(preset.toString(Charsets.ISO_8859_1)) ?: throw failure
            loadData(handle, joined.toByteArray(Charsets.ISO_8859_1), smooth)
        }
    }
}
