package me.d3sox.nevumi.system

/** Called on a system thread when the listener uses the system's media controls; [positionMs] is only set for [SystemNative.SEEK]. */
internal fun interface MediaCommandListener {
    fun onCommand(command: Int, positionMs: Long)
}

/** What the system's media controls show. */
@Suppress("LongParameterList")
internal class NativeMedia(@JvmField val title: String, @JvmField val artist: String, @JvmField val album: String,
    @JvmField val artwork: String?, @JvmField val durationMs: Long, @JvmField val positionMs: Long, @JvmField val speed: Double,
    @JvmField val state: Int, @JvmField val canGoPrevious: Boolean, @JvmField val canGoNext: Boolean)

/**
 * JNI bridge to the services Windows and macOS only offer to native code (native/system). Linux reaches the same services over
 * D-Bus, so it neither builds nor loads this library.
 */
@Suppress("TooManyFunctions")
internal object SystemNative {
    init { loadNativeLibrary("nevumi_system") }

    /** The system's accent color as 0xRRGGBB, or -1. */
    external fun accentColor(): Int
    /** [CONNECTED] and [METERED] flags for the current connection. */
    external fun network(): Int
    external fun notify(title: String, text: String)

    external fun openMediaControls(listener: MediaCommandListener)
    /** Shows [media], or nothing when it is null. */
    external fun updateMediaControls(media: NativeMedia?)
    external fun closeMediaControls()

    /** Starts capturing the sound this process plays, in stereo; 0 when the system does not support it. */
    external fun openOwnAudio(): Long
    /** Waits briefly for captured samples and returns how many it stored in [samples]. */
    external fun readOwnAudio(handle: Long, samples: FloatArray): Int
    external fun closeOwnAudio(handle: Long)

    /** Windows: the user's music folder, which may have been moved to another drive. */
    external fun musicDirectory(): String
    /** Windows: encrypts [data] so that only this Windows account can decrypt it. */
    external fun protect(data: ByteArray): ByteArray
    external fun unprotect(data: ByteArray): ByteArray
    /** Windows: lets the running Nevumi bring its window to the front when a second launch asks for it. */
    external fun allowForeground()
    /** Windows: shows a file dialog and returns the chosen path, or null when it was cancelled. */
    external fun chooseFile(title: String, folder: Boolean, typeName: String?, patterns: String?, saveName: String?): String?

    /** macOS: whether VoiceOver is on. */
    external fun screenReader(): Boolean
    /** macOS: watches [folders] and everything inside them. */
    external fun openFolderWatch(folders: Array<String>): Long
    /** Waits up to [timeoutMs] for changed paths. */
    external fun readFolderWatch(handle: Long, timeoutMs: Long): Array<String>
    external fun closeFolderWatch(handle: Long)

    const val CONNECTED = 1
    const val METERED = 2

    const val STOPPED = 0
    const val PLAYING = 1
    const val PAUSED = 2

    const val PLAY = 1
    const val PAUSE = 2
    const val TOGGLE = 3
    const val STOP = 4
    const val PREVIOUS = 5
    const val NEXT = 6
    const val SEEK = 7
}

/** Asks the system for something the app can do without; null when the library is missing or the system does not answer. */
internal fun <T> systemValue(read: () -> T): T? = try { read() } catch (_: LinkageError) { null } catch (_: IllegalStateException) { null }

/** Starts a service that uses [SystemNative]. Without the library, it fails like any other unavailable service instead of ending the app. */
internal fun <T> systemService(start: () -> T): T = try { start() }
    catch (error: LinkageError) { throw IllegalStateException("Nevumi's system library could not be loaded", error) }
