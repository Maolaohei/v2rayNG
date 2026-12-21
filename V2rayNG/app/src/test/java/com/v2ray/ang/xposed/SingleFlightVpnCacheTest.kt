package com.v2ray.ang.xposed

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class SingleFlightVpnCacheTest {
    @Test
    fun concurrentExpiredLookupsShareOneLoaderAndFreshHitsSkipLoader() {
        val now = AtomicLong(0L)
        val loaderCalls = AtomicInteger()
        val cache = SingleFlightExpiryCache<String, String>(ttlMs = 1_000L, clockMs = now::get)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(8)
        try {
            val futures = (1..8).map {
                pool.submit<String> {
                    start.await(5, TimeUnit.SECONDS)
                    cache.get("vpn") {
                        val call = loaderCalls.incrementAndGet()
                        if (call == 1) {
                            entered.countDown()
                            release.await(5, TimeUnit.SECONDS)
                        }
                        "value-$call"
                    }!!
                }
            }
            start.countDown()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            // Give followers time to queue behind the single in-flight key.
            Thread.sleep(50)
            release.countDown()
            val results = futures.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(List(8) { "value-1" }, results)
            assertEquals(1, loaderCalls.get())

            assertEquals("value-1", cache.get("vpn") { loaderCalls.incrementAndGet(); "unexpected" })
            assertEquals(1, loaderCalls.get())

            now.set(1_000L)
            assertEquals("value-2", cache.get("vpn") { "value-${loaderCalls.incrementAndGet()}" })
            assertEquals(2, loaderCalls.get())
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun slowRefreshForOneKeyDoesNotBlockAnotherKey() {
        val cache = SingleFlightExpiryCache<String, String>(ttlMs = 1_000L, clockMs = { 0L })
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val slow = pool.submit<String> {
                cache.get("slow") {
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    "slow-value"
                }!!
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val fast = pool.submit<String> {
                cache.get("fast") { "fast-value" }!!
            }
            assertEquals("fast-value", fast.get(2, TimeUnit.SECONDS))
            release.countDown()
            assertEquals("slow-value", slow.get(5, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun scanFailureKeepsOldSuccessWithoutCachingFailureAndEmptySuccessIsCacheable() {
        val now = AtomicLong(0L)
        val calls = AtomicInteger()
        val cache = SingleFlightExpiryCache<Int, Set<String>>(ttlMs = 1_000L, clockMs = now::get)
        val initial = setOf("com.example.vpn")
        assertEquals(initial, cache.get(10) { calls.incrementAndGet(); initial })
        assertEquals(1, calls.get())

        now.set(1_000L) // expired
        assertNull(cache.get(99) { calls.incrementAndGet(); null })
        assertEquals(2, calls.get())

        // Failure returns last good value, but does not refresh TTL or replace the stored value.
        assertEquals(initial, cache.get(10) { calls.incrementAndGet(); null })
        assertEquals(3, calls.get())
        assertEquals(
            emptySet<String>(),
            cache.get(10) { calls.incrementAndGet(); emptySet() },
        )
        assertEquals(4, calls.get())

        // An empty successful scan is a valid result and is served from cache.
        assertEquals(emptySet<String>(), cache.get(10) { calls.incrementAndGet(); setOf("unexpected") })
        assertEquals(4, calls.get())

        now.set(2_000L)
        assertEquals(
            setOf("com.example.other"),
            cache.get(10) { calls.incrementAndGet(); setOf("com.example.other") },
        )
        assertEquals(5, calls.get())
        // A fresh failed key never existed: null is returned and no failure is cached.
        assertNull(cache.get(404) { calls.incrementAndGet(); null })
        assertNull(cache.get(404) { calls.incrementAndGet(); null })
        assertEquals(7, calls.get())
    }

    @Test
    fun invalidateAllDiscardsInFlightOldGenerationAndRetries() {
        val calls = AtomicInteger()
        val cache = SingleFlightExpiryCache<String, String>(ttlMs = 60_000L, clockMs = { 0L })
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val first = pool.submit<String> {
                cache.get("key") {
                    val call = calls.incrementAndGet()
                    if (call == 1) {
                        entered.countDown()
                        release.await(5, TimeUnit.SECONDS)
                        "stale-generation"
                    } else {
                        "fresh-$call"
                    }
                }!!
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            cache.invalidateAll()
            release.countDown()
            assertEquals("fresh-2", first.get(5, TimeUnit.SECONDS))
            assertEquals(2, calls.get())
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun invalidateAllClearsFreshEntryAndClockRollbackInvalidates() {
        val now = AtomicLong(1_000L)
        val calls = AtomicInteger()
        val cache = SingleFlightExpiryCache<String, String>(ttlMs = 5_000L, clockMs = now::get)
        assertEquals("one", cache.get("k") { calls.incrementAndGet(); "one" })
        assertEquals("one", cache.get("k") { calls.incrementAndGet(); "two" })
        assertEquals(1, calls.get())
        cache.invalidateAll()
        assertEquals("two", cache.get("k") { calls.incrementAndGet(); "two" })
        assertEquals(2, calls.get())

        now.set(999L) // wall clock moved backwards: do not serve a future-stamped entry
        assertEquals("three", cache.get("k") { calls.incrementAndGet(); "three" })
        assertEquals(3, calls.get())
    }
}
