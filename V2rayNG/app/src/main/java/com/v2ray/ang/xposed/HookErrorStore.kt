package com.v2ray.ang.xposed

import android.util.Log
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.xposed.ipc.LogEntry
import java.util.ArrayDeque

object HookErrorStore {
    private const val MAX_ENTRIES = 100
    private const val MAX_STACK_CHARS = 4_096
    private const val REPEAT_WINDOW_NANOS = 5_000_000_000L

    private val lock = Any()
    private val entries = ArrayDeque<LogEntry>()
    private var lastKey = ""
    private var lastLoggedAt = 0L
    private var suppressedRepeats = 0

    fun i(source: String, message: String, throwable: Throwable? = null) {
        log(LogEntry.LEVEL_INFO, source, message, throwable, store = true)
    }

    fun w(source: String, message: String, throwable: Throwable? = null) {
        log(LogEntry.LEVEL_WARN, source, message, throwable, store = true)
    }

    fun e(source: String, message: String, throwable: Throwable? = null) {
        log(LogEntry.LEVEL_ERROR, source, message, throwable, store = true)
    }

    fun d(source: String, message: String, throwable: Throwable? = null) {
        log(LogEntry.LEVEL_DEBUG, source, message, throwable, store = false)
    }

    private fun log(level: Int, source: String, message: String, throwable: Throwable?, store: Boolean) {
        // A failing hook can run on every binder call. Keep the first occurrence
        // (with its stack), but do not spend CPU, logcat bandwidth or the ring
        // buffer on identical failures in a tight loop. A different message or
        // source is recorded immediately.
        val key = "${level}|$source|$message|${throwable?.javaClass?.name.orEmpty()}"
        synchronized(lock) {
            val now = System.nanoTime()
            if (key == lastKey && lastLoggedAt != 0L && now - lastLoggedAt < REPEAT_WINDOW_NANOS) {
                suppressedRepeats++
                return
            }
            lastKey = key
            lastLoggedAt = now
            suppressedRepeats = 0
        }
        if (BuildConfig.DEBUG) {
            when (level) {
                LogEntry.LEVEL_DEBUG -> {
                    if (throwable != null) {
                        Log.d(XposedInit.TAG, "[$source] $message", throwable)
                    } else {
                        Log.d(XposedInit.TAG, "[$source] $message")
                    }
                }
                LogEntry.LEVEL_INFO -> {
                    if (throwable != null) {
                        Log.i(XposedInit.TAG, "[$source] $message", throwable)
                    } else {
                        Log.i(XposedInit.TAG, "[$source] $message")
                    }
                }
                LogEntry.LEVEL_WARN -> {
                    if (throwable != null) {
                        Log.w(XposedInit.TAG, "[$source] $message", throwable)
                    } else {
                        Log.w(XposedInit.TAG, "[$source] $message")
                    }
                }
                LogEntry.LEVEL_ERROR -> {
                    if (throwable != null) {
                        Log.e(XposedInit.TAG, "[$source] $message", throwable)
                    } else {
                        Log.e(XposedInit.TAG, "[$source] $message")
                    }
                }
            }
        }
        if (!store || level == LogEntry.LEVEL_DEBUG) return
        val stackTrace = throwable?.let { Log.getStackTraceString(it).take(MAX_STACK_CHARS) }
        val entry = LogEntry(level, System.currentTimeMillis(), source, message, stackTrace)
        synchronized(lock) {
            entries.addLast(entry)
            while (entries.size > MAX_ENTRIES) {
                entries.removeFirst()
            }
        }
    }

    fun snapshot(): List<LogEntry> {
        synchronized(lock) {
            return entries.toList()
        }
    }

    fun hasWarnings(): Boolean {
        synchronized(lock) {
            return entries.any { it.level >= LogEntry.LEVEL_WARN }
        }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
            lastKey = ""
            lastLoggedAt = 0L
            suppressedRepeats = 0
        }
    }
}
