package com.v2ray.ang.ui.userasset

import android.util.Log
import com.v2ray.ang.dto.entities.AssetUrlCache
import com.v2ray.ang.dto.entities.AssetUrlItem
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class UserAssetDownloadConcurrencyTest {

    private var previousLogPriority = Log.WARN

    @BeforeEach
    fun silenceLogsWithoutTouchingStorage() {
        val field = LogUtil::class.java.getDeclaredField("cachedMinPriority")
        field.isAccessible = true
        previousLogPriority = field.getInt(LogUtil)
        // 7 (Log.ASSERT) is above ERROR, so LogUtil returns before touching Android Log or MMKV.
        field.setInt(LogUtil, Log.ASSERT)
    }

    @AfterEach
    fun restoreLogs() {
        val field = LogUtil::class.java.getDeclaredField("cachedMinPriority")
        field.isAccessible = true
        field.setInt(LogUtil, previousLogPriority)
    }

    private fun assets(count: Int): List<AssetUrlCache> = (1..count).map { index ->
        AssetUrlCache(
            "guid-$index",
            AssetUrlItem("asset$index.dat", "https://example.invalid/asset$index.dat")
        )
    }

    @Test
    fun emptyAssetBatchReturnsZeroCountsWithoutInvokingDownload() = runBlocking {
        val result = runAssetDownloadBatch(emptyList(), 3) { true }

        assertEquals(0, result.successCount)
        assertEquals(0, result.failureCount)
        assertTrue(result.failedAssets.isEmpty())
    }

    @Test
    fun batchLimitsConcurrencyKeepsOrderAndIsolatesFailures() = runBlocking {
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val result = runAssetDownloadBatch(assets(12), 3) { asset ->
            val current = active.incrementAndGet()
            maxActive.updateAndGet { maxOf(it, current) }
            try {
                delay(25)
                when (asset.assetUrl.remarks) {
                    "asset2.dat", "asset9.dat" -> throw IllegalStateException("network down")
                    "asset5.dat" -> false
                    else -> true
                }
            } finally {
                active.decrementAndGet()
            }
        }

        assertEquals(9, result.successCount)
        assertEquals(3, result.failureCount)
        assertEquals(listOf("asset2.dat", "asset5.dat", "asset9.dat"), result.failedAssets)
        assertEquals(3, maxActive.get())
        assertEquals(0, active.get())
    }

    @Test
    fun batchRethrowsCancellationAndReleasesInFlightWork() {
        val started = AtomicInteger(0)
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        assertThrows(CancellationException::class.java) {
            runBlocking {
                withTimeout(100) {
                    runAssetDownloadBatch(assets(10), 2) {
                        started.incrementAndGet()
                        val current = active.incrementAndGet()
                        maxActive.updateAndGet { maxOf(it, current) }
                        try {
                            delay(10_000)
                            true
                        } finally {
                            active.decrementAndGet()
                        }
                    }
                }
            }
        }
        assertTrue(started.get() >= 1)
        assertTrue(maxActive.get() <= 2)
        assertEquals(0, active.get())
    }

    @Test
    fun blockingSingleFlightSharesOneExecutionAndReleasesSlot() {
        val flight = BlockingSingleFlight<String, String>()
        val calls = AtomicInteger(0)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val leader = pool.submit(Callable {
                flight.execute("dir") {
                    calls.incrementAndGet()
                    entered.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    "shared"
                }
            })
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val followers = (1..3).map {
                pool.submit(Callable {
                    flight.execute("dir") {
                        calls.incrementAndGet()
                        "unexpected"
                    }
                })
            }
            Thread.sleep(200)
            release.countDown()

            assertEquals("shared", leader.get(5, TimeUnit.SECONDS))
            followers.forEach { assertEquals("shared", it.get(5, TimeUnit.SECONDS)) }
            assertEquals(1, calls.get())

            // Slot released: the next call starts a fresh execution.
            assertEquals("next", flight.execute("dir") { calls.incrementAndGet(); "next" })
            assertEquals(2, calls.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun blockingSingleFlightPropagatesFailureAndReleasesSlot() {
        val flight = BlockingSingleFlight<String, String>()
        val calls = AtomicInteger(0)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val leader = pool.submit(Callable {
                flight.execute("dir") {
                    calls.incrementAndGet()
                    entered.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    throw IllegalStateException("boom")
                }
            })
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val follower = pool.submit(Callable {
                flight.execute("dir") {
                    calls.incrementAndGet()
                    "unexpected"
                }
            })
            Thread.sleep(200)
            release.countDown()

            val leaderError = assertThrows(ExecutionException::class.java) {
                leader.get(5, TimeUnit.SECONDS)
            }
            val followerError = assertThrows(ExecutionException::class.java) {
                follower.get(5, TimeUnit.SECONDS)
            }
            assertEquals("boom", leaderError.cause?.message)
            assertTrue(followerError.cause is IllegalStateException)
            assertEquals("boom", followerError.cause?.cause?.message)
            assertEquals(1, calls.get())

            assertEquals("recovered", flight.execute("dir") { calls.incrementAndGet(); "recovered" })
            assertEquals(2, calls.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun blockingSingleFlightDifferentKeysExecuteIndependently() {
        val flight = BlockingSingleFlight<String, Int>()
        val release = CountDownLatch(1)
        val entered = CountDownLatch(2)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val first = pool.submit(Callable {
                flight.execute("a") {
                    entered.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    1
                }
            })
            val second = pool.submit(Callable {
                flight.execute("b") {
                    entered.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    2
                }
            })
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            release.countDown()

            assertEquals(1, first.get(5, TimeUnit.SECONDS))
            assertEquals(2, second.get(5, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun interruptedWaiterDoesNotCancelLeaderOrLeakSlot() {
        val flight = BlockingSingleFlight<String, String>()
        val calls = AtomicInteger(0)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val leader = pool.submit(Callable {
                flight.execute("dir") {
                    calls.incrementAndGet()
                    entered.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    "leader-result"
                }
            })
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val waiter = pool.submit(Callable {
                flight.execute("dir") { "unexpected" }
            })
            Thread.sleep(200)
            waiter.cancel(true)
            assertThrows(CancellationException::class.java) {
                waiter.get(2, TimeUnit.SECONDS)
            }

            release.countDown()
            assertEquals("leader-result", leader.get(5, TimeUnit.SECONDS))
            assertEquals(1, calls.get())
            // Waiter interruption must not poison the slot for subsequent callers.
            assertEquals("after", flight.execute("dir") { calls.incrementAndGet(); "after" })
            assertEquals(2, calls.get())
        } finally {
            pool.shutdownNow()
        }
    }
}
