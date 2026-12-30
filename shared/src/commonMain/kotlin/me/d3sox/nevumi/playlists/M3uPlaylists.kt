package me.d3sox.nevumi.playlists

import me.d3sox.nevumi.library.*
import io.ktor.http.URLDecodeException
import io.ktor.http.decodeURLPart
import io.ktor.http.encodeURLParameter
import okio.Path
import okio.Path.Companion.toPath

private val windowsDrive = Regex("""^/?[A-Za-z]:[/\\]""")

/** Windows paths may use either slash, and a file URI puts one before the drive, as in file:///C:/Music. */
private fun String.asFilePath(): Path = (if (windowsDrive.containsMatchIn(this)) removePrefix("/").replace('/', '\\') else this).toPath().normalized()

data class PlaylistImport(val playlist: Playlist, val unresolved: List<String>)

class M3uPlaylists(private val library: MusicLibrary, private val playlists: Playlists? = null) {
    suspend fun import(name: String, text: String, baseLocation: String = ""): PlaylistImport {
        val aliases = library.tracks().flatMap { track -> track.sources.flatMap { source ->
            (if (source.kind == SourceKind.SERVER) listOf(location(source)) else listOfNotNull(source.location, source.filePath))
                .map { normalize(it) to track.id }
        } }
        val locations = aliases
            .groupBy({ it.first }, { it.second }).mapValues { (_, ids) -> ids.distinct().singleOrNull() }
        val filesByName = aliases.filter { "://" !in it.first }.map { (path, id) -> path.toPath() to id }.filter { it.first.isAbsolute }.groupBy { it.first.name }
        val ids = mutableListOf<String>()
        val unresolved = mutableListOf<String>()
        fun find(entry: String): String? {
            val target = when {
                entry.contains("://") -> normalize(entry)
                else -> entry.asFilePath().let { if (it.isAbsolute || baseLocation.isBlank()) it else baseLocation.toPath() / it }.normalized().toString()
            }
            locations[target]?.let { return it }
            val relative = target.takeIf { baseLocation.isBlank() && "://" !in it }?.toPath()?.takeIf { it.isRelative && it.segments.firstOrNull() != ".." }
                ?: return null
            return filesByName[relative.name].orEmpty().filter { (path, _) -> path.segments.takeLast(relative.segments.size) == relative.segments }
                .map { it.second }.distinct().singleOrNull()
        }
        text.removePrefix("\uFEFF").lineSequence().map(String::trim).filter { it.isNotEmpty() && !it.startsWith('#') }.forEach { entry ->
            val id = find(entry)
            if (id == null) unresolved += entry else ids += id
        }
        return PlaylistImport(requireNotNull(playlists) { "Playlists are unavailable" }.create(name, ids), unresolved)
    }

    private fun normalize(location: String): String = when {
        // An address with a bare percent sign was never encoded, so its path is meant as written.
        location.startsWith("file://") -> location.removePrefix("file://").let { try { it.decodeURLPart() } catch (_: URLDecodeException) { it } }
            .asFilePath().toString()
        location.contains("://") -> location
        else -> location.asFilePath().toString()
    }

    suspend fun export(id: String): String {
        val playlist = requireNotNull(requireNotNull(playlists).get(id)) { "Playlist is missing" }
        return exportTracks(playlist.trackIds)
    }

    suspend fun exportTracks(trackIds: List<String>): String {
        return buildString {
            appendLine("#EXTM3U")
            trackIds.forEach { trackId ->
                val track = requireNotNull(library.findTrack(trackId)) { "A playlist song is missing from the library" }
                // A missing local copy would export a dead path, so an available source of any kind comes first.
                val source = track.sources.filter { it.available }.ifEmpty { track.sources }.let { sources ->
                    sources.firstOrNull { it.kind == SourceKind.LOCAL } ?: sources.firstOrNull { it.kind == SourceKind.SERVER } ?: sources.firstOrNull()
                }
                val entry = location(requireNotNull(source) { "A playlist song has no source" })
                require('\n' !in entry && '\r' !in entry) { "A file name contains a line break and cannot be exported to M3U" }
                val description = listOf(track.metadata.artist, track.metadata.title).filter(String::isNotBlank)
                    .joinToString(" - ").replace('\n', ' ').replace('\r', ' ')
                appendLine("#EXTINF:${track.metadata.durationMs / 1000},$description")
                appendLine(entry)
            }
        }
    }

    private fun location(source: TrackSource): String = if (source.kind == SourceKind.SERVER) {
        require(source.id.startsWith("server:")) { "The server source has no connection identity" }
        val server = source.id.removePrefix("server:").substringBefore(':')
        "navidrome://$server/${source.location.encodeURLParameter()}"
    } else {
        val location = source.filePath ?: source.location
        if (location.contains("://")) location else location.toPath().normalized().toString()
    }
}
