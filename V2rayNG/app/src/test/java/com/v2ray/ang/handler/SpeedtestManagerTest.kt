package com.v2ray.ang.handler

import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SpeedtestManagerTest {

    @Test
    fun monotonicDurationIncludesDnsBudgetAndReturnsFlooredMilliseconds() {
        val clock = FakeClock(1_000_000_000L)
        val resolver = LambdaHostResolver { _, _, _ ->
            clock.advanceNanos(2_500_000L)
            InetAddress.getLoopbackAddress()
        }
        val socket = FakeSocket { _, _, _ -> clock.advanceNanos(6_400_000L) }
        val failures = CopyOnWriteArrayList<Throwable>()

        val elapsed = measureSocketConnectTime(
            host = "example.test",
            port = 443,
            timeoutMs = 1_000,
            cancellation = null,
            runtime = SocketProbeRuntime(clock, resolver, ProbeSocketFactory { socket }),
            onFailure = { failures += it },
        )

        assertEquals(8L, elapsed)
        assertEquals(TimeUnit.MILLISECONDS.toNanos(1_000), resolver.lastBudgetNanos)
        assertEquals(997, socket.connectTimeoutMs)
        assertEquals(443, socket.endpoint?.port)
        assertEquals(InetAddress.getLoopbackAddress(), socket.endpoint?.address)
        assertEquals(1, socket.closeCount.get())
        assertTrue(failures.isEmpty())
    }

    @Test
    fun durationRemainsValidWhenNanoTimeWrapsAround() {
        val clock = FakeClock(Long.MAX_VALUE - 3_000_000L)
        val resolver = LambdaHostResolver { _, _, _ -> InetAddress.getLoopbackAddress() }
        val socket = FakeSocket { _, _, _ -> clock.advanceNanos(5_000_000L) }
        val failures = CopyOnWriteArrayList<Throwable>()

        val elapsed = measureSocketConnectTime(
            host = "example.test",
            port = 443,
            timeoutMs = 1_000,
            cancellation = null,
            runtime = SocketProbeRuntime(clock, resolver, ProbeSocketFactory { socket }),
            onFailure = { failures += it },
        )

        assertTrue(clock.now < 0L, "fixture must exercise signed overflow")
        assertEquals(5L, elapsed)
        assertEquals(1, socket.closeCount.get())
        assertTrue(failures.isEmpty())
    }

    @Test
    fun dnsExhaustingTheSharedBudgetNeverCreatesASocket() {
        val clock = FakeClock()
        val resolver = LambdaHostResolver { _, budgetNanos, _ ->
            clock.advanceNanos(budgetNanos)
            InetAddress.getLoopbackAddress()
        }
        val created = AtomicInteger(0)
        val failures = CopyOnWriteArrayList<Throwable>()

        val elapsed = measureSocketConnectTime(
            host = "example.test",
            port = 80,
            timeoutMs = 1_000,
            cancellation = null,
            runtime = SocketProbeRuntime(
                clock,
                resolver,
                ProbeSocketFactory {
                    created.incrementAndGet()
                    throw AssertionError("no socket may be created after DNS exhausted the budget")
                },
            ),
            onFailure = { failures += it },
        )

        assertEquals(-1L, elapsed)
        assertEquals(1, resolver.calls)
        assertEquals(0, created.get())
        assertTrue(failures.isEmpty())
    }

    @Test
    fun dnsFailureReturnsMinusOneWithoutCreatingASocket() {
        val clock = FakeClock()
        val resolver = LambdaHostResolver { _, _, _ ->
            throw java.net.UnknownHostException("fixture.invalid")
        }
        val created = AtomicInteger(0)
        val failures = CopyOnWriteArrayList<Throwable>()

        val elapsed = measureSocketConnectTime(
            host = "fixture.invalid",
            port = 443,
            timeoutMs = 1_000,
            cancellation = null,
            runtime = SocketProbeRuntime(
                clock,
                resolver,
                ProbeSocketFactory {
                    created.incrementAndGet()
                    throw AssertionError("socket must not be created on DNS failure")
                },
            ),
            onFailure = { failures += it },
        )

        assertEquals(-1L, elapsed)
        assertEquals(0, created.get())
        assertInstanceOf(java.net.UnknownHostException::class.java, failures.single())
    }

    @Test
    fun connectTimeoutClosesSocketOnceAndReturnsMinusOne() {
        val clock = FakeClock()
        val resolver = LambdaHostResolver { _, _, _ -> InetAddress.getLoopbackAddress() }
        val socket = FakeSocket { _, _, _ ->
            clock.advanceNanos(TimeUnit.MILLISECONDS.toNanos(800))
            throw SocketTimeoutException("fixture timeout")
        }
        val failures = CopyOnWriteArrayList<Throwable>()

        val elapsed = measureSocketConnectTime(
            host = "example.test",
            port = 443,
            timeoutMs = 1_000,
            cancellation = null,
            runtime = SocketProbeRuntime(clock, resolver, ProbeSocketFactory { socket }),
            onFailure = { failures += it },
        )

        assertEquals(-1L, elapsed)
        assertEquals(1_000, socket.connectTimeoutMs)
        assertEquals(1, socket.closeCount.get())
        assertInstanceOf(SocketTimeoutException::class.java, failures.single())
    }

    @Test
    fun successfulConnectAfterTotalDeadlineIsRejectedAndSocketIsClosed() {
        val clock = FakeClock()
        val resolver = LambdaHostResolver { _, _, _ ->
            clock.advanceNanos(TimeUnit.MILLISECONDS.toNanos(200))
            InetAddress.getLoopbackAddress()
        }
        val socket = FakeSocket { _, _, _ ->
            clock.advanceNanos(TimeUnit.MILLISECONDS.toNanos(1_300))
        }
        val failures = CopyOnWriteArrayList<Throwable>()

        val elapsed = measureSocketConnectTime(
            host = "example.test",
            port = 443,
            timeoutMs = 1_000,
            cancellation = null,
            runtime = SocketProbeRuntime(clock, resolver, ProbeSocketFactory { socket }),
            onFailure = { failures += it },
        )

        assertEquals(-1L, elapsed)
        assertEquals(800, socket.connectTimeoutMs)
        assertEquals(1, socket.closeCount.get())
        assertTrue(failures.isEmpty())
    }

    @Test
    fun closeFailureDoesNotReplaceMeasuredResult() {
        val clock = FakeClock()
        val resolver = LambdaHostResolver { _, _, _ -> InetAddress.getLoopbackAddress() }
        val socket = FakeSocket(
            onConnect = { _, _, _ -> clock.advanceNanos(2_000_000L) },
            onClose = { throw IOException("fixture close failure") },
        )
        val failures = CopyOnWriteArrayList<Throwable>()

        val elapsed = measureSocketConnectTime(
            host = "example.test",
            port = 443,
            timeoutMs = 1_000,
            cancellation = null,
            runtime = SocketProbeRuntime(clock, resolver, ProbeSocketFactory { socket }),
            onFailure = { failures += it },
        )

        assertEquals(2L, elapsed)
        assertEquals(1, socket.closeCount.get())
        assertTrue(failures.isEmpty())
    }

    @Test
    fun cancellingWhileConnectIsBlockedThrowsCancellationAndClosesSocketOnce() {
        val handle = RealPingProbeHandle()
        val clock = FakeClock()
        val resolver = LambdaHostResolver { _, _, _ -> InetAddress.getLoopbackAddress() }
        val socketRef = AtomicReference<FakeSocket>()
        val failures = CopyOnWriteArrayList<Throwable>()
        val socket = FakeSocket { fake, _, _ ->
            assertTrue(fake.closedLatch.await(5, TimeUnit.SECONDS))
            throw IOException("Socket closed")
        }
        socketRef.set(socket)
        val outcome = AtomicReference<Any?>()
        val done = CountDownLatch(1)
        val worker = Thread({
            try {
                outcome.set(
                    measureSocketConnectTime(
                        host = "example.test",
                        port = 443,
                        timeoutMs = 1_000,
                        cancellation = handle,
                        runtime = SocketProbeRuntime(clock, resolver, ProbeSocketFactory { socket }),
                        onFailure = { failures += it },
                    )
                )
            } catch (t: Throwable) {
                outcome.set(t)
            } finally {
                done.countDown()
            }
        }, "speedtest-cancel-connect").apply {
            isDaemon = true
            start()
        }

        try {
            assertTrue(socket.entered.await(5, TimeUnit.SECONDS))
            handle.cancel()
            handle.cancel()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            worker.join(5_000)

            assertInstanceOf(CancellationException::class.java, outcome.get())
            assertEquals(1, socket.closeCount.get())
            assertTrue(failures.isEmpty(), "cancellation must not be logged or returned as an ordinary failure")
            assertTrue(worker.isAlive.not())
        } finally {
            handle.cancel()
            if (worker.isAlive) worker.interrupt()
        }
    }

    @Test
    fun cancellingDuringDnsCancelsRegisteredLookupWithoutCreatingSocket() {
        val handle = RealPingProbeHandle()
        val clock = FakeClock()
        val lookupEntered = CountDownLatch(1)
        val lookupCloseCount = AtomicInteger(0)
        val created = AtomicInteger(0)
        val failures = CopyOnWriteArrayList<Throwable>()
        val resolver = LambdaHostResolver { _, _, cancellation ->
            lookupEntered.countDown()
            val gate = CountDownLatch(1)
            val lookup = Closeable {
                lookupCloseCount.incrementAndGet()
                gate.countDown()
            }
            if (cancellation == null || !cancellation.register(lookup)) {
                throw CancellationException("cancelled before DNS registration")
            }
            try {
                gate.await(5, TimeUnit.SECONDS)
                cancellation.throwIfCancelled()
                throw AssertionError("cancelled DNS lookup returned an address")
            } finally {
                if (cancellation.unregister(lookup)) lookup.close()
            }
        }
        val outcome = AtomicReference<Any?>()
        val done = CountDownLatch(1)
        val worker = Thread({
            try {
                outcome.set(
                    measureSocketConnectTime(
                        host = "example.test",
                        port = 443,
                        timeoutMs = 1_000,
                        cancellation = handle,
                        runtime = SocketProbeRuntime(
                            clock,
                            resolver,
                            ProbeSocketFactory {
                                created.incrementAndGet()
                                throw AssertionError("socket must not be created while DNS is pending")
                            },
                        ),
                        onFailure = { failures += it },
                    )
                )
            } catch (t: Throwable) {
                outcome.set(t)
            } finally {
                done.countDown()
            }
        }, "speedtest-cancel-dns").apply {
            isDaemon = true
            start()
        }

        try {
            assertTrue(lookupEntered.await(5, TimeUnit.SECONDS))
            handle.cancel()
            handle.cancel()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            worker.join(5_000)

            assertInstanceOf(CancellationException::class.java, outcome.get())
            assertEquals(1, lookupCloseCount.get())
            assertEquals(0, created.get())
            assertTrue(failures.isEmpty())
            assertTrue(worker.isAlive.not())
        } finally {
            handle.cancel()
            if (worker.isAlive) worker.interrupt()
        }
    }

    @Test
    fun probeHandleClosesRegisteredResourcesExactlyOnceEvenIfRegisteredAfterCancellation() {
        val handle = RealPingProbeHandle()
        val closeCounts = List(3) { AtomicInteger(0) }
        val resources = closeCounts.map { counter -> Closeable { counter.incrementAndGet() } }

        assertTrue(handle.register(resources[0]))
        assertTrue(handle.register(resources[1]))
        handle.cancel()
        handle.cancel()

        assertTrue(handle.isCancelled)
        assertEquals(1, closeCounts[0].get())
        assertEquals(1, closeCounts[1].get())
        assertFalse(handle.unregister(resources[0]))
        assertFalse(handle.unregister(resources[1]))

        assertFalse(handle.register(resources[2]))
        handle.cancel()
        assertEquals(1, closeCounts[2].get())
    }

    private class FakeClock(var now: Long = 0L) : MonotonicNanoClock {
        override fun nanoTime(): Long = now

        fun advanceNanos(delta: Long) {
            now += delta
        }
    }

    private class LambdaHostResolver(
        private val action: (String, Long, RealPingProbeHandle?) -> InetAddress,
    ) : ProbeHostResolver {
        var calls = 0
        var lastBudgetNanos: Long? = null

        override fun resolve(
            host: String,
            timeoutNanos: Long,
            cancellation: RealPingProbeHandle?,
        ): InetAddress {
            calls++
            lastBudgetNanos = timeoutNanos
            return action(host, timeoutNanos, cancellation)
        }
    }

    private class FakeSocket(
        private val onClose: () -> Unit = {},
        private val onConnect: (FakeSocket, InetSocketAddress, Int) -> Unit = { _, _, _ -> },
    ) : ProbeSocket {
        val entered = CountDownLatch(1)
        val closedLatch = CountDownLatch(1)
        val closeCount = AtomicInteger(0)

        @Volatile
        var endpoint: InetSocketAddress? = null

        @Volatile
        var connectTimeoutMs: Int = -1

        override fun connect(endpoint: InetSocketAddress, timeoutMs: Int) {
            this.endpoint = endpoint
            this.connectTimeoutMs = timeoutMs
            entered.countDown()
            onConnect(this, endpoint, timeoutMs)
        }

        override fun close() {
            closeCount.incrementAndGet()
            closedLatch.countDown()
            onClose()
        }
    }
}
