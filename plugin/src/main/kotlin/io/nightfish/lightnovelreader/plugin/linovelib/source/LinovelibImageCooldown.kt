package io.nightfish.lightnovelreader.plugin.linovelib.source

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal class LinovelibImageCooldown(
    val maxWaitMillis: Long = LinovelibRequestPolicy.maxCooldownWaitMillis,
    private val waitForCooldown: suspend (Long) -> Unit = { delay(it) },
    private val nowMillis: () -> Long = { (System.nanoTime() - startedAtNanos) / 1_000_000 }
) {
    init {
        require(maxWaitMillis >= 0L) { "maxWaitMillis must be non-negative" }
    }

    private val deadlines = mutableMapOf<String, Long>()

    @Synchronized
    fun postpone(host: String, delayMillis: Long) {
        if (delayMillis <= 0L) return
        val cappedDelay = delayMillis.coerceAtMost(LinovelibRequestPolicy.maxCooldownProtectionMillis)
        val now = nowMillis()
        deadlines.entries.removeAll { it.value <= now }
        val key = hostKey(host)
        val deadline = if (now > Long.MAX_VALUE - cappedDelay) Long.MAX_VALUE else now + cappedDelay
        deadlines[key] = maxOf(deadlines[key] ?: now, deadline)
    }

    @Synchronized
    fun remainingMillis(host: String): Long {
        val key = hostKey(host)
        val deadline = deadlines[key] ?: return 0L
        val remaining = deadline - nowMillis()
        if (remaining > 0L) return remaining
        deadlines.remove(key)
        return 0L
    }

    suspend fun await(host: String) {
        while (true) {
            currentCoroutineContext().ensureActive()
            val remaining = remainingMillis(host)
            if (remaining == 0L) return
            if (remaining > maxWaitMillis) {
                throw LinovelibCooldownActiveException(remaining)
            }
            waitForCooldown(remaining)
        }
    }

    private fun hostKey(host: String): String = host.lowercase()

    private companion object {
        val startedAtNanos = System.nanoTime()
    }
}
