package com.v2ray.ang.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AppLogDiagnosticsTest {
    @Test
    fun memoryRingIsBoundedSanitizedAndNewestFirst() {
        val engine = AppLogDiagnostics(
            maxEntries = 3,
            maxChars = 240,
            rateLimiter = null,
            clockMs = { 42L },
        )

        engine.record(5, "Diag", "first passwd=firstPass42")
        engine.record(6, "Diag", "second https://host.test/path?token=querySecret42")
        engine.record(4, "Diag", "third")
        engine.record(5, "Diag", "fourth\npassword=fourthPass42")

        val snapshot = engine.snapshot()
        assertEquals(3, snapshot.size)
        assertEquals("42 W/Diag: fourth password=<redacted>", snapshot.first())
        assertTrue(snapshot[1].startsWith("42 I/Diag: third"))
        assertEquals("42 E/Diag: second https://host.test/path?<redacted>", snapshot.last())
        assertTrue(snapshot.all { it.startsWith("42 ") })
        assertTrue(snapshot.sumOf { it.length + 1 } <= 240)
        assertFalse(snapshot.any { it.contains("querySecret42") || it.contains("fourthPass42") })
        assertFalse(snapshot.any { it.contains("firstPass42") }, "oldest record was evicted")
    }

    @Test
    fun throwableIsReducedToSanitizedTypeAndMessage() {
        val engine = AppLogDiagnostics(maxEntries = 4, maxChars = 600, rateLimiter = null, clockMs = { 7L })
        val failure = IllegalStateException("failed https://host.test/callback?token=throwSecret42")

        engine.record(6, "Diag", "request failed", failure)

        val line = engine.snapshot().single()
        assertTrue(line.contains("IllegalStateException"))
        assertTrue(line.contains("https://host.test/callback?<redacted>"))
        assertFalse(line.contains("throwSecret42"))
        assertFalse(line.contains("AppLogDiagnosticsTest"))
    }

    @Test
    fun repeatedRecordsAreRateLimitedAndSuppressionIsReportedLater() {
        var nowNanos = 0L
        var nowMs = 0L
        val limiter = AppLogRateLimiter(4, 2, 100, clockNanos = { nowNanos })
        val engine = AppLogDiagnostics(
            maxEntries = 20,
            maxChars = 4_000,
            rateLimiter = limiter,
            clockMs = { nowMs },
            nanoClock = { nowNanos },
        )

        repeat(4) { engine.record(5, "Tag", "same message") }
        assertEquals(2, engine.snapshot().size)
        assertEquals(listOf("0 W/Tag: same message", "0 W/Tag: same message"), engine.snapshot())

        nowMs = 100
        nowNanos = 100
        engine.record(5, "Tag", "same message")

        val snapshot = engine.snapshot()
        assertEquals("100 W/Tag: same message", snapshot.first())
        assertTrue(snapshot.any { it.contains("suppressed 2 repeated records") })
        assertEquals(3, snapshot.count { it.contains("W/Tag: same message") })
    }

    @Test
    fun callerNeverWaitsForSlowSinkAndRingIsUpdatedImmediately() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val sink = AppLogLineSink {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            true
        }
        val engine = AppLogDiagnostics(
            maxEntries = 10,
            maxChars = 1_000,
            rateLimiter = null,
            lineSink = sink,
            fileQueueCapacity = 8,
            clockMs = { 1_000L },
        )
        try {
            val start = System.nanoTime()
            engine.record(5, "Diag", "slow disk https://host.test/p?token=slowSecret42")
            val elapsedNanos = System.nanoTime() - start

            assertTrue(elapsedNanos < TimeUnit.MILLISECONDS.toNanos(1_000), "record blocked for $elapsedNanos ns")
            assertEquals(1, engine.snapshot().size)
            assertFalse(engine.snapshot().single().contains("slowSecret42"))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertEquals(0L, engine.droppedFileRecords)
        } finally {
            release.countDown()
            engine.close()
            assertTrue(engine.awaitWorker(2_000))
        }
    }

    @Test
    fun boundedQueueDropsNewRecordsWithoutBlockingOrTouchingRing() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val sink = AppLogLineSink {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            true
        }
        val engine = AppLogDiagnostics(
            maxEntries = 100,
            maxChars = 10_000,
            rateLimiter = null,
            lineSink = sink,
            fileQueueCapacity = 4,
            clockMs = { 5L },
        )
        try {
            engine.record(5, "Diag", "message-1")
            assertTrue(entered.await(2, TimeUnit.SECONDS), "writer never started")
            for (index in 2..20) {
                engine.record(5, "Diag", "message-$index")
            }

            assertEquals(15L, engine.droppedFileRecords)
            assertEquals(20, engine.snapshot().size)
            assertEquals("5 W/Diag: message-20", engine.snapshot().first())
        } finally {
            release.countDown()
            engine.close()
            assertTrue(engine.awaitWorker(2_000))
        }
    }

    @Test
    fun throwingSinkIsSilentAndWriterContinuesWithNextRecord() {
        val received = Collections.synchronizedList(mutableListOf<String>())
        val calls = AtomicInteger(0)
        val sink = AppLogLineSink { line ->
            if (calls.getAndIncrement() == 0) error("simulated disk failure")
            received.add(line)
            true
        }
        val engine = AppLogDiagnostics(
            maxEntries = 10,
            maxChars = 1_000,
            rateLimiter = null,
            lineSink = sink,
            clockMs = { 9L },
        )
        try {
        engine.record(5, "Diag", "first passwd=firstPass42")
            engine.record(6, "Diag", "second")

            assertTrue(awaitTrue { received.any { it.endsWith("second") } })
            assertEquals(1L, engine.sinkFailures)
            assertEquals(2, engine.snapshot().size)
        } finally {
            engine.close()
            assertTrue(engine.awaitWorker(2_000))
        }
    }

    @Test
    fun closeStopsWriterAndLaterRecordsAreIgnored() {
        val received = Collections.synchronizedList(mutableListOf<String>())
        val sink = AppLogLineSink { line ->
            received.add(line)
            true
        }
        val engine = AppLogDiagnostics(
            maxEntries = 10,
            maxChars = 1_000,
            rateLimiter = null,
            lineSink = sink,
            clockMs = { 3L },
        )
        engine.record(5, "Diag", "before close")
        assertTrue(awaitTrue { received.size == 1 })

        engine.close()

        assertTrue(engine.awaitWorker(2_000))
        assertFalse(engine.isOpen)
        engine.record(5, "Diag", "after close")
        assertEquals(1, engine.snapshot().size)
        assertEquals(1, received.size)
    }

    @Test
    fun memoryOnlyDiagnosticsDoNotStartAWorker() {
        val engine = AppLogDiagnostics(maxEntries = 4, maxChars = 400, rateLimiter = null)

        engine.record(5, "Diag", "memory only")

        assertEquals(1, engine.snapshot().size)
        assertFalse(engine.ownsFileWriter)
        assertTrue(engine.awaitWorker(0))
    }

    private fun awaitTrue(timeoutMs: Long = 2_000, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!condition()) {
            if (System.nanoTime() >= deadline) return false
            Thread.sleep(5)
        }
        return true
    }
}
