package com.v2ray.ang.util

import android.util.Log
import com.v2ray.ang.AppConfig
import com.v2ray.ang.handler.MmkvManager
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

object LogUtil {

    private const val DEFAULT_LEVEL = "warning"
    private const val CACHE_UNSET = Int.MIN_VALUE
    private const val DIAGNOSTIC_FILE_BYTES = 256L * 1024L
    private const val DIAGNOSTIC_FILE_COUNT = 2
    private const val DIAGNOSTIC_QUEUE_CAPACITY = 256

    @Volatile
    private var cachedMinPriority: Int = CACHE_UNSET

    @Volatile
    private var diagnosticCaptureEnabled: Boolean = true

    @Volatile
    private var diagnostics: AppLogDiagnostics? = createInMemoryDiagnostics()

    private fun parsePriority(level: String?): Int {
        return when ((level ?: DEFAULT_LEVEL).lowercase(Locale.US)) {
            "verbose" -> Log.VERBOSE
            "debug" -> Log.DEBUG
            "info" -> Log.INFO
            "warn", "warning" -> Log.WARN
            "error" -> Log.ERROR
            "none", "off" -> Int.MAX_VALUE
            else -> Log.WARN
        }
    }

    @Suppress("unused")
    fun refreshLogLevel() {
        cachedMinPriority = parsePriority(MmkvManager.decodeSettingsString(AppConfig.PREF_LOGLEVEL, DEFAULT_LEVEL))
    }

    private fun minPriority(): Int {
        val cached = cachedMinPriority
        if (cached != CACHE_UNSET) {
            return cached
        }

        return synchronized(this) {
            val current = cachedMinPriority
            if (current != CACHE_UNSET) {
                current
            } else {
                parsePriority(MmkvManager.decodeSettingsString(AppConfig.PREF_LOGLEVEL, DEFAULT_LEVEL)).also {
                    cachedMinPriority = it
                }
            }
        }
    }

    private fun isEnabled(priority: Int): Boolean {
        return priority >= minPriority()
    }

    private fun log(priority: Int, tag: String, message: String, throwable: Throwable? = null) {
        if (!isEnabled(priority)) return

        when {
            throwable == null -> Log.println(priority, tag, message)
            priority >= Log.ERROR -> Log.e(tag, message, throwable)
            priority == Log.WARN -> Log.w(tag, message, throwable)
            priority == Log.INFO -> Log.i(tag, message, throwable)
            priority == Log.DEBUG -> Log.d(tag, message, throwable)
            else -> Log.v(tag, message, throwable)
        }
        // Android Log remains the source of truth. The optional app-owned copy
        // is best effort and never allowed to interrupt the caller.
        runCatching { diagnostics?.record(priority, tag, message, throwable) }
    }

    /**
     * Enables/disables the sanitized, bounded in-memory diagnostic ring. The
     * ring is on by default (256 records / 64 KiB); disabling it or [closeDiagnostics]
     * also stops any file writer owned by this process.
     */
    fun setDiagnosticCaptureEnabled(enabled: Boolean) {
        diagnosticCaptureEnabled = enabled
        val old = diagnostics
        diagnostics = if (enabled) createInMemoryDiagnostics() else null
        if (!enabled || old?.ownsFileWriter == true) old?.close()
    }

    /**
     * Opt-in rolling file diagnostics. Pass a private app directory, for example
     * `File(filesDir, "diagnostics")`; no directory is opened until this is called.
     * At most [maxFiles] files of [maxFileBytes] each are retained. Enqueueing is
     * non-blocking on a bounded queue drained by one lazy daemon writer thread.
     * File failures are swallowed. Returns false only for invalid configuration.
     */
    fun enableDiagnosticFileLogging(
        directory: File,
        maxFileBytes: Long = DIAGNOSTIC_FILE_BYTES,
        maxFiles: Int = DIAGNOSTIC_FILE_COUNT,
        maxQueueCapacity: Int = DIAGNOSTIC_QUEUE_CAPACITY,
    ): Boolean {
        val engine = runCatching {
            AppLogDiagnostics(
                lineSink = AppLogFileSink(directory, maxFileBytes = maxFileBytes, maxFiles = maxFiles),
                fileQueueCapacity = maxQueueCapacity,
            )
        }.getOrNull() ?: return false
        diagnosticCaptureEnabled = true
        val old = diagnostics
        diagnostics = engine
        old?.close()
        return true
    }

    /** Restores the default bounded in-memory ring and stops file writing. */
    fun disableDiagnosticFileLogging() {
        val old = diagnostics
        diagnostics = if (diagnosticCaptureEnabled) createInMemoryDiagnostics() else null
        old?.close()
    }

    /** Newest-first snapshot of the sanitized in-memory ring. */
    fun snapshotDiagnostics(): List<String> = diagnostics?.snapshot().orEmpty()

    fun clearDiagnostics() {
        diagnostics?.clear()
    }

    /** Releases the optional diagnostic writer. Android Log output is unaffected. */
    fun closeDiagnostics() {
        diagnosticCaptureEnabled = false
        val old = diagnostics
        diagnostics = null
        old?.close()
    }

    private fun createInMemoryDiagnostics(): AppLogDiagnostics? {
        return runCatching { AppLogDiagnostics() }.getOrNull()
    }

    fun d(tag: String = AppConfig.TAG, message: String) = log(Log.DEBUG, tag, message)
    fun i(tag: String = AppConfig.TAG, message: String) = log(Log.INFO, tag, message)
    fun w(tag: String = AppConfig.TAG, message: String) = log(Log.WARN, tag, message)
    fun e(tag: String = AppConfig.TAG, message: String) = log(Log.ERROR, tag, message)

    fun d(tag: String = AppConfig.TAG, message: String, throwable: Throwable) = log(Log.DEBUG, tag, message, throwable)
    fun i(tag: String = AppConfig.TAG, message: String, throwable: Throwable) = log(Log.INFO, tag, message, throwable)
    fun w(tag: String = AppConfig.TAG, message: String, throwable: Throwable) = log(Log.WARN, tag, message, throwable)
    fun e(tag: String = AppConfig.TAG, message: String, throwable: Throwable) = log(Log.ERROR, tag, message, throwable)
}

// ---------------------------------------------------------------------------
// Pure JVM diagnostic helpers (kept in this file so LogUtil has no new deps).
// ---------------------------------------------------------------------------

/** Bounded newest-at-tail string ring. Not thread-safe; owners synchronize access. */
internal class AppLogRingBuffer(
    val maxEntries: Int,
    val maxChars: Int,
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
        require(maxChars >= 2) { "maxChars must be at least 2" }
    }

    private val entries = ArrayDeque<String>()

    var charCount: Int = 0
        private set

    val size: Int
        get() = entries.size

    fun append(rawLine: String): Boolean {
        val line = AppLogSanitizer.truncate(rawLine.replace('\n', ' '), maxChars - 1)
        val weight = line.length + 1
        while (entries.isNotEmpty() && (entries.size >= maxEntries || charCount + weight > maxChars)) {
            charCount -= entries.removeFirst().length + 1
        }
        entries.addLast(line)
        charCount += weight
        return true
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
}

/**
 * Redacts credentials before a message enters app-owned diagnostic storage.
 * System logcat output is intentionally not filtered here.
 */
internal object AppLogSanitizer {
    private val CONTROL = Regex("[\\r\\n\\t\\u0000-\\u001f\\u007f]+")
    private val PROXY_URI = Regex("(?i)\\b(vmess|vless|trojan|ss|ssr|hysteria2?|hy2|tuic|wireguard|wg)://[^\\s<>\"'`]+")
    private val HTTP_URL = Regex("(?i)\\bhttps?://[^\\s<>\"'`]+")
    private val RELATIVE_QUERY = Regex("(^|\\s)(/[^\\s?#\"'`]*)\\?[^\\s#\"'`]+")
    private val AUTHORIZATION_VALUE = Regex("(?i)\\b(bearer|basic)\\s+[A-Za-z0-9._~+/=-]+")
    private val JWT = Regex("\\beyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]*")
    private val LABELLED_SECRET = Regex(
        "(?i)\\b(token|access[_-]?token|refresh[_-]?token|id[_-]?token|pass(?:word)?|passwd|pwd|secret|" +
            "client[_-]?secret|api[_-]?key|apikey|authorization|auth|cookie|set-cookie|session(?:id)?|" +
            "credential|private[_-]?key|public[_-]?key|pre[_-]?shared[_-]?key|short[_-]?id|uuid|key)" +
            "\\b([\"']?\\s*[:=]\\s*)([\"']?)[^\\s,&;\"'<>]+"
    )
    private val UUID = Regex("(?i)\\b[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}\\b")

    fun truncate(input: String, maxLength: Int): String {
        if (maxLength <= 0) return ""
        if (input.length <= maxLength) return input
        if (maxLength == 1) return "…"
        return input.substring(0, maxLength - 1) + "…"
    }

    fun sanitize(input: String, maxLength: Int = APP_LOG_DEFAULT_RECORD_CHARS): String {
        if (input.isEmpty()) return ""
        var text = CONTROL.replace(input, " ")
        text = PROXY_URI.replace(text) { "${it.groupValues[1]}://<redacted>" }
        text = HTTP_URL.replace(text) { redactHttpUrl(it.value) }
        text = RELATIVE_QUERY.replace(text) { "${it.groupValues[1]}${it.groupValues[2]}?<redacted>" }
        text = AUTHORIZATION_VALUE.replace(text) { "${it.groupValues[1]} <redacted>" }
        text = JWT.replace(text, "<redacted>")
        text = LABELLED_SECRET.replace(text) {
            "${it.groupValues[1]}${it.groupValues[2]}${it.groupValues[3]}<redacted>"
        }
        text = UUID.replace(text, "<redacted-uuid>")
        return truncate(text, maxLength)
    }

    private fun redactHttpUrl(raw: String): String {
        val schemeEnd = raw.indexOf("://")
        if (schemeEnd < 0) return raw
        val prefix = raw.substring(0, schemeEnd + 3)
        var rest = raw.substring(schemeEnd + 3)
        val question = rest.indexOf('?')
        val hash = rest.indexOf('#')
        val slash = rest.indexOf('/')
        val authorityEnd = listOf(slash, question, hash).filter { it >= 0 }.minOrNull() ?: rest.length
        val at = rest.indexOf('@')
        if (at in 0 until authorityEnd) {
            rest = "<redacted>@" + rest.substring(at + 1)
        }
        val cut = rest.indexOfFirst { it == '?' || it == '#' }
        if (cut < 0) return prefix + rest
        val marker = if (rest[cut] == '?') "?<redacted>" else "#<redacted>"
        return prefix + rest.substring(0, cut) + marker
    }
}

internal data class AppLogRateDecision(
    val allowed: Boolean,
    val suppressedSinceLastAllow: Int = 0,
)

/**
 * Fixed-window per-key limiter with LRU-bounded key memory. Not thread-safe;
 * callers serialize access. Timestamps come from a monotonic nanosecond clock.
 */
internal class AppLogRateLimiter(
    private val maxKeys: Int,
    private val maxEventsPerWindow: Int,
    private val windowNanos: Long,
    private val clockNanos: () -> Long = System::nanoTime,
) {
    init {
        require(maxKeys > 0) { "maxKeys must be positive" }
        require(maxEventsPerWindow > 0) { "maxEventsPerWindow must be positive" }
        require(windowNanos > 0) { "windowNanos must be positive" }
    }

    private class Bucket(var windowStartNanos: Long, var allowed: Int = 0, var suppressed: Int = 0)

    private val buckets = LinkedHashMap<String, Bucket>(16, 0.75f, true)

    fun tryAcquire(key: String): AppLogRateDecision {
        val now = clockNanos()
        var bucket = buckets[key]
        if (bucket == null) {
            if (buckets.size >= maxKeys) {
                val iterator = buckets.entries.iterator()
                iterator.next()
                iterator.remove()
            }
            bucket = Bucket(now)
            buckets[key] = bucket
        } else if (now < bucket.windowStartNanos || now - bucket.windowStartNanos >= windowNanos) {
            bucket.windowStartNanos = now
            bucket.allowed = 0
        }
        if (bucket.allowed >= maxEventsPerWindow) {
            bucket.suppressed++
            return AppLogRateDecision(false)
        }
        bucket.allowed++
        val suppressed = bucket.suppressed
        bucket.suppressed = 0
        return AppLogRateDecision(true, suppressed)
    }
}

internal fun interface AppLogLineSink {
    /** Must be safe to call from the single writer thread; failures are ignored by the caller. */
    fun appendLine(line: String): Boolean
}

/**
 * Single-writer rolling UTF-8 line sink. Active file plus archives never total
 * more than maxFileBytes * maxFiles. Every public operation is exception-safe.
 */
internal class AppLogFileSink(
    private val directory: File,
    private val baseName: String = "diagnostics.log",
    private val maxFileBytes: Long = APP_LOG_DEFAULT_FILE_BYTES,
    private val maxFiles: Int = APP_LOG_DEFAULT_FILE_COUNT,
) : AppLogLineSink {
    init {
        require(maxFileBytes in 2..APP_LOG_MAX_FILE_BYTES) { "maxFileBytes out of range" }
        require(maxFiles > 0) { "maxFiles must be positive" }
        require(
            baseName.isNotBlank() &&
                File(baseName).name == baseName &&
                baseName != "." &&
                baseName != ".." &&
                baseName != ".log"
        ) { "baseName must be a plain file name" }
    }

    private val archiveStem = if (baseName.endsWith(".log")) baseName.dropLast(4) else baseName
    private val activeFile = File(directory, baseName)
    private val archivePattern = Regex("^${Regex.escape(archiveStem)}\\.(\\d+)\\.log$")
    private var initialized = false

    override fun appendLine(line: String): Boolean {
        return try {
            if (!ensureReady()) return false
            val record = boundedRecord(line)
            if (activeFile.exists() && !activeFile.isFile) return false
            if (activeFile.length() + record.size > maxFileBytes) {
                if (!rotateFiles()) return false
            }
            if (activeFile.length() + record.size > maxFileBytes) return false
            FileOutputStream(activeFile, true).use { it.write(record) }
            activeFile.length() <= maxFileBytes
        } catch (_: Throwable) {
            false
        }
    }

    internal fun totalBytes(): Long {
        var total = if (activeFile.isFile) activeFile.length() else 0L
        for (index in 1 until maxFiles) {
            val archive = archiveFile(index)
            if (archive.isFile) total += archive.length()
        }
        return total
    }

    private fun archiveFile(index: Int): File = File(directory, "$archiveStem.$index.log")

    private fun ensureReady(): Boolean {
        if (initialized) return directory.isDirectory && directory.canWrite()
        if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory) return false
        if (!directory.isDirectory) return false
        val children = directory.listFiles() ?: return false
        for (child in children) {
            if (!child.isFile) continue
            val match = archivePattern.matchEntire(child.name) ?: continue
            val index = match.groupValues[1].toIntOrNull()
            val stale = index == null || index < 1 || index >= maxFiles || child.length() > maxFileBytes
            if (stale) {
                runCatching { child.delete() }
                if (child.exists()) return false
            }
        }
        if (activeFile.exists() && (!activeFile.isFile || activeFile.length() > maxFileBytes)) {
            if (!activeFile.isFile) return false
            runCatching { activeFile.delete() }
            if (activeFile.exists()) return false
        }
        initialized = true
        return true
    }

    private fun rotateFiles(): Boolean {
        if (maxFiles > 1) {
            for (index in maxFiles - 1 downTo 2) {
                val destination = archiveFile(index)
                if (destination.exists() && !destination.delete()) return false
                val source = archiveFile(index - 1)
                if (source.exists()) {
                    if (!source.isFile || !source.renameTo(destination)) return false
                }
            }
            val firstArchive = archiveFile(1)
            if (firstArchive.exists() && !firstArchive.delete()) return false
            if (activeFile.exists()) {
                if (!activeFile.isFile || !activeFile.renameTo(firstArchive)) return false
            }
        } else if (activeFile.exists() && !activeFile.delete()) {
            return false
        }
        return true
    }

    /** Returns at most maxFileBytes including the trailing newline, on a UTF-8 boundary. */
    private fun boundedRecord(line: String): ByteArray {
        val contentLimit = (maxFileBytes - 1).toInt()
        val raw = line.toByteArray(StandardCharsets.UTF_8)
        val content = if (raw.size <= contentLimit) {
            raw
        } else {
            var cut = contentLimit
            while (cut > 0 && (raw[cut].toInt() and 0xC0) == 0x80) {
                cut--
            }
            raw.copyOf(cut)
        }
        val record = ByteArray(content.size + 1)
        content.copyInto(record)
        record[content.size] = '\n'.code.toByte()
        return record
    }
}

/**
 * Optional sanitized diagnostic capture: bounded ring + rate limiter + optional
 * bounded non-blocking queue to one file-writer thread. No thread is created
 * for memory-only use; caller threads never perform file I/O.
 */
internal class AppLogDiagnostics(
    maxEntries: Int = APP_LOG_DEFAULT_ENTRIES,
    maxChars: Int = APP_LOG_DEFAULT_CHARS,
    private val rateLimiter: AppLogRateLimiter? = AppLogRateLimiter(
        maxKeys = APP_LOG_DEFAULT_RATE_KEYS,
        maxEventsPerWindow = APP_LOG_DEFAULT_RATE_EVENTS,
        windowNanos = APP_LOG_DEFAULT_RATE_WINDOW_NANOS,
    ),
    private val lineSink: AppLogLineSink? = null,
    fileQueueCapacity: Int = APP_LOG_DEFAULT_QUEUE_CAPACITY,
    private val maxRecordChars: Int = APP_LOG_DEFAULT_RECORD_CHARS,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val nanoClock: () -> Long = System::nanoTime,
) {
    init {
        require(fileQueueCapacity > 0) { "fileQueueCapacity must be positive" }
        require(maxRecordChars > 0) { "maxRecordChars must be positive" }
    }

    private val ring = AppLogRingBuffer(maxEntries, maxChars)
    private val ringLock = Any()
    private val limiterLock = Any()
    private val lifecycleLock = Any()
    private val fileQueue = if (lineSink != null) ArrayBlockingQueue<String>(fileQueueCapacity) else null
    private val dropped = AtomicLong(0L)
    private val failures = AtomicLong(0L)
    private var worker: Thread? = null

    @Volatile
    private var open = true

    val isOpen: Boolean
        get() = open

    val ownsFileWriter: Boolean
        get() = lineSink != null

    val droppedFileRecords: Long
        get() = dropped.get()

    val sinkFailures: Long
        get() = failures.get()

    fun record(priority: Int, tag: String, message: String, throwable: Throwable? = null) {
        if (!open) return
        try {
            val limiter = rateLimiter
            if (limiter != null) {
                val key = "$priority:${tag.length}:${tag.hashCode()}:${message.length}:${message.hashCode()}"
                val decision = synchronized(limiterLock) { limiter.tryAcquire(key) }
                if (!decision.allowed) return
                if (decision.suppressedSinceLastAllow > 0) {
                    emit("${clockMs()} I/diagnostics: suppressed ${decision.suppressedSinceLastAllow} repeated records")
                }
            }
            emit(formatRecord(priority, tag, message, throwable))
        } catch (_: Throwable) {
            // Diagnostics must never affect the primary logging path.
        }
    }

    fun snapshot(): List<String> = synchronized(ringLock) { ring.snapshotNewestFirst() }

    fun clear() {
        synchronized(ringLock) { ring.clear() }
    }

    /** Signals the writer to stop without waiting, so callers stay responsive. */
    fun close() {
        val thread: Thread?
        synchronized(lifecycleLock) {
            if (!open) return
            open = false
            thread = worker
        }
        thread?.interrupt()
    }

    internal fun awaitWorker(timeoutMs: Long): Boolean {
        val thread = synchronized(lifecycleLock) { worker } ?: return true
        if (thread === Thread.currentThread()) return !thread.isAlive
        return try {
            thread.join(timeoutMs)
            !thread.isAlive
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun formatRecord(priority: Int, tag: String, message: String, throwable: Throwable?): String {
        val level = when (priority) {
            2 -> "V"
            3 -> "D"
            4 -> "I"
            5 -> "W"
            6 -> "E"
            7 -> "A"
            else -> "L"
        }
        val safeTag = AppLogSanitizer.sanitize(tag, 96)
        val safeMessage = AppLogSanitizer.sanitize(message, maxRecordChars)
        var line = "${clockMs()} $level/$safeTag: $safeMessage"
        if (throwable != null) {
            val cause = buildString {
                append(throwable.javaClass.simpleName)
                throwable.message?.takeIf { it.isNotEmpty() }?.let {
                    append(": ")
                    append(AppLogSanitizer.sanitize(it, 256))
                }
            }
            line += " (${AppLogSanitizer.sanitize(cause, 320)})"
        }
        return AppLogSanitizer.truncate(line, maxRecordChars)
    }

    private fun emit(line: String) {
        if (!open) return
        synchronized(ringLock) { ring.append(line) }
        val queue = fileQueue ?: return
        ensureWorkerStarted()
        if (!queue.offer(line)) dropped.incrementAndGet()
    }

    private fun ensureWorkerStarted() {
        if (fileQueue == null || !open) return
        synchronized(lifecycleLock) {
            if (!open || worker != null) return
            val thread = Thread({ runWorker() }, "app-log-writer-${APP_LOG_WRITER_SEQUENCE.incrementAndGet()}")
            thread.isDaemon = true
            worker = thread
            thread.start()
        }
    }

    private fun runWorker() {
        val queue = fileQueue ?: return
        try {
            while (open) {
                val line = try {
                    queue.poll(APP_LOG_WORKER_POLL_MS, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    null
                } ?: continue
                val written = try {
                    lineSink?.appendLine(line) ?: true
                } catch (_: Throwable) {
                    false
                }
                if (!written) failures.incrementAndGet()
            }
        } finally {
            val leaving = Thread.currentThread()
            synchronized(lifecycleLock) {
                if (worker === leaving) worker = null
            }
        }
    }

    private companion object {
        const val APP_LOG_WORKER_POLL_MS = 250L
        val APP_LOG_WRITER_SEQUENCE = AtomicInteger(0)
    }
}

internal const val APP_LOG_DEFAULT_ENTRIES = 256
internal const val APP_LOG_DEFAULT_CHARS = 64 * 1024
internal const val APP_LOG_DEFAULT_RECORD_CHARS = 2_048
internal const val APP_LOG_DEFAULT_QUEUE_CAPACITY = 256
internal const val APP_LOG_DEFAULT_FILE_BYTES = 256L * 1024L
internal const val APP_LOG_DEFAULT_FILE_COUNT = 2
internal const val APP_LOG_MAX_FILE_BYTES = 64L * 1024L * 1024L
internal const val APP_LOG_DEFAULT_RATE_KEYS = 128
internal const val APP_LOG_DEFAULT_RATE_EVENTS = 6
internal const val APP_LOG_DEFAULT_RATE_WINDOW_NANOS = 5_000_000_000L
