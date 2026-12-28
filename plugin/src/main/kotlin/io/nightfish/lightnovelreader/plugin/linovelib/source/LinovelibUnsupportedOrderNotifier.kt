package io.nightfish.lightnovelreader.plugin.linovelib.source

import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import java.util.IdentityHashMap

internal class LinovelibUnsupportedOrderNotifier(
    private val showMessage: (message: String, onHidden: () -> Unit) -> Unit,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val fallbackTimeoutMillis: Long = DEFAULT_FALLBACK_TIMEOUT_MILLIS
) {
    constructor(
        showMessage: (String) -> Unit,
        nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
        fallbackTimeoutMillis: Long = DEFAULT_FALLBACK_TIMEOUT_MILLIS
    ) : this(
        showMessage = { message, _ -> showMessage(message) },
        nowMillis = nowMillis,
        fallbackTimeoutMillis = fallbackTimeoutMillis
    )

    private class NotifiedOwnerEntry {
        val chapters = mutableSetOf<ReaderChapterKey>()
        var completionHandle: DisposableHandle? = null
    }

    private val lock = Any()
    private var showingToken = 0L
    private var shownAtMillis = 0L
    private var nextToken = 0L
    private var lifecycleGeneration = 0L
    private val notifiedByOwner = IdentityHashMap<Job, NotifiedOwnerEntry>()

    fun notify(
        @Suppress("UNUSED_PARAMETER") error: UnsupportedParagraphOrderScriptException,
        owner: Job? = null,
        chapter: ReaderChapterKey? = null
    ) {
        val normalizedChapter = chapter?.normalized()
        var token = 0L
        var seenLifecycleGeneration = 0L
        var createdEntry: NotifiedOwnerEntry? = null
        synchronized(lock) {
            if (owner != null && normalizedChapter != null &&
                notifiedByOwner[owner]?.chapters?.contains(normalizedChapter) == true
            ) {
                return
            }
            val now = nowMillis()
            if (showingToken != 0L && (now - shownAtMillis) < fallbackTimeoutMillis) {
                return
            }
            token = ++nextToken
            showingToken = token
            shownAtMillis = now
            seenLifecycleGeneration = lifecycleGeneration
            if (owner != null && normalizedChapter != null && !owner.isCompleted) {
                val existing = notifiedByOwner[owner]
                if (existing != null) {
                    existing.chapters += normalizedChapter
                } else {
                    val entry = NotifiedOwnerEntry().apply { chapters += normalizedChapter }
                    notifiedByOwner[owner] = entry
                    createdEntry = entry
                }
            }
        }

        val entry = createdEntry
        if (entry != null && owner != null) {
            val handle = owner.invokeOnCompletion {
                synchronized(lock) {
                    if (notifiedByOwner[owner] === entry) {
                        notifiedByOwner.remove(owner)
                    }
                }
            }
            var disposeHandle = false
            synchronized(lock) {
                if (lifecycleGeneration == seenLifecycleGeneration && notifiedByOwner[owner] === entry) {
                    if (owner.isCompleted) {
                        notifiedByOwner.remove(owner)
                        disposeHandle = true
                    } else {
                        entry.completionHandle = handle
                    }
                } else {
                    if (notifiedByOwner[owner] === entry) {
                        notifiedByOwner.remove(owner)
                    }
                    disposeHandle = true
                }
            }
            if (disposeHandle) {
                handle.dispose()
            }
        }

        val activeToken = token
        try {
            showMessage(MESSAGE) { clearShowing(activeToken) }
        } catch (throwable: Throwable) {
            clearShowing(activeToken)
            throw throwable
        }
    }

    fun clearOwners() {
        val handles = synchronized(lock) {
            lifecycleGeneration++
            if (notifiedByOwner.isEmpty()) {
                emptyList()
            } else {
                val collected = notifiedByOwner.values.mapNotNull { it.completionHandle }
                notifiedByOwner.clear()
                collected
            }
        }
        handles.forEach(DisposableHandle::dispose)
    }

    internal fun trackedOwnerCount(): Int = synchronized(lock) { notifiedByOwner.size }

    internal fun hasTrackedOwner(owner: Job): Boolean = synchronized(lock) {
        notifiedByOwner.containsKey(owner)
    }

    private fun clearShowing(token: Long) {
        synchronized(lock) {
            if (showingToken == token) {
                showingToken = 0L
            }
        }
    }

    companion object {
        private const val MESSAGE = "无法正确解析正文，请检查插件是否有更新"
        internal const val DEFAULT_FALLBACK_TIMEOUT_MILLIS = 4_000L
    }
}
