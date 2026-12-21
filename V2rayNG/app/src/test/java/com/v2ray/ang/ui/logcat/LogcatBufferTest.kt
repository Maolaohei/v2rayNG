package com.v2ray.ang.ui.logcat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LogcatBufferTest {
    @Test
    fun lineBudgetEvictsOldestAndKeepsNewestFirstOrder() {
        val buffer = LogcatRingBuffer(maxLines = 3, maxChars = 100)

        listOf("one", "two", "three", "four").forEach(buffer::append)

        assertEquals(listOf("four", "three", "two"), buffer.snapshotNewestFirst())
        assertEquals(3, buffer.size)
        assertEquals(listOf("four", "three", "two").sumOf { it.length + 1 }, buffer.charCount)
    }

    @Test
    fun characterBudgetEvictsAsManyOldLinesAsNeeded() {
        val buffer = LogcatRingBuffer(maxLines = 10, maxChars = 12)

        buffer.append("aaaa") // 5 characters including newline
        buffer.append("bbbb") // 10 total
        buffer.append("ccc") // evicts "aaaa", leaving 9

        assertEquals(listOf("ccc", "bbbb"), buffer.snapshotNewestFirst())
        assertEquals(9, buffer.charCount)

        buffer.append("dddddddd") // 9 including newline; only it fits

        assertEquals(listOf("dddddddd"), buffer.snapshotNewestFirst())
        assertEquals(9, buffer.charCount)
    }

    @Test
    fun oversizedLineIsTruncatedWithinStrictCharacterBudget() {
        val buffer = LogcatRingBuffer(maxLines = 4, maxChars = 10)

        buffer.append("abcdefghijklmnopqrstuvwxyz")

        val snapshot = buffer.snapshotNewestFirst()
        assertEquals(listOf("abcdefgh…"), snapshot)
        assertEquals(10, buffer.charCount)
        assertTrue(snapshot.joinToString("\n").length <= 10)
    }

    @Test
    fun minimumCharacterBudgetStillMakesProgress() {
        val buffer = LogcatRingBuffer(maxLines = 2, maxChars = 2)

        buffer.append("old")
        buffer.append("longer line")

        assertEquals(listOf("…"), buffer.snapshotNewestFirst())
        assertEquals(2, buffer.charCount)
    }

    @Test
    fun blankAndRepeatedLinesRemainValidEntries() {
        val buffer = LogcatRingBuffer(maxLines = 5, maxChars = 100)

        buffer.append("")
        buffer.append("same")
        buffer.append("same")

        assertEquals(listOf("same", "same", ""), buffer.snapshotNewestFirst())
        assertEquals(3, buffer.size)
        assertEquals(1 + 5 + 5, buffer.charCount)
    }

    @Test
    fun clearReleasesAllEntriesAndAccounting() {
        val buffer = LogcatRingBuffer(maxLines = 3, maxChars = 50)
        buffer.append("alpha")
        buffer.append("beta")

        buffer.clear()

        assertTrue(buffer.snapshotNewestFirst().isEmpty())
        assertEquals(0, buffer.size)
        assertEquals(0, buffer.charCount)

        buffer.append("fresh")
        assertEquals(listOf("fresh"), buffer.snapshotNewestFirst())
    }

    @Test
    fun invalidBudgetsAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { LogcatRingBuffer(0, 10) }
        assertThrows(IllegalArgumentException::class.java) { LogcatRingBuffer(10, 1) }
    }

    @Test
    fun filterPreservesNewestFirstOrderAndExactMatching() {
        val lines = listOf("Newest alert", "older alert", "New other", "NEWEST alert")

        assertEquals(listOf("Newest alert", "New other"), filterLogcatLines(lines, "New"))
        assertEquals(lines, filterLogcatLines(lines, ""))
        assertTrue(filterLogcatLines(lines, "missing").isEmpty())
    }
}
