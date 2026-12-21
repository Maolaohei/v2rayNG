package com.v2ray.ang.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AppLogBufferTest {
    @Test
    fun lineCapacityEvictsOldestRecords() {
        val ring = AppLogRingBuffer(maxEntries = 3, maxChars = 200)

        listOf("oldest", "middle", "recent", "newest").forEach { assertTrue(ring.append(it)) }

        assertEquals(listOf("newest", "recent", "middle"), ring.snapshotNewestFirst())
        assertEquals(3, ring.size)
        assertEquals(7 + 7 + 7, ring.charCount) // each of the three retained records plus its newline
        assertFalse(ring.snapshotNewestFirst().any { it == "oldest" })
    }

    @Test
    fun characterCapacityEvictsMultipleOldRecordsAndAccountsNewlines() {
        val ring = AppLogRingBuffer(maxEntries = 10, maxChars = 12)

        ring.append("aaaa") // 5 with newline
        ring.append("bbbb") // total 10
        ring.append("ccc") // evicts "aaaa"; total 9
        assertEquals(listOf("ccc", "bbbb"), ring.snapshotNewestFirst())

        ring.append("12345678") // weight 9; leaves only itself

        assertEquals(listOf("12345678"), ring.snapshotNewestFirst())
        assertEquals(9, ring.charCount)
        assertTrue(ring.snapshotNewestFirst().joinToString("\n").length <= 12)
    }

    @Test
    fun oversizedEntryIsTruncatedAndNewlinesStaySingleLine() {
        val ring = AppLogRingBuffer(maxEntries = 2, maxChars = 10)

        ring.append("line one\nline two and more text")

        val snapshot = ring.snapshotNewestFirst()
        assertEquals(1, snapshot.size)
        assertEquals(9, snapshot.single().length)
        assertTrue(snapshot.single().endsWith("…"))
        assertFalse(snapshot.single().contains('\n'))
        assertEquals(10, ring.charCount)
    }

    @Test
    fun clearingResetsEntriesAndAccounting() {
        val ring = AppLogRingBuffer(maxEntries = 2, maxChars = 100)
        ring.append("one")
        ring.append("two")

        ring.clear()

        assertTrue(ring.snapshotNewestFirst().isEmpty())
        assertEquals(0, ring.size)
        assertEquals(0, ring.charCount)
    }

    @Test
    fun invalidCapacitiesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { AppLogRingBuffer(0, 100) }
        assertThrows(IllegalArgumentException::class.java) { AppLogRingBuffer(10, 1) }
    }
}
