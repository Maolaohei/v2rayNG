package com.v2ray.ang.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AppLogRateLimiterTest {
    @Test
    fun burstIsLimitedAndSuppressionIsReportedAfterWindowReset() {
        var now = 0L
        val limiter = AppLogRateLimiter(
            maxKeys = 8,
            maxEventsPerWindow = 2,
            windowNanos = 100,
            clockNanos = { now },
        )

        assertTrue(limiter.tryAcquire("same").allowed)
        assertTrue(limiter.tryAcquire("same").allowed)
        assertFalse(limiter.tryAcquire("same").allowed)
        now = 50
        assertFalse(limiter.tryAcquire("same").allowed)

        now = 100
        val afterWindow = limiter.tryAcquire("same")
        assertTrue(afterWindow.allowed)
        assertEquals(2, afterWindow.suppressedSinceLastAllow)
        assertTrue(limiter.tryAcquire("same").allowed)
        assertFalse(limiter.tryAcquire("same").allowed)
    }

    @Test
    fun differentKeysHaveIndependentBudgets() {
        val limiter = AppLogRateLimiter(4, 1, 100, clockNanos = { 0L })

        assertTrue(limiter.tryAcquire("a").allowed)
        assertTrue(limiter.tryAcquire("b").allowed)
        assertFalse(limiter.tryAcquire("a").allowed)
        assertFalse(limiter.tryAcquire("b").allowed)
    }

    @Test
    fun leastRecentlyUsedKeyIsEvictedToBoundMemory() {
        val limiter = AppLogRateLimiter(2, 1, 1_000, clockNanos = { 0L })
        assertTrue(limiter.tryAcquire("a").allowed)
        assertTrue(limiter.tryAcquire("b").allowed)
        assertFalse(limiter.tryAcquire("a").allowed) // refreshes "a" as most recent

        assertTrue(limiter.tryAcquire("c").allowed) // evicts "b"

        assertFalse(limiter.tryAcquire("a").allowed, "recent key keeps its exhausted bucket")
        assertTrue(limiter.tryAcquire("b").allowed, "evicted key starts with a fresh bucket")
        assertFalse(limiter.tryAcquire("a").allowed, "inserting b evicted the older c, not recently used a")
    }

    @Test
    fun backwardsClockJumpStartsANewWindow() {
        var now = 1_000L
        val limiter = AppLogRateLimiter(2, 1, 100, clockNanos = { now })
        assertTrue(limiter.tryAcquire("a").allowed)
        assertFalse(limiter.tryAcquire("a").allowed)

        now = 500
        assertTrue(limiter.tryAcquire("a").allowed)
    }
}
