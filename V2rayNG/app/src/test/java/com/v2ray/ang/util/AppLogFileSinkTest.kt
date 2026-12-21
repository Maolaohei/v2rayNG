package com.v2ray.ang.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Path

class AppLogFileSinkTest {
    @Test
    fun rollsAtByteCapAndDropsOldestArchives(@TempDir tempDir: Path) {
        val dir = tempDir.resolve("diag").toFile()
        val sink = AppLogFileSink(dir, maxFileBytes = 16, maxFiles = 3)
        val records = (1..10).map { "line-%02d".format(it) } // 8 UTF-8 bytes each

        assertTrue(records.all(sink::appendLine))

        val active = File(dir, "diagnostics.log")
        val firstArchive = File(dir, "diagnostics.1.log")
        val secondArchive = File(dir, "diagnostics.2.log")
        assertEquals(listOf("line-09", "line-10"), active.readLines())
        assertEquals(listOf("line-07", "line-08"), firstArchive.readLines())
        assertEquals(listOf("line-05", "line-06"), secondArchive.readLines())
        assertFalse(File(dir, "diagnostics.3.log").exists())
        assertEquals(16L, active.length())
        assertEquals(48L, sink.totalBytes())
        assertTrue(sink.totalBytes() <= 16L * 3L)
    }

    @Test
    fun singleFileModeDeletesAnExhaustedActiveFileOnRollover(@TempDir tempDir: Path) {
        val dir = tempDir.resolve("single").toFile()
        val sink = AppLogFileSink(dir, maxFileBytes = 10, maxFiles = 1)

        assertTrue(sink.appendLine("123456789"))
        assertTrue(sink.appendLine("abcdefghi"))

        val active = File(dir, "diagnostics.log")
        assertEquals(listOf("abcdefghi"), active.readLines())
        assertTrue(active.length() <= 10L)
        assertEquals(active.length(), sink.totalBytes())
        assertFalse(File(dir, "diagnostics.1.log").exists())
    }

    @Test
    fun oversizedRecordsAreTruncatedOnUtf8Boundaries(@TempDir tempDir: Path) {
        val asciiDir = tempDir.resolve("ascii").toFile()
        val asciiSink = AppLogFileSink(asciiDir, maxFileBytes = 8, maxFiles = 2)
        assertTrue(asciiSink.appendLine("abcdefghijklmnop"))
        val asciiBytes = File(asciiDir, "diagnostics.log").readBytes()
        assertEquals(8, asciiBytes.size)
        assertEquals("abcdefg\n", String(asciiBytes, StandardCharsets.UTF_8))

        val utf8Dir = tempDir.resolve("utf8").toFile()
        val utf8Sink = AppLogFileSink(utf8Dir, maxFileBytes = 8, maxFiles = 2)
        assertTrue(utf8Sink.appendLine("一二三四"))
        val utf8Bytes = File(utf8Dir, "diagnostics.log").readBytes()
        assertTrue(utf8Bytes.size <= 8)
        assertEquals("一二\n", String(utf8Bytes, StandardCharsets.UTF_8))
    }

    @Test
    fun reopenPrunesStaleArchivesAndOversizedFilesWithoutTouchingOtherFiles(@TempDir tempDir: Path) {
        val dir = tempDir.resolve("existing").toFile()
        assertTrue(dir.mkdirs())
        File(dir, "diagnostics.log").writeBytes(ByteArray(20) { 'x'.code.toByte() })
        File(dir, "diagnostics.1.log").writeText("old\n")
        File(dir, "diagnostics.2.log").writeText("stale\n")
        File(dir, "diagnostics.9.log").writeText("stale\n")
        val unrelated = File(dir, "unrelated.txt").apply { writeText("keep") }

        val sink = AppLogFileSink(dir, maxFileBytes = 8, maxFiles = 2)
        assertTrue(sink.appendLine("ok"))

        assertEquals(listOf("ok"), File(dir, "diagnostics.log").readLines())
        assertEquals("old\n", File(dir, "diagnostics.1.log").readText())
        assertFalse(File(dir, "diagnostics.2.log").exists())
        assertFalse(File(dir, "diagnostics.9.log").exists())
        assertEquals("keep", unrelated.readText())
        assertTrue(sink.totalBytes() <= 16L)
    }

    @Test
    fun filesystemFailuresAreSilentAndReportedAsFalse(@TempDir tempDir: Path) {
        val notADirectory = File(tempDir.toFile(), "plain-file").apply { writeText("x") }
        val sink = AppLogFileSink(notADirectory, maxFileBytes = 64, maxFiles = 2)

        assertFalse(sink.appendLine("will not be written"))
        assertEquals("x", notADirectory.readText())
    }

    @Test
    fun invalidLimitsAndUnsafeNamesAreRejected(@TempDir tempDir: Path) {
        val dir = tempDir.toFile()
        assertThrows(IllegalArgumentException::class.java) { AppLogFileSink(dir, maxFileBytes = 1) }
        assertThrows(IllegalArgumentException::class.java) { AppLogFileSink(dir, maxFiles = 0) }
        assertThrows(IllegalArgumentException::class.java) { AppLogFileSink(dir, baseName = "../escape.log") }
        assertThrows(IllegalArgumentException::class.java) { AppLogFileSink(dir, baseName = ".log") }
    }
}
