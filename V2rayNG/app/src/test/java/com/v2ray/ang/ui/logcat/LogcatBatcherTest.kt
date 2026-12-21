package com.v2ray.ang.ui.logcat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

class LogcatBatcherTest {
    @Test
    fun batchLineThresholdCoalescesArrivalsIntoOneSnapshot() {
        var now = 0L
        val batcher = LogcatUpdateBatcher(
            maxLines = 100,
            maxChars = 1_000,
            batchLines = 3,
            flushIntervalMs = 100,
            nanoClock = { TimeUnit.MILLISECONDS.toNanos(now) },
        )

        assertNull(batcher.append("a"))
        now = 10
        assertNull(batcher.append("b"))
        val batch = batcher.append("c")

        assertEquals(listOf("c", "b", "a"), batch)
        assertNull(batcher.flush(), "already emitted at the line threshold")
    }

    @Test
    fun elapsedTimeFlushesALowVolumeStream() {
        var now = 0L
        val batcher = LogcatUpdateBatcher(
            maxLines = 100,
            maxChars = 1_000,
            batchLines = 50,
            flushIntervalMs = 100,
            nanoClock = { TimeUnit.MILLISECONDS.toNanos(now) },
        )

        assertNull(batcher.append("first"))
        now = 99
        assertNull(batcher.append("second"))
        now = 100
        val timed = batcher.append("third")

        assertEquals(listOf("third", "second", "first"), timed)
        now = 150
        assertNull(batcher.append("fourth"))
        now = 200
        assertEquals(listOf("fourth", "third", "second", "first"), batcher.flush())
    }

    @Test
    fun finalFlushPublishesTailExactlyOnceAndEmptyInputStaysSilent() {
        val batcher = LogcatUpdateBatcher(10, 100, batchLines = 10, flushIntervalMs = 1_000, nanoClock = { 0L })
        assertNull(batcher.flush())

        assertNull(batcher.append("only line"))
        assertEquals(listOf("only line"), batcher.flush())
        assertNull(batcher.flush())
    }

    @Test
    fun everyEmittedSnapshotRespectsBudgetsDuringLongBurst() {
        val batcher = LogcatUpdateBatcher(
            maxLines = 4,
            maxChars = 32,
            batchLines = 2,
            flushIntervalMs = 10_000,
            nanoClock = { 0L },
        )
        val emitted = mutableListOf<List<String>>()

        for (index in 1..25) {
            batcher.append("line-$index")?.let(emitted::add)
        }
        batcher.flush()?.let(emitted::add)

        assertTrue(emitted.size > 2)
        assertTrue(emitted.all { snapshot ->
            snapshot.size <= 4 && snapshot.joinToString("\n").length <= 32
        })
        assertEquals(
            listOf("line-25", "line-24", "line-23", "line-22"),
            emitted.last(),
        )
    }

    @Test
    fun invalidBatchConfigurationIsRejected() {
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> {
            LogcatUpdateBatcher(10, 100, batchLines = 0, flushIntervalMs = 100)
        }
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> {
            LogcatUpdateBatcher(10, 100, batchLines = 1, flushIntervalMs = 0)
        }
    }
}
