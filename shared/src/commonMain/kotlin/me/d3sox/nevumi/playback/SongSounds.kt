package me.d3sox.nevumi.playback

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import me.d3sox.nevumi.library.TrackSource
import me.d3sox.nevumi.storage.MusicStore
import me.d3sox.nevumi.storage.decodedRecords

/** The [profile] of a source, empty when nothing could be heard, and the [file] it was heard in. */
@Serializable
private data class SoundRecord(val sourceId: String, val file: String, val profile: String = "")

/** Changes with the file, so a replaced one is heard again. */
private val TrackSource.file get() = "$modifiedAt:$indexedSize"

/** What a source's sound is known by, so that the sound of a file that was replaced is no longer found. */
internal val TrackSource.heardAs get() = heardAs(id, file)
private fun heardAs(sourceId: String, file: String) = "$sourceId $file"

/** Keeps the [SoundProfile] of each song on this device, for finding songs that sound alike. */
class SongSounds(private val store: MusicStore, private val waveforms: AudioWaveforms) {
    private class Sound(val file: String, val profile: SoundProfile?)
    private val reading = Mutex()
    private val records = decodedRecords<SoundRecord>(store.json)
    private var sounds = emptyMap<String, Sound>()
    private var readRevision: Long? = null
    private var profiles = emptyMap<String, SoundProfile>()
    /** Files that could not be decoded, which may succeed after a restart, such as when no decoder was free. */
    private val failed = MutableStateFlow(emptySet<String>())

    private suspend fun all(): Map<String, Sound> = reading.withLock {
        val revision = store.revision(KIND)
        if (revision != readRevision) {
            val known = sounds
            sounds = records.read(store, KIND).associate { record ->
                record.sourceId to (known[record.sourceId]?.takeIf { it.file == record.file } ?: Sound(record.file, SoundProfile.decode(record.profile)))
            }
            profiles = buildMap { for ((id, sound) in sounds) sound.profile?.let { put(heardAs(id, sound.file), it) } }
            readRevision = revision
        }
        sounds
    }

    /** The profiles known so far, by [heardAs]; the same map until more are. */
    internal suspend fun profiles(): Map<String, SoundProfile> { all(); return profiles }

    /** Whether [source] needs no more listening for now, as its sound is known or cannot be. */
    suspend fun prepared(source: TrackSource): Boolean = source.kind.streams || !source.available || source.heardAs in failed.value ||
        all()[source.id]?.file == source.file

    /** Listens to [source] unless that was done before. */
    suspend fun prepare(source: TrackSource, durationMs: Long) {
        if (prepared(source)) return
        val profile = try { waveforms.sound(source, durationMs) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failed.update { it + source.heardAs }; return }
        store.put("sound:${source.id}", KIND, SoundRecord(source.id, source.file, profile?.encode().orEmpty()))
    }

    private companion object { const val KIND = "sounds" }
}
