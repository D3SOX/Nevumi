package me.d3sox.nevumi.system

import java.io.File

/** The packaged app's folder of native libraries and tools, or null on Android and in development runs without one. */
internal val nativeDirectory: File? = System.getProperty("compose.application.resources.dir")?.let { File(it, "native") }

/** Loads one of Nevumi's own JNI libraries. */
internal fun loadNativeLibrary(name: String) {
    if (nativeDirectory != null) System.load(File(nativeDirectory, System.mapLibraryName(name)).absolutePath)
    else System.loadLibrary(name)
}
