package io.nightfish.lightnovelreader.plugin.linovelib.source

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Retains recent, successfully parsed snapshots. */
internal class LinovelibRecentPages<T : Any>(
    private val cacheMillis: Long = 30_000L,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    private data class Entry<T>(val value: T, val storedAtMillis: Long)

    private val entries = linkedMapOf<String, Entry<T>>()

    @Synchronized
    fun get(key: String): T? {
        val entry = entries[key] ?: return null
        if (nowMillis() - entry.storedAtMillis >= cacheMillis) {
            entries.remove(key)
            return null
        }
        return entry.value
    }

    @Synchronized
    fun take(key: String): T? {
        val value = get(key)
        entries.remove(key)
        return value
    }

    @Synchronized
    fun remember(key: String, value: T) {
        val now = nowMillis()
        entries.entries.removeAll { now - it.value.storedAtMillis >= cacheMillis }
        entries.remove(key)
        entries[key] = Entry(value, now)
        if (entries.size > MAX_ENTRIES) entries.remove(entries.keys.first())
    }

    suspend fun load(url: String, allowCached: Boolean = true, parse: suspend () -> T?): T? {
        if (allowCached) get(url)?.let { return it }
        val page = parse() ?: return null
        currentCoroutineContext().ensureActive()
        remember(url, page)
        return page
    }

    private companion object {
        const val MAX_ENTRIES = 8
    }
}
