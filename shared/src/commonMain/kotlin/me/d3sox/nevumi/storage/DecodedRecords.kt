package me.d3sox.nevumi.storage

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer

/**
 * Keeps every record of a kind decoded. Most reads of a kind follow a write to one record, so only the records written since the
 * previous read are read and decoded again; the rest keep their earlier objects. The stored JSON is not kept, as it takes more
 * memory than the objects. [share] may replace parts of a decoded record with equal ones of earlier records, so that a large kind
 * holds them once.
 */
internal class DecodedRecords<T>(private val json: Json, private val serializer: KSerializer<T>, private val share: (T) -> T = { it }) {
    private val decoded = LinkedHashMap<String, T>()
    private var values = emptyList<T>()
    private var readRevision: Long? = null
    private var readDeletions = 0L

    /** Every record of [kind], reading their keys only after a deletion; the same list object as before while nothing changed. */
    suspend fun read(store: MusicStore, kind: String): List<T> {
        val records = store.database.records()
        // Taken before the records, so that one written meanwhile is read again the next time rather than missed.
        val revision = records.revision(kind)
        val deletions = records.revision("deleted:$kind")
        if (revision == readRevision && deletions == readDeletions) return values
        // The earlier objects only change once everything is read, so a read canceled halfway leaves them as they were.
        val written = LinkedHashMap<String, T>()
        store.forEachRecord(kind, readRevision) { written[it.key] = share(json.decodeFromString(serializer, it.value)) }
        val remaining = if (readRevision == null || deletions == readDeletions) null else records.keys(kind).toHashSet()
        // A transaction may roll back after this read, so what it wrote is not kept.
        val kept = !store.inTransaction()
        val current = if (kept) decoded else LinkedHashMap(decoded)
        current.putAll(written)
        if (remaining != null) current.keys.retainAll(remaining)
        return current.values.toList().also { if (kept) { readRevision = revision; readDeletions = deletions; values = it } }
    }
}

internal inline fun <reified T> decodedRecords(json: Json, noinline share: (T) -> T = { it }) = DecodedRecords(json, serializer<T>(), share)
