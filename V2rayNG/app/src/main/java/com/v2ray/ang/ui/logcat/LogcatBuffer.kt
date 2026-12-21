package com.v2ray.ang.ui.logcat

import java.util.concurrent.TimeUnit

/**
 * Pure JVM, newest-at-the-tail logcat ring. Not thread-safe on its own; the
 * view model confines mutation and snapshots to its capture/state lock.
 *
 * Every entry is charged for its text plus one newline so joining a snapshot
 * with "\n" never exceeds [maxChars]. An oversized single line is truncated
 * instead of being retained beyond the budget.
 */
internal class LogcatRingBuffer(
    val maxLines: Int,
    val maxChars: Int,
) {
    init {
        require(maxLines > 0) { "maxLines must be positive" }
        require(maxChars >= 2) { "maxChars must be at least 2" }
    }

    private val entries = ArrayDeque<String>()

    var charCount: Int = 0
        private set

    val size: Int
        get() = entries.size

    fun append(rawLine: String) {
        val maxTextLength = maxChars - 1
        val line = if (rawLine.length > maxTextLength) {
            if (maxTextLength == 1) {
                TRUNCATION_MARKER
            } else {
                rawLine.substring(0, maxTextLength - 1) + TRUNCATION_MARKER
            }
        } else {
            rawLine
        }
        val weight = line.length + 1
        while (entries.isNotEmpty() && (entries.size >= maxLines || charCount + weight > maxChars)) {
            charCount -= entries.removeFirst().length + 1
        }
        entries.addLast(line)
        charCount += weight
    }

    fun snapshotNewestFirst(): List<String> {
        if (entries.isEmpty()) return emptyList()
        val result = ArrayList<String>(entries.size)
        for (index in entries.size - 1 downTo 0) {
            result.add(entries[index])
        }
        return result
    }

    fun clear() {
        entries.clear()
        charCount = 0
    }

    private companion object {
        const val TRUNCATION_MARKER = "…"
    }
}

internal fun filterLogcatLines(lines: List<String>, filter: String): List<String> {
    if (filter.isEmpty()) return lines
    val result = ArrayList<String>(minOf(lines.size, 64))
    for (line in lines) {
        if (line.contains(filter)) result.add(line)
    }
    return result
}

/**
 * Accumulates captured lines and only materializes a newest-first snapshot
 * after [batchLines] arrivals or [flushIntervalMs] since the previous flush.
 * [flush] must be called at EOF/cancellation boundaries to publish the tail.
 */
internal class LogcatUpdateBatcher(
    maxLines: Int,
    maxChars: Int,
    private val batchLines: Int,
    flushIntervalMs: Long,
    private val nanoClock: () -> Long = System::nanoTime,
) {
    init {
        require(batchLines > 0) { "batchLines must be positive" }
        require(flushIntervalMs > 0) { "flushIntervalMs must be positive" }
    }

    private val buffer = LogcatRingBuffer(maxLines, maxChars)
    private val flushIntervalNanos = TimeUnit.MILLISECONDS.toNanos(flushIntervalMs)
    private var lastFlushNanos = nanoClock()
    private var pendingLines = 0

    fun append(line: String): List<String>? {
        buffer.append(line)
        pendingLines++
        val now = nanoClock()
        if (pendingLines >= batchLines || now - lastFlushNanos >= flushIntervalNanos) {
            return emit(now)
        }
        return null
    }

    fun flush(): List<String>? = emit(nanoClock())

    private fun emit(now: Long): List<String>? {
        if (pendingLines == 0) return null
        val snapshot = buffer.snapshotNewestFirst()
        pendingLines = 0
        lastFlushNanos = now
        return snapshot
    }
}
