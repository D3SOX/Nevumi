package me.d3sox.nevumi.soundcloud

import me.d3sox.nevumi.system.DesktopSystem
import me.d3sox.nevumi.system.SystemNative
import me.d3sox.nevumi.system.systemValue
import java.io.File

/** The user's music folder. */
fun musicDirectory(): String = when (DesktopSystem.current) {
    DesktopSystem.LINUX -> xdgMusicDirectory()
    DesktopSystem.WINDOWS -> systemValue { SystemNative.musicDirectory() } ?: homeMusicDirectory()
    DesktopSystem.MACOS -> homeMusicDirectory()
}

private fun homeMusicDirectory() = File(System.getProperty("user.home"), "Music").path

/** The music folder from XDG user directories, or ~/Music. */
internal fun xdgMusicDirectory(environment: Map<String, String> = System.getenv(), home: String = System.getProperty("user.home")): String {
    environment["XDG_MUSIC_DIR"]?.takeIf { it.startsWith("/") }?.let { return it }
    val config = environment["XDG_CONFIG_HOME"]?.takeIf { it.isNotBlank() } ?: "$home/.config"
    val configured = try { File(config, "user-dirs.dirs").readLines() } catch (_: Exception) { emptyList() }
        .firstOrNull { it.trimStart().startsWith("XDG_MUSIC_DIR=") }
        ?.substringAfter('=')?.trim()?.removeSurrounding("\"")?.replace("\$HOME", home)?.trimEnd('/')
    // A music directory equal to the home directory means the user disabled it.
    return configured?.takeIf { it.startsWith("/") && it != home.trimEnd('/') } ?: "$home/Music"
}
