package io.nightfish.lightnovelreader.plugin.linovelib.source

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.util.ArrayDeque
import kotlin.time.TimeSource

internal class LinovelibRequestCoordinator(
    private val refillIntervalMillis: Long = LinovelibRequestPolicy.refillIntervalMillis,
    private val waitForWindow: suspend (Long) -> Unit = { delay(it) },
    val maxWaitMillis: Long = LinovelibRequestPolicy.maxCooldownWaitMillis,
    private val clock: () -> Long = TimeSource.Monotonic.markNow().let { start ->
        { start.elapsedNow().inWholeMilliseconds }
    }
) {
    init {
        require(maxWaitMillis >= 0L) { "maxWaitMillis must be non-negative" }
    }

    private val queue = ArrayDeque<CompletableDeferred<Unit>>()
    private val stateLock = Any()
    // 按毫秒累计，保留不足一个令牌的余额。零间隔的内部队列只排队和检查冷却。
    private val maxCreditMillis = refillIntervalMillis * LinovelibRequestPolicy.requestCapacity
    private var creditMillis = maxCreditMillis
    private var lastRefillMillis = 0L
    private var blockedUntilMillis = 0L

    suspend fun <T> execute(block: suspend () -> T): T {
        val slot = CompletableDeferred<Unit>()
        val first = synchronized(queue) {
            queue.addLast(slot)
            queue.size == 1
        }
        try {
            if (!first) slot.await()
            awaitRequestWindow()
            return block()
        } finally {
            releaseRequestSlot(slot)
        }
    }

    fun scheduleCooldown(delayMillis: Long) {
        if (delayMillis <= 0L) return
        val cappedDelay = delayMillis.coerceAtMost(LinovelibRequestPolicy.maxCooldownProtectionMillis)
        synchronized(stateLock) {
            val now = clock()
            val deadline = if (now > Long.MAX_VALUE - cappedDelay) Long.MAX_VALUE else now + cappedDelay
            blockedUntilMillis = maxOf(blockedUntilMillis, deadline)
        }
    }

    private fun releaseRequestSlot(slot: CompletableDeferred<Unit>) {
        val next = synchronized(queue) {
            // 尚未轮到的请求取消时只移除自己。已到队首的请求即使在唤醒时取消，也要交接。
            if (queue.peekFirst() !== slot) {
                queue.remove(slot)
                return
            }
            queue.removeFirst()
            queue.peekFirst()
        }
        // 唤醒可能立即恢复下一条协程，在锁外执行。
        next?.complete(Unit)
    }

    private suspend fun awaitRequestWindow() {
        val context = currentCoroutineContext()
        while (true) {
            val waitMillis = synchronized(stateLock) {
                context.ensureActive()
                val now = clock()
                val cooldownRemaining = blockedUntilMillis - now
                if (cooldownRemaining > maxWaitMillis) {
                    throw LinovelibCooldownActiveException(cooldownRemaining)
                }
                creditMillis += (now - lastRefillMillis).coerceIn(0L, maxCreditMillis - creditMillis)
                lastRefillMillis = now
                val wait = maxOf(refillIntervalMillis - creditMillis, cooldownRemaining)
                if (wait <= 0L) {
                    creditMillis -= refillIntervalMillis
                    blockedUntilMillis = 0L
                    return
                }
                wait
            }
            waitForWindow(waitMillis)
        }
    }
}
