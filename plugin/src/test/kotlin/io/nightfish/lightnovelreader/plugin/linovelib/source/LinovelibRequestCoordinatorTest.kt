package io.nightfish.lightnovelreader.plugin.linovelib.source

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class LinovelibRequestCoordinatorTest {
    @Test
    fun backToBackRequestsEarnCreditWhileReadingResponses() = runBlocking {
        var now = 0L
        val coordinator = LinovelibRequestCoordinator(waitForWindow = { now += it }, clock = { now })
        val starts = mutableListOf<Long>()
        repeat(8) {
            coordinator.execute {
                starts += now
                now += 700L
            }
        }
        assertEquals(listOf(0L, 700L, 1_400L, 2_100L, 2_800L, 3_500L, 4_200L, 5_000L), starts)
    }

    @Test
    fun consecutivePagesUseOnlyTheRefillingBudgetWhenThereIsNoCooldown() = runBlocking {
        var now = 0L
        val coordinator = LinovelibRequestCoordinator(waitForWindow = { now += it }, clock = { now })
        val starts = List(12) {
            coordinator.execute { now.also { now += 550L } }
        }
        assertEquals(
            listOf(
                0L, 550L, 1_100L, 1_650L, 2_200L, 3_000L, 4_000L, 5_000L,
                6_000L, 7_000L, 8_000L, 9_000L
            ),
            starts
        )
    }

    @Test
    fun fastRequestsAllowOnlyThreeInitialStartsEvenAfterALongIdlePeriod() = runBlocking {
        var now = 0L
        val coordinator = LinovelibRequestCoordinator(waitForWindow = { now += it }, clock = { now })
        repeat(2) {
            val base = now
            val starts = List(5) {
                coordinator.execute { (now - base).also { now += 200 } }
            }
            assertEquals(listOf(0L, 200L, 400L, 1_000L, 2_000L), starts)
            now += 60_000L
        }
    }

    @Test
    fun cancelledWaitKeepsPartialCreditButFailedAttemptsStillCount() = runBlocking {
        var now = 0L
        val waits = mutableListOf<Long>()
        val coordinator = LinovelibRequestCoordinator(
            waitForWindow = {
                waits += it
                if (waits.size == 1) awaitCancellation()
                now += it
            },
            clock = { now }
        )
        repeat(2) { coordinator.execute { now += 200L } }
        val failure = runCatching { coordinator.execute<Unit> { error("Failed after admission") } }
        assertTrue(failure.isFailure)
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.execute { error("Cancelled before admission") }
        }
        now += 100L
        waiting.cancelAndJoin()
        assertEquals(1_000L, coordinator.execute { now })
        assertEquals(listOf(600L, 500L), waits)
    }

    @Test
    fun cooldownAndRefillOverlapAndAnExtendedCooldownIsRecheckedAfterWaking() = runBlocking {
        var now = 0L
        val waits = mutableListOf<Long>()
        lateinit var coordinator: LinovelibRequestCoordinator
        coordinator = LinovelibRequestCoordinator(
            waitForWindow = {
                waits += it
                now += it
                if (waits.size == 1) {
                    coordinator.scheduleCooldown(1_500L)
                    coordinator.scheduleCooldown(100L)
                }
            },
            clock = { now }
        )
        repeat(3) { coordinator.execute { Unit } }
        coordinator.scheduleCooldown(700L)
        assertEquals(listOf(2_500L, 2_500L, 3_000L), List(3) { coordinator.execute { now } })
        assertEquals(listOf(1_000L, 1_500L, 500L), waits)
    }

    @Test
    fun `serializes request blocks`() = runBlocking {
        val coordinator = LinovelibRequestCoordinator(refillIntervalMillis = 0)
        val active = AtomicInteger(0)
        val maximum = AtomicInteger(0)

        val jobs = List(4) {
            launch {
                coordinator.execute {
                    val count = active.incrementAndGet()
                    maximum.updateAndGet { current -> maxOf(current, count) }
                    delay(20)
                    active.decrementAndGet()
                }
            }
        }
        jobs.forEach { it.join() }

        assertEquals(1, maximum.get())
    }

    @Test
    fun `cancels while waiting for request interval`() = runBlocking {
        val coordinator = LinovelibRequestCoordinator(refillIntervalMillis = 10_000)
        repeat(3) { coordinator.execute { Unit } }
        var entered = false
        val waiting = launch {
            coordinator.execute { entered = true }
        }

        delay(30)
        assertFalse(entered)
        withTimeout(500) { waiting.cancelAndJoin() }

        assertTrue(waiting.isCancelled)
        assertFalse(entered)
    }

    @Test
    fun `server cooldown delays an already queued request`() = runBlocking {
        withTimeout(2_000) {
            val coordinator = LinovelibRequestCoordinator(refillIntervalMillis = 0)
            val releaseFirst = CompletableDeferred<Unit>()
            val cooldownStartedAt = CompletableDeferred<Long>()
            val enteredAt = CompletableDeferred<Long>()
            val first = launch(start = CoroutineStart.UNDISPATCHED) {
                coordinator.execute {
                    releaseFirst.await()
                    cooldownStartedAt.complete(System.nanoTime())
                    coordinator.scheduleCooldown(200L)
                }
            }
            // 先让后一个请求进入队列，再释放第一个请求。
            val waiting = launch(start = CoroutineStart.UNDISPATCHED) {
                coordinator.execute { enteredAt.complete(System.nanoTime()) }
            }

            try {
                assertFalse(enteredAt.isCompleted)
                releaseFirst.complete(Unit)
                val elapsed = (enteredAt.await() - cooldownStartedAt.await()) / 1_000_000
                first.join()
                waiting.join()

                assertTrue("Queued request entered after only ${elapsed}ms", elapsed >= 190)
            } finally {
                first.cancelAndJoin()
                waiting.cancelAndJoin()
            }
        }
    }

    @Test
    fun `server cooldown delays a subsequent request`() = runBlocking {
        val coordinator = LinovelibRequestCoordinator(refillIntervalMillis = 0)
        coordinator.execute { coordinator.scheduleCooldown(120L) }
        val startedAt = System.currentTimeMillis()

        coordinator.execute { Unit }

        val elapsed = System.currentTimeMillis() - startedAt
        assertTrue("Next request entered after only ${elapsed}ms", elapsed >= 100)
    }

    @Test
    fun `very long cooldown is clamped to protection cap without overflow`() = runBlocking {
        var now = 1_000L
        val waits = mutableListOf<Long>()
        val coordinator = LinovelibRequestCoordinator(
            refillIntervalMillis = 0,
            waitForWindow = {
                waits += it
                now += it
            },
            clock = { now }
        )
        coordinator.execute { coordinator.scheduleCooldown(Long.MAX_VALUE) }

        val immediate = runCatching { coordinator.execute { "Unexpected request" } }.exceptionOrNull()
        assertTrue(immediate is LinovelibCooldownActiveException)
        assertEquals(
            LinovelibRequestPolicy.maxCooldownProtectionMillis,
            (immediate as LinovelibCooldownActiveException).remainingMillis
        )
        assertTrue(waits.isEmpty())

        now += LinovelibRequestPolicy.maxCooldownProtectionMillis - 20_000L
        assertEquals("Recovered", coordinator.execute { "Recovered" })
        assertEquals(listOf(20_000L), waits)
        assertEquals(1_000L + LinovelibRequestPolicy.maxCooldownProtectionMillis, now)
    }

    @Test
    fun `cooldown within max wait cap remains cancellable`() = runBlocking {
        val coordinator = LinovelibRequestCoordinator(0) { 1_000L }
        coordinator.execute { coordinator.scheduleCooldown(LinovelibRequestPolicy.maxCooldownWaitMillis) }

        assertNull(withTimeoutOrNull(100) { coordinator.execute { "Unexpected request" } })
    }

    @Test
    fun longCooldownFailsFastWithoutClearingDeadlineOrConsumingCreditThenWaitsWithinCap() = runBlocking {
        var now = 0L
        val waits = mutableListOf<Long>()
        val coordinator = LinovelibRequestCoordinator(
            waitForWindow = {
                waits += it
                now += it
            },
            clock = { now }
        )
        coordinator.execute { coordinator.scheduleCooldown(120_000L) }

        val atStart = runCatching { coordinator.execute { error("Should fast-fail at t=0") } }.exceptionOrNull()
        assertTrue(atStart is LinovelibCooldownActiveException)
        assertEquals(120_000L, (atStart as LinovelibCooldownActiveException).remainingMillis)
        assertTrue(waits.isEmpty())

        now = 20_000L
        val atTwentySeconds = runCatching { coordinator.execute { error("Should fast-fail at t=20s") } }.exceptionOrNull()
        assertTrue(atTwentySeconds is LinovelibCooldownActiveException)
        assertEquals(100_000L, (atTwentySeconds as LinovelibCooldownActiveException).remainingMillis)
        assertTrue(waits.isEmpty())

        now = 100_000L
        assertEquals(120_000L, coordinator.execute { now })
        assertEquals(listOf(20_000L), waits)
    }

    @Test
    fun fastFailOnLongCooldownDoesNotDeductRequestCredit() = runBlocking {
        var now = 0L
        val waits = mutableListOf<Long>()
        val coordinator = LinovelibRequestCoordinator(
            refillIntervalMillis = 1_000L,
            waitForWindow = {
                waits += it
                now += it
            },
            maxWaitMillis = 200L,
            clock = { now }
        )
        // Consume 1 of 3 initial credits (2_000ms left) and install a 500ms cooldown (> 200ms maxWaitMillis).
        coordinator.execute { coordinator.scheduleCooldown(500L) }

        repeat(5) {
            val failure = runCatching { coordinator.execute { error("Should fast-fail") } }.exceptionOrNull()
            assertTrue(failure is LinovelibCooldownActiveException)
            assertEquals(500L, (failure as LinovelibCooldownActiveException).remainingMillis)
        }
        assertTrue(waits.isEmpty())

        // At t=500ms credit refilled to 2_500ms; if fast-fails had deducted credit, two immediate calls would block.
        now = 500L
        assertEquals(listOf(500L, 500L), List(2) { coordinator.execute { now } })
        assertTrue(waits.isEmpty())
    }

    @Test
    fun cooldownExtendedAboveMaxWaitDuringWindowWaitFailsFastWithoutClearingDeadline() = runBlocking {
        var now = 0L
        val waits = mutableListOf<Long>()
        lateinit var coordinator: LinovelibRequestCoordinator
        coordinator = LinovelibRequestCoordinator(
            refillIntervalMillis = 0,
            waitForWindow = {
                waits += it
                now += it
                if (waits.size == 1) {
                    coordinator.scheduleCooldown(60_000L)
                }
            },
            clock = { now }
        )
        coordinator.scheduleCooldown(10_000L)

        val failure = runCatching { coordinator.execute { error("Should fail fast after extension") } }.exceptionOrNull()
        assertTrue(failure is LinovelibCooldownActiveException)
        assertEquals(60_000L, (failure as LinovelibCooldownActiveException).remainingMillis)
        assertEquals(listOf(10_000L), waits)

        val followUp = runCatching { coordinator.execute { error("Deadline must remain active") } }.exceptionOrNull()
        assertTrue(followUp is LinovelibCooldownActiveException)
        assertEquals(60_000L, (followUp as LinovelibCooldownActiveException).remainingMillis)
    }

    @Test
    fun releasingTheSlotWakesTheNextRequestWithoutWaitingForATimer() = runBlocking {
        val coordinator = LinovelibRequestCoordinator(refillIntervalMillis = 0)
        val order = mutableListOf<String>()
        coordinator.execute {
            launch(start = CoroutineStart.UNDISPATCHED) {
                coordinator.execute { order += "queued" }
            }
            order += "active"
        }

        // 只把执行权交给已经就绪的协程，不等待计时器。
        yield()
        assertEquals(listOf("active", "queued"), order)
    }

    @Test
    fun cancellingTheNewHeadBeforeItResumesPassesTheSlotOnWithoutSpendingCredit() = runBlocking {
        withTimeout(2_000) {
            var now = 0L
            val coordinator = LinovelibRequestCoordinator(waitForWindow = { now += it }, clock = { now })
            val starts = mutableListOf<Pair<Int, Long>>()
            val waiting = coordinator.execute {
                (1..2).map { index ->
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        coordinator.execute { starts += index to now }
                    }
                }
            }

            // 第一个等待者刚收到通知，还没在当前事件循环中恢复。
            waiting.first().cancel()
            waiting.forEach { it.join() }
            coordinator.execute { starts += 3 to now }

            assertEquals(listOf(2 to 0L, 3 to 0L), starts)
        }
    }

    @Test
    fun `serves queued requests in arrival order`() = runBlocking {
        val coordinator = LinovelibRequestCoordinator(refillIntervalMillis = 0)
        val releaseFirst = CompletableDeferred<Unit>()
        val first = launch { coordinator.execute { releaseFirst.await() } }
        delay(30)
        val order = mutableListOf<Int>()
        val waiting = (1..5).map { index ->
            launch { coordinator.execute { order += index } }.also { yield() }
        }

        releaseFirst.complete(Unit)
        first.join()
        waiting.forEach { it.join() }

        assertEquals((1..5).toList(), order)
    }

    @Test
    fun `releases request slot when block is cancelled`() = runBlocking {
        val coordinator = LinovelibRequestCoordinator(refillIntervalMillis = 0)
        val running = launch { coordinator.execute { awaitCancellation() } }
        delay(30)
        running.cancelAndJoin()

        var entered = false
        withTimeout(500) { coordinator.execute { entered = true } }

        assertTrue(entered)
    }

    @Test
    fun queuedCancellationsDoNotReleaseActiveSlotAndRemainingRequestsStayOrdered() = runBlocking {
        withTimeout(2_000) {
            val coordinator = LinovelibRequestCoordinator(refillIntervalMillis = 0)
            val active = AtomicInteger(0)
            val maximum = AtomicInteger(0)
            val order = mutableListOf<Int>()
            val running = launch(start = CoroutineStart.UNDISPATCHED) {
                coordinator.execute {
                    active.incrementAndGet()
                    try {
                        awaitCancellation()
                    } finally {
                        active.decrementAndGet()
                    }
                }
            }
            val waiting = (1..4).map { index ->
                launch(start = CoroutineStart.UNDISPATCHED) {
                    coordinator.execute {
                        val count = active.incrementAndGet()
                        maximum.updateAndGet { current -> maxOf(current, count) }
                        try {
                            order += index
                            yield()
                        } finally {
                            active.decrementAndGet()
                        }
                    }
                }
            }

            waiting[0].cancelAndJoin()
            waiting[2].cancelAndJoin()
            assertEquals(1, active.get())
            assertTrue(order.isEmpty())
            running.cancelAndJoin()
            waiting.forEach { it.join() }
            coordinator.execute { order += 5 }

            assertEquals(listOf(2, 4, 5), order)
            assertEquals(1, maximum.get())
            assertEquals(0, active.get())
        }
    }

    @Test
    fun `releases request slot when block throws`() = runBlocking {
        val coordinator = LinovelibRequestCoordinator(refillIntervalMillis = 0)
        runCatching { coordinator.execute<Unit> { error("expected") } }

        var entered = false
        withTimeout(500) { coordinator.execute { entered = true } }

        assertTrue(entered)
    }
}
