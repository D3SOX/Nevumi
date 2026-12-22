package me.d3sox.nevumi.system

import java.io.File

/** The desktop systems Nevumi runs on; [displayName] names this device in reports and to paired devices. */
enum class DesktopSystem(val displayName: String) {
    LINUX("Linux"), WINDOWS("Windows"), MACOS("macOS");

    companion object {
        val current: DesktopSystem = System.getProperty("os.name").let { name ->
            when {
                name.startsWith("Windows") -> WINDOWS
                name.startsWith("Mac") -> MACOS
                else -> LINUX
            }
        }
    }
}

private const val APP_ID = "me.d3sox.nevumi"
private val home: String get() = System.getProperty("user.home")
private fun environment(name: String) = System.getenv(name)?.takeIf { it.isNotBlank() }
private val localAppData: String get() = environment("LOCALAPPDATA") ?: File(home, "AppData/Local").path

/** Where the library, downloads and artwork are kept unless another folder is chosen at launch. */
fun defaultDataDirectory(): File = when (DesktopSystem.current) {
    DesktopSystem.LINUX -> File(environment("XDG_DATA_HOME") ?: "$home/.local/share", APP_ID)
    DesktopSystem.WINDOWS -> File(localAppData, APP_ID)
    DesktopSystem.MACOS -> File(home, "Library/Application Support/$APP_ID")
}

/** Where files are kept that Nevumi can make again. */
internal fun cacheDirectory(): File = when (DesktopSystem.current) {
    DesktopSystem.LINUX -> File(environment("XDG_CACHE_HOME") ?: "$home/.cache", "nevumi")
    DesktopSystem.WINDOWS -> File(localAppData, "$APP_ID/cache")
    DesktopSystem.MACOS -> File(home, "Library/Caches/$APP_ID")
}

/** The bundled FFmpeg on Windows and macOS. Linux packages depend on the system's or put theirs on the path. */
internal val ffmpegCommand: String = File(nativeDirectory, if (DesktopSystem.current == DesktopSystem.WINDOWS) "ffmpeg.exe" else "ffmpeg")
    .takeIf { nativeDirectory != null && it.isFile }?.path ?: "ffmpeg"

/** The bundled libmpv on Windows and macOS, or the name the system's library loader finds it by. */
internal val mpvLibrary: String = File(nativeDirectory, if (DesktopSystem.current == DesktopSystem.WINDOWS) "libmpv-2.dll" else "libmpv.2.dylib")
    .takeIf { nativeDirectory != null && it.isFile }?.path ?: "mpv"

/** Windows only lets the program the user just started bring a window to the front, so a second launch hands that right on. */
fun allowRunningPlayerToFront() {
    if (DesktopSystem.current == DesktopSystem.WINDOWS) try { SystemNative.allowForeground() } catch (_: LinkageError) { }
}
