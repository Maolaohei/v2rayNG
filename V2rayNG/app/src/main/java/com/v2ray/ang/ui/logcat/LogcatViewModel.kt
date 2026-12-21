package com.v2ray.ang.ui.logcat

import android.app.Application
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.ui.base.BaseViewModel
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class LogcatViewModel(application: Application) : BaseViewModel(application) {
    private val stateLock = Any()
    private var logsNewestFirst: List<String> = emptyList()
    private var currentFilter: String = ""
    private var generation: Long = 0L
    private var captureJob: Job? = null
    private var pendingClearJob: Job? = null
    private val logcatCommandMutex = Mutex()

    private val _filteredLogs = MutableStateFlow<List<String>>(emptyList())
    val filteredLogs: StateFlow<List<String>> = _filteredLogs.asStateFlow()
    val logEntries: StateFlow<List<LogcatEntry>> = filteredLogs
        .map(::createLogcatEntries)
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * Reads one bounded snapshot of logcat off the main thread. The previous
     * capture is cancelled (and its process destroyed) before a new one runs.
     * Snapshots are published in batches so a large buffer cannot flood the UI.
     */
    fun loadLogcat() {
        val oldCapture: Job?
        val clearBeforeCapture: Job?
        val captureGeneration: Long
        synchronized(stateLock) {
            generation++
            captureGeneration = generation
            oldCapture = captureJob
            captureJob = null
            clearBeforeCapture = pendingClearJob
            _isLoading.value = true
        }
        oldCapture?.cancel()

        val job = viewModelScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                // A clear issued immediately before this refresh must reach
                // logcat first, otherwise a new snapshot could be wiped.
                clearBeforeCapture?.join()
                if (!currentCoroutineContext().isActive) return@launch
                logcatCommandMutex.withLock {
                    captureSnapshot(captureGeneration)
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                val self = currentCoroutineContext()[Job]
                synchronized(stateLock) {
                    if (generation == captureGeneration) {
                        if (captureJob === self) captureJob = null
                        _isLoading.value = false
                    }
                }
            }
        }
        var shouldStart = false
        synchronized(stateLock) {
            if (generation == captureGeneration) {
                captureJob = job
                shouldStart = true
            }
        }
        if (shouldStart) job.start() else job.cancel()
    }

    fun copyLogcat() {
        val snapshot = synchronized(stateLock) { _filteredLogs.value }
        viewModelScope.launch {
            // Joining at most the bounded snapshot stays off the main thread.
            val all = withContext(Dispatchers.IO) { snapshot.joinToString("\n") }
            Utils.setClipboard(app, all)
            toast(R.string.toast_success)
        }
    }

    /**
     * Cancels any in-flight read, clears logcat on an IO dispatcher, and only
     * discards the displayed buffer if no newer refresh superseded this clear.
     */
    fun clearLogcat() {
        val captureToCancel: Job?
        val clearGeneration: Long
        synchronized(stateLock) {
            generation++
            clearGeneration = generation
            captureToCancel = captureJob
            captureJob = null
            _isLoading.value = false
        }
        captureToCancel?.cancel()

        val job = viewModelScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                val cleared = logcatCommandMutex.withLock { clearSystemLogcat() }
                if (cleared) publishClear(clearGeneration)
            } finally {
                val self = currentCoroutineContext()[Job]
                synchronized(stateLock) {
                    if (pendingClearJob === self) pendingClearJob = null
                }
            }
        }
        synchronized(stateLock) {
            pendingClearJob = job
        }
        job.start()
    }

    fun filter(content: String?) {
        val normalized = content?.trim() ?: ""
        synchronized(stateLock) {
            if (normalized == currentFilter) return
            currentFilter = normalized
            _filteredLogs.value = filterLogcatLines(logsNewestFirst, currentFilter)
        }
    }

    override fun onCleared() {
        val jobs: List<Job?>
        synchronized(stateLock) {
            jobs = listOf(captureJob, pendingClearJob)
            captureJob = null
            pendingClearJob = null
        }
        jobs.forEach { it?.cancel() }
        super.onCleared()
    }

    private fun publishSnapshot(captureGeneration: Long, snapshotNewestFirst: List<String>) {
        synchronized(stateLock) {
            if (generation != captureGeneration) return
            logsNewestFirst = snapshotNewestFirst
            _filteredLogs.value = filterLogcatLines(logsNewestFirst, currentFilter)
        }
    }

    private fun publishClear(clearGeneration: Long) {
        synchronized(stateLock) {
            if (generation != clearGeneration) return
            logsNewestFirst = emptyList()
            _filteredLogs.value = emptyList()
        }
    }

    private suspend fun captureSnapshot(captureGeneration: Long) {
        var process: Process? = null
        var cancelHandle: kotlinx.coroutines.DisposableHandle? = null
        try {
            val started = ProcessBuilder(*LOGCAT_SNAPSHOT_COMMAND)
                .redirectErrorStream(true)
                .start()
            process = started
            val job = currentCoroutineContext()[Job]
            // Blocking stream reads are not cancellable; destroying the child
            // closes its pipe and wakes readLine when the job is cancelled.
            cancelHandle = job?.invokeOnCompletion { cause ->
                if (cause != null) runCatching { started.destroy() }
            }

            val batcher = LogcatUpdateBatcher(
                maxLines = MAX_LOG_LINES,
                maxChars = MAX_LOG_CHARS,
                batchLines = BATCH_LINES,
                flushIntervalMs = BATCH_INTERVAL_MS,
            )
            var published = false
            started.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                while (currentCoroutineContext().isActive) {
                    val line = reader.readLine() ?: break
                    val snapshot = batcher.append(line)
                    if (snapshot != null) {
                        publishSnapshot(captureGeneration, snapshot)
                        published = true
                    }
                }
                if (currentCoroutineContext().isActive) {
                    val tail = batcher.flush()
                    if (tail != null) {
                        publishSnapshot(captureGeneration, tail)
                        published = true
                    }
                    // A successful empty snapshot must also clear stale rows.
                    if (!published) publishSnapshot(captureGeneration, emptyList())
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (currentCoroutineContext().isActive) {
                LogUtil.e(AppConfig.TAG, "Failed to get logcat", e)
            }
        } finally {
            cancelHandle?.dispose()
            process?.let(::closeProcess)
        }
    }

    private suspend fun clearSystemLogcat(): Boolean {
        var process: Process? = null
        var cancelHandle: kotlinx.coroutines.DisposableHandle? = null
        return try {
            val started = ProcessBuilder(*LOGCAT_CLEAR_COMMAND)
                .redirectErrorStream(true)
                .start()
            process = started
            val job = currentCoroutineContext()[Job]
            cancelHandle = job?.invokeOnCompletion { cause ->
                if (cause != null) runCatching { started.destroy() }
            }
            val exitCode = started.waitFor()
            if (exitCode != 0 && currentCoroutineContext().isActive) {
                LogUtil.w(AppConfig.TAG, "Failed to clear logcat: exit code $exitCode")
            }
            exitCode == 0
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (currentCoroutineContext().isActive) {
                LogUtil.e(AppConfig.TAG, "Failed to clear logcat", e)
            }
            false
        } finally {
            cancelHandle?.dispose()
            process?.let(::closeProcess)
        }
    }

    private fun closeProcess(process: Process) {
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        runCatching { process.outputStream.close() }
        runCatching { process.destroy() }
    }

    private companion object {
        const val MAX_LOG_LINES = 2_000
        const val MAX_LOG_CHARS = 1_000_000
        const val BATCH_LINES = 128
        const val BATCH_INTERVAL_MS = 100L
        val LOGCAT_SNAPSHOT_COMMAND = arrayOf(
            "logcat", "-d", "-v", "time", "-s",
            "GoLog,${AppConfig.ANG_PACKAGE},AndroidRuntime,System.err",
        )
        val LOGCAT_CLEAR_COMMAND = arrayOf("logcat", "-c")
    }
}

data class LogcatEntry(val key: String, val text: String)

internal fun createLogcatEntries(logs: List<String>): List<LogcatEntry> {
    val occurrences = HashMap<String, Int>()
    // Identical lines are valid. Count oldest-first so filtering other lines or
    // prepending newer entries does not change the keys of existing occurrences.
    return logs.asReversed().map { line ->
        val occurrence = occurrences.getOrDefault(line, 0)
        occurrences[line] = occurrence + 1
        LogcatEntry("$occurrence:$line", line)
    }.asReversed()
}
