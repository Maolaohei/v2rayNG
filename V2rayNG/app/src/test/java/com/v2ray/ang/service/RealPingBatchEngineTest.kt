package com.v2ray.ang.service

import com.v2ray.ang.dto.RealPingEvent
import com.v2ray.ang.handler.RealPingProbeHandle
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RealPingBatchEngineTest {

    @Test
    fun concurrencyNeverExceedsRequestedAndAllTasksFinish() {
        val dispatchers = CopyOnWriteArrayList<ExecutorCoroutineDispatcher>()
        val executors = CopyOnWriteArrayList<java.util.concurrent.ExecutorService>()
        val pool = RealPingExecutionPool(maxWorkers = 4) {
            Executors.newFixedThreadPool(4).also { executors += it }.asCoroutineDispatcher().also { dispatchers += it }
        }
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val events = CopyOnWriteArrayList<RealPingEvent>()
        val finished = CountDownLatch(1)
        val guids = (0 until 12).map { "g$it" }
        val engine = RealPingBatchEngine(
            guids = guids,
            requestedConcurrency = 2,
            pool = pool,
            runner = { guid, _ ->
                val current = active.incrementAndGet()
                maxActive.accumulateAndGet(current, ::maxOf)
                entered.countDown()
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    guid.removePrefix("g").toLong() + 1L
                } finally {
                    active.decrementAndGet()
                }
            },
            onEvent = { event ->
                events += event
                if (event is RealPingEvent.Finish) finished.countDown()
            },
        )

        try {
            engine.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            Thread.sleep(80)
            assertEquals(2, active.get())
            assertEquals(2, maxActive.get())
            assertEquals(1, pool.activeLeaseCount)
            assertEquals(1, dispatchers.size)

            release.countDown()
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            assertTrue(waitUntil { pool.activeLeaseCount == 0 })
            assertTrue(executors.single().isShutdown)

            val results = events.filterIsInstance<RealPingEvent.Result>()
            assertEquals(guids.toSet(), results.map { it.guid }.toSet())
            assertEquals(guids.size, results.size)
            results.forEach { result ->
                assertEquals(result.guid.removePrefix("g").toLong() + 1L, result.delayMillis)
            }
            assertEquals(guids.size, events.filterIsInstance<RealPingEvent.Progress>().size)
            assertEquals(listOf("0"), events.filterIsInstance<RealPingEvent.Finish>().map { it.status })
            assertTrue(events.last() is RealPingEvent.Finish)
            assertEquals(2, maxActive.get())
        } finally {
            release.countDown()
            engine.cancel()
            dispatchers.forEach { it.close() }
        }
    }

    @Test
    fun workerCountIsBoundedByPoolLimitAndBatchSize() {
        assertEquals(32, MAX_REAL_PING_WORKERS)
        assertEquals(32, effectiveRealPingConcurrency(requested = 128, taskCount = 1_000))
        assertEquals(3, effectiveRealPingConcurrency(requested = 128, taskCount = 100, maxWorkers = 3))
        assertEquals(5, effectiveRealPingConcurrency(requested = 16, taskCount = 5))
        assertEquals(1, effectiveRealPingConcurrency(requested = 0, taskCount = 5))
        assertEquals(0, effectiveRealPingConcurrency(requested = 16, taskCount = 0))

        val pool = RealPingExecutionPool(maxWorkers = 3)
        val entered = CountDownLatch(3)
        val release = CountDownLatch(1)
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val finished = CountDownLatch(1)
        val resultCount = AtomicInteger(0)
        val engine = RealPingBatchEngine(
            guids = (0 until 60).map { "g$it" },
            requestedConcurrency = 128,
            pool = pool,
            runner = { _, _ ->
                val current = active.incrementAndGet()
                maxActive.accumulateAndGet(current, ::maxOf)
                entered.countDown()
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    1L
                } finally {
                    active.decrementAndGet()
                }
            },
            onEvent = { event ->
                if (event is RealPingEvent.Result) resultCount.incrementAndGet()
                if (event is RealPingEvent.Finish) finished.countDown()
            },
        )

        try {
            engine.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            Thread.sleep(80)
            assertEquals(3, active.get())
            assertEquals(3, maxActive.get())
            release.countDown()
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            assertTrue(waitUntil { pool.activeLeaseCount == 0 })
            assertEquals(60, resultCount.get())
            assertEquals(3, maxActive.get())
        } finally {
            release.countDown()
            engine.cancel()
        }
    }

    @Test
    fun sharedPoolReusesDispatcherAndClosesAfterLastIdempotentRelease() {
        val executors = CopyOnWriteArrayList<java.util.concurrent.ExecutorService>()
        val pool = RealPingExecutionPool(maxWorkers = 2) {
            Executors.newFixedThreadPool(2).also { executors += it }.asCoroutineDispatcher()
        }

        val first = pool.acquire()
        val second = pool.acquire()
        assertSame(first.dispatcher, second.dispatcher)
        assertEquals(1, executors.size)
        assertEquals(2, pool.activeLeaseCount)

        first.close()
        first.close()
        assertTrue(first.isClosed)
        assertEquals(1, pool.activeLeaseCount)
        assertFalse(executors[0].isShutdown)

        second.close()
        second.close()
        assertTrue(second.isClosed)
        assertEquals(0, pool.activeLeaseCount)
        assertTrue(executors[0].isShutdown)

        val third = pool.acquire()
        assertNotSame(first.dispatcher, third.dispatcher)
        assertEquals(2, executors.size)
        assertEquals(1, pool.activeLeaseCount)
        third.close()
        third.close()
        assertEquals(0, pool.activeLeaseCount)
        assertTrue(executors[1].isShutdown)
    }

    @Test
    fun concurrentBatchesShareOneDispatcherUntilBothComplete() {
        val executors = CopyOnWriteArrayList<java.util.concurrent.ExecutorService>()
        val dispatchers = CopyOnWriteArrayList<ExecutorCoroutineDispatcher>()
        val pool = RealPingExecutionPool(maxWorkers = 2) {
            Executors.newFixedThreadPool(2).also { executors += it }.asCoroutineDispatcher().also { dispatchers += it }
        }
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val finishedA = CountDownLatch(1)
        val finishedB = CountDownLatch(1)
        val runner: suspend (String, RealPingProbeHandle) -> Long = { _, _ ->
            entered.countDown()
            if (!release.await(5, TimeUnit.SECONDS)) -1L else 11L
        }
        val engineA = RealPingBatchEngine(
            guids = listOf("a"),
            requestedConcurrency = 1,
            pool = pool,
            runner = runner,
            onEvent = { if (it is RealPingEvent.Finish) finishedA.countDown() },
        )
        val engineB = RealPingBatchEngine(
            guids = listOf("b"),
            requestedConcurrency = 1,
            pool = pool,
            runner = runner,
            onEvent = { if (it is RealPingEvent.Finish) finishedB.countDown() },
        )

        try {
            engineA.start()
            engineB.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(1, dispatchers.size)
            assertEquals(1, executors.size)
            assertEquals(2, pool.activeLeaseCount)
            assertFalse(executors.single().isShutdown)

            release.countDown()
            assertTrue(finishedA.await(5, TimeUnit.SECONDS))
            assertTrue(finishedB.await(5, TimeUnit.SECONDS))
            assertTrue(waitUntil { pool.activeLeaseCount == 0 })
            assertTrue(executors.single().isShutdown)
        } finally {
            release.countDown()
            engineA.cancel()
            engineB.cancel()
            dispatchers.forEach { it.close() }
        }
    }

    @Test
    fun cancelClosesActiveProbeResourcesAndNeverEmitsFailureResult() {
        val executors = CopyOnWriteArrayList<java.util.concurrent.ExecutorService>()
        val pool = RealPingExecutionPool(maxWorkers = 2) {
            Executors.newFixedThreadPool(2).also { executors += it }.asCoroutineDispatcher()
        }
        val entered = CountDownLatch(2)
        val events = CopyOnWriteArrayList<RealPingEvent>()
        val closeCounts = ConcurrentHashMap<String, AtomicInteger>()
        val engine = RealPingBatchEngine(
            guids = (0 until 30).map { "g$it" },
            requestedConcurrency = 2,
            pool = pool,
            runner = { guid, handle: RealPingProbeHandle ->
                handle.throwIfCancelled()
                val gate = CountDownLatch(1)
                val closeCount = AtomicInteger(0)
                closeCounts[guid] = closeCount
                val resource = Closeable {
                    closeCount.incrementAndGet()
                    gate.countDown()
                }
                if (!handle.register(resource)) throw CancellationException("cancelled before registration")
                entered.countDown()
                try {
                    gate.await(5, TimeUnit.SECONDS)
                    handle.throwIfCancelled()
                    throw AssertionError("cancelled probe returned a value")
                } catch (e: InterruptedException) {
                    handle.throwIfCancelled()
                    throw e
                } finally {
                    if (handle.unregister(resource)) resource.close()
                }
            },
            onEvent = { events += it },
        )

        engine.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(1, pool.activeLeaseCount)
            assertTrue(events.isEmpty())

            engine.cancel()
            engine.cancel()

            assertTrue(waitUntil { pool.activeLeaseCount == 0 })
            assertTrue(executors.single().isShutdown)
            assertEquals(2, closeCounts.size)
            assertTrue(closeCounts.values.all { it.get() == 1 })
            assertEquals(0, entered.count)
            assertTrue(events.isEmpty(), "cancelled tasks must not emit Result(-1), Progress or Finish")
        } finally {
            engine.cancel()
        }
    }

    @Test
    fun cancelHoldsLeaseUntilNonCooperativeProbeReturnsAndSuppressesLateMinusOne() {
        val executors = CopyOnWriteArrayList<java.util.concurrent.ExecutorService>()
        val pool = RealPingExecutionPool(maxWorkers = 2) {
            Executors.newFixedThreadPool(2).also { executors += it }.asCoroutineDispatcher()
        }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val events = CopyOnWriteArrayList<RealPingEvent>()
        val engine = RealPingBatchEngine(
            guids = listOf("g1", "g2"),
            requestedConcurrency = 1,
            pool = pool,
            runner = { _, _ ->
                entered.countDown()
                while (true) {
                    try {
                        if (release.await(5, TimeUnit.SECONDS)) break
                    } catch (_: InterruptedException) {
                        // Simulate a blocking native call which ignores interrupts.
                    }
                }
                -1L
            },
            onEvent = { events += it },
        )

        try {
            engine.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            engine.cancel()

            assertEquals(1, pool.activeLeaseCount)
            assertFalse(executors.single().isShutdown)
            assertTrue(events.isEmpty())

            release.countDown()
            assertTrue(waitUntil { pool.activeLeaseCount == 0 })
            assertTrue(executors.single().isShutdown)
            assertTrue(events.isEmpty(), "late native failure must not be published after cancellation")
        } finally {
            release.countDown()
            engine.cancel()
        }
    }

    @Test
    fun ordinaryProbeExceptionBecomesFailureResultWithoutAbortingBatch() {
        val pool = RealPingExecutionPool(maxWorkers = 2)
        val events = CopyOnWriteArrayList<RealPingEvent>()
        val failures = CopyOnWriteArrayList<Throwable>()
        val finished = CountDownLatch(1)
        val engine = RealPingBatchEngine(
            guids = listOf("bad", "ok"),
            requestedConcurrency = 2,
            pool = pool,
            runner = { guid, _ ->
                if (guid == "bad") throw IllegalStateException("fixture failure")
                42L
            },
            onEvent = { event ->
                events += event
                if (event is RealPingEvent.Finish) finished.countDown()
            },
            onFailure = { failures += it },
        )

        engine.start()
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        assertTrue(waitUntil { pool.activeLeaseCount == 0 })

        val results = events.filterIsInstance<RealPingEvent.Result>().associate { it.guid to it.delayMillis }
        assertEquals(mapOf("bad" to -1L, "ok" to 42L), results)
        assertEquals(1, failures.size)
        assertTrue(failures.single() is IllegalStateException)
        assertEquals(2, events.filterIsInstance<RealPingEvent.Progress>().size)
        assertEquals(listOf("0"), events.filterIsInstance<RealPingEvent.Finish>().map { it.status })
    }

    @Test
    fun callbackFailureDoesNotPreventRemainingResultsOrFinish() {
        val pool = RealPingExecutionPool(maxWorkers = 2)
        val failures = CopyOnWriteArrayList<Throwable>()
        val resultGuids = CopyOnWriteArrayList<String>()
        val finishStatuses = CopyOnWriteArrayList<String>()
        val finished = CountDownLatch(1)
        val engine = RealPingBatchEngine(
            guids = listOf("a", "b", "c"),
            requestedConcurrency = 1,
            pool = pool,
            runner = { _, _ -> 7L },
            onEvent = { event ->
                if (event is RealPingEvent.Result) {
                    if (event.guid == "a") throw IllegalStateException("fixture callback failure")
                    resultGuids += event.guid
                } else if (event is RealPingEvent.Finish) {
                    finishStatuses += event.status
                    finished.countDown()
                }
            },
            onFailure = { failures += it },
        )

        engine.start()
        assertTrue(finished.await(5, TimeUnit.SECONDS), "ordinary callback failure must not lose Finish")
        assertTrue(waitUntil { pool.activeLeaseCount == 0 })
        assertEquals(listOf("b", "c"), resultGuids)
        assertEquals(listOf("0"), finishStatuses)
        assertEquals(1, failures.size)
        assertTrue(failures.single() is IllegalStateException)
    }

    @Test
    fun cancelFromResultCallbackStopsRemainingWorkWithoutDeadlock() {
        val executors = CopyOnWriteArrayList<java.util.concurrent.ExecutorService>()
        val pool = RealPingExecutionPool(maxWorkers = 2) {
            Executors.newFixedThreadPool(2).also { executors += it }.asCoroutineDispatcher()
        }
        val engineRef = AtomicReference<RealPingBatchEngine>()
        val events = CopyOnWriteArrayList<RealPingEvent>()
        val engine = RealPingBatchEngine(
            guids = (0 until 20).map { "g$it" },
            requestedConcurrency = 1,
            pool = pool,
            runner = { _, _ -> 7L },
            onEvent = { event ->
                events += event
                if (event is RealPingEvent.Result) engineRef.get().cancel()
            },
        )
        engineRef.set(engine)

        engine.start()
        assertTrue(waitUntil { pool.activeLeaseCount == 0 })
        assertTrue(executors.single().isShutdown)
        assertEquals(1, events.size)
        assertTrue(events.single() is RealPingEvent.Result)
    }

    private fun waitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(5)
        }
        return condition()
    }
}
