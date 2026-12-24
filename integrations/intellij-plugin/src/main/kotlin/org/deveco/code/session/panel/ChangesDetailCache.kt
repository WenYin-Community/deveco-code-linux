package org.deveco.code.session.panel

import org.deveco.code.acp.DevEcoHttpApi

internal class ChangesDetailCache {
    private data class Key(val filter: ChangesFilter, val base: String?, val path: String, val version: Long)

    private data class Entry(val value: DevEcoHttpApi.FileEditDiff, val bytes: Int)

    private val lock = Any()
    private val entries =
        object : LinkedHashMap<Key, Entry>(MAX_ENTRIES, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Entry>?): Boolean = size > MAX_ENTRIES
        }
    private var bytes = 0

    fun get(filter: ChangesFilter, base: String?, path: String, version: Long): DevEcoHttpApi.FileEditDiff? =
        synchronized(lock) {
            entries[Key(filter, base, path, version)]?.value
        }

    fun snapshot(filter: ChangesFilter, base: String?, version: Long): Map<String, DevEcoHttpApi.FileEditDiff> =
        synchronized(lock) {
            entries.entries
                .filter { (key, _) -> key.filter == filter && key.base == base && key.version == version }
                .associate { (key, entry) -> key.path to entry.value }
        }

    fun put(filter: ChangesFilter, base: String?, path: String, version: Long, value: DevEcoHttpApi.FileEditDiff) =
        synchronized(lock) {
            if (value.binary || value.truncated || value.noTextDiff) return@synchronized
            val entryBytes =
                ((value.beforeText?.length ?: 0) + (value.afterText?.length ?: 0) + (value.patch?.length ?: 0)) * 3
            if (entryBytes > MAX_BYTES) return@synchronized
            val key = Key(filter, base, path, version)
            entries.remove(key)?.let { bytes -= it.bytes }
            while (entries.isNotEmpty() && (entries.size >= MAX_ENTRIES || bytes + entryBytes > MAX_BYTES)) {
                val oldest = entries.entries.iterator().next()
                bytes -= oldest.value.bytes
                entries.remove(oldest.key)
            }
            entries[key] = Entry(value, entryBytes)
            bytes += entryBytes
        }

    private companion object {
        const val MAX_ENTRIES = 4
        const val MAX_BYTES = 4 * 1024 * 1024
    }
}
