package com.v2ray.ang.service

import android.content.Context
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.CoreConfigManager
import com.v2ray.ang.core.CoreNativeManager
import com.v2ray.ang.dto.RealPingEvent
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.isComplexType
import com.v2ray.ang.extension.isNotNullEmpty
import com.v2ray.ang.handler.RealPingProbeHandle
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.SpeedtestManager
import com.v2ray.ang.util.LogUtil
import java.io.Closeable
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val MAX_REAL_PING_WORKERS = 32

internal fun effectiveRealPingConcurrency(
    requested: Int,
    taskCount: Int,
    maxWorkers: Int = MAX_REAL_PING_WORKERS,
): Int {
    require(maxWorkers > 0) { "maxWorkers must be positive" }
    if (taskCount <= 0) return 0
    return requested.coerceIn(1, maxWorkers).coerceAtMost(taskCount)
}

/**
 * Ref-counted dispatcher shared by all live real-ping batches. The backing
 * pool exists only while at least one batch holds a lease and is shut down as
 * soon as the final lease is released.
 */
internal class RealPingExecutionPool internal constructor(
    internal val maxWorkers: Int = MAX_REAL_PING_WORKERS,
    private val dispatcherFactory: () -> ExecutorCoroutineDispatcher = { createDispatcher(maxWorkers) },
) {
    init {
        require(maxWorkers > 0) { "maxWorkers must be positive" }
    }

    private val lock = Any()
    private var leaseCount = 0
    private var sharedDispatcher: ExecutorCoroutineDispatcher? = null

    internal val activeLeaseCount: Int
        get() = synchronized(lock) { leaseCount }

    internal fun acquire(): Lease = synchronized(lock) {
        val dispatcher = sharedDispatcher ?: dispatcherFactory().also { sharedDispatcher = it }
        leaseCount++
        // Every caller gets an independent one-shot lease handle over the same
        // dispatcher; closing one handle must not close another batch's handle.
        Lease(owner = this, dispatcher = dispatcher)
    }

    private fun release() {
        val dispatcherToClose = synchronized(lock) {
            check(leaseCount > 0) { "Lease released more often than acquired" }
            leaseCount--
            if (leaseCount == 0) {
                val dispatcher = sharedDispatcher
                sharedDispatcher = null
                dispatcher
            } else {
                null
            }
        }
        dispatcherToClose?.close()
    }

    internal class Lease internal constructor(
        private val owner: RealPingExecutionPool,
        internal val dispatcher: ExecutorCoroutineDispatcher,
    ) : Closeable {
        private val closed = AtomicBoolean(false)

        internal val isClosed: Boolean
            get() = closed.get()

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                owner.release()
            }
        }
    }

    companion object {
        internal val shared = RealPingExecutionPool()

        private fun createDispatcher(maxWorkers: Int): ExecutorCoroutineDispatcher {
            val threadNumber = AtomicInteger(1)
            val threadFactory = ThreadFactory { runnable ->
                Thread(runnable, "RealPing-worker-${threadNumber.getAndIncrement()}").apply {
                    isDaemon = true
                }
            }
            val executor = ThreadPoolExecutor(
                maxWorkers,
                maxWorkers,
                30L,
                TimeUnit.SECONDS,
                LinkedBlockingQueue(),
                threadFactory,
            ).apply {
                allowCoreThreadTimeOut(true)
            }
            return executor.asCoroutineDispatcher()
        }
    }
}

/**
 * Pure worker-pool orchestration for one real-ping batch. It launches at most
 * the effective concurrency in worker coroutines (not one job per server), so
 * queued servers allocate no probe/socket resources until a worker takes them.
 *
 * Cancellation closes registered probe resources and interrupts active worker
 * threads. The shared pool lease is retained until every worker has actually
 * returned from its blocking call, which prevents a non-cooperative JNI call
 * from overlapping a replacement dispatcher after cancellation.
 */
internal class RealPingBatchEngine(
    guids: List<String>,
    private val requestedConcurrency: Int,
    private val pool: RealPingExecutionPool,
    private val runner: suspend (String, RealPingProbeHandle) -> Long,
    private val onEvent: (RealPingEvent) -> Unit,
    private val onFailure: (Throwable) -> Unit = {},
) {
    private val guids = guids.toList()
    private val startRequested = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)
    private val finalized = AtomicBoolean(false)
    private val nextIndex = AtomicInteger(0)
    private val runningCount = AtomicInteger(0)
    private val totalCount = AtomicInteger(0)
    private val remainingWorkers = AtomicInteger(0)
    private val probeHandle = RealPingProbeHandle()
    private val stateLock = Any()
    private val eventLock = Any()
    private val workerThreads = HashSet<Thread>()
    private var lease: RealPingExecutionPool.Lease? = null
    private var batchJob: Job? = null

    fun start() {
        if (!startRequested.compareAndSet(false, true) || cancelled.get()) return
        if (guids.isEmpty()) {
            if (finalized.compareAndSet(false, true)) emitEvent(RealPingEvent.Finish("0"))
            return
        }

        synchronized(stateLock) {
            if (cancelled.get()) return
            val workerCount = effectiveRealPingConcurrency(
                requested = requestedConcurrency,
                taskCount = guids.size,
                maxWorkers = pool.maxWorkers,
            )
            val acquiredLease = pool.acquire()
            val parent = SupervisorJob()
            val scope = CoroutineScope(parent + acquiredLease.dispatcher + CoroutineName("RealPingBatchWorker"))
            lease = acquiredLease
            batchJob = parent
            totalCount.set(guids.size)
            remainingWorkers.set(workerCount)

            val jobs = ArrayList<Job>(workerCount)
            try {
                repeat(workerCount) {
                    jobs += scope.launch(start = CoroutineStart.LAZY) { workerMain() }
                }
            } catch (e: Exception) {
                failBeforeStart(parent, acquiredLease, jobs, e)
                return
            }

            // Completion handlers are attached before any worker can run. Lazy
            // jobs also ensure a startup failure cannot leave untracked workers.
            jobs.forEach { job -> job.invokeOnCompletion { onWorkerCompleted() } }
            jobs.forEach { job ->
                try {
                    job.start()
                } catch (e: Exception) {
                    reportFailure(e)
                    job.cancel()
                }
            }
        }
    }

    private fun failBeforeStart(
        parent: Job,
        acquiredLease: RealPingExecutionPool.Lease,
        jobs: List<Job>,
        failure: Throwable,
    ) {
        reportFailure(failure)
        jobs.forEach { it.cancel() }
        probeHandle.cancel()
        parent.cancel()
        lease = null
        batchJob = null
        finalized.set(true)
        acquiredLease.close()
    }

    fun cancel() {
        if (!cancelled.compareAndSet(false, true)) return
        // Wait for an in-flight callback to return, so no result/progress/finish
        // event can still be dispatched after cancel() returns.
        synchronized(eventLock) { }
        probeHandle.cancel()
        synchronized(stateLock) {
            batchJob?.cancel()
            workerThreads.forEach { it.interrupt() }
        }
    }

    private suspend fun workerMain() {
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                if (cancelled.get()) throw CancellationException("Real ping batch cancelled")
                val index = nextIndex.getAndIncrement()
                if (index >= guids.size) return
                processGuid(guids[index])
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            reportFailure(e)
        } catch (error: Throwable) {
            reportFailure(error)
            throw error
        }
    }

    private suspend fun processGuid(guid: String) {
        val context = currentCoroutineContext()
        val currentThread = Thread.currentThread()
        var tracked = false
        try {
            context.ensureActive()
            synchronized(stateLock) {
                if (cancelled.get() || !context.isActive) {
                    throw CancellationException("Real ping batch cancelled")
                }
                workerThreads.add(currentThread)
                runningCount.incrementAndGet()
                tracked = true
            }
            if (cancelled.get()) throw CancellationException("Real ping batch cancelled")

            val result = try {
                runner(guid, probeHandle)
            } catch (e: CancellationException) {
                // Cancellation is control flow, never a -1 delay result.
                throw e
            } catch (e: Exception) {
                reportFailure(e)
                -1L
            }

            context.ensureActive()
            if (cancelled.get()) throw CancellationException("Real ping batch cancelled")
            emitEvent(RealPingEvent.Result(guid, result))
        } finally {
            if (tracked) {
                val counts = synchronized(stateLock) {
                    workerThreads.remove(currentThread)
                    // cancel() may have interrupted this pooled thread. Clear
                    // that state before it can run another batch's worker.
                    Thread.interrupted()
                    runningCount.decrementAndGet() to totalCount.decrementAndGet()
                }
                if (!cancelled.get() && context.isActive) {
                    emitEvent(RealPingEvent.Progress("${counts.first} / ${counts.second}"))
                }
            }
        }
    }

    private fun onWorkerCompleted() {
        val left = remainingWorkers.decrementAndGet()
        check(left >= 0) { "Worker completion counted more than once" }
        if (left == 0) finalizeBatch()
    }

    private fun finalizeBatch() {
        if (!finalized.compareAndSet(false, true)) return
        val leaseToClose: RealPingExecutionPool.Lease?
        synchronized(stateLock) {
            leaseToClose = lease
            lease = null
            val parent = batchJob
            batchJob = null
            workerThreads.clear()
            probeHandle.cancel()
            parent?.cancel()
        }
        try {
            leaseToClose?.close()
        } finally {
            // Probe failures are ordinary -1 results and must not leave the UI
            // or subscription updater waiting for Finish forever.
            if (!cancelled.get()) {
                emitEvent(RealPingEvent.Finish("0"))
            }
        }
    }

    private fun emitEvent(event: RealPingEvent) {
        synchronized(eventLock) {
            if (cancelled.get()) return
            try {
                onEvent(event)
            } catch (e: Exception) {
                reportFailure(e)
            }
        }
    }

    private fun reportFailure(failure: Throwable) {
        try {
            onFailure(failure)
        } catch (_: Exception) {
            // Failure reporting must not interfere with cleanup.
        }
    }
}

internal object RealPingExecutionLimiter {
    private val customConfigMutex = Mutex()

    suspend fun <T> run(configType: EConfigType, block: () -> T): T {
        // Custom profiles bypass speed-test trimming and start complete Xray configs.
        // Parallel teardown can abort the native probe process, so serialize their
        // JNI measurements globally across batches.
        return if (configType == EConfigType.CUSTOM) {
            customConfigMutex.withLock { block() }
        } else {
            block()
        }
    }
}

/**
 * Worker that runs a batch of real-ping tests independently.
 * Each batch has its own cancellation state and leases a ref-counted, bounded
 * dispatcher from [RealPingExecutionPool].
 */
class RealPingWorkerService(
    private val context: Context,
    guids: List<String>,
    private val onlyTcp: Boolean = false,
    private val onEvent: (RealPingEvent) -> Unit = {}
) {
    private val engine = RealPingBatchEngine(
        guids = guids,
        requestedConcurrency = SettingsManager.getRealPingConcurrency(),
        pool = RealPingExecutionPool.shared,
        runner = { guid, cancellation ->
            if (onlyTcp) startTcping(guid, cancellation) else startRealPing(guid, cancellation)
        },
        onEvent = onEvent,
        onFailure = { LogUtil.e(AppConfig.TAG, "Real ping probe failed", it) },
    )

    fun start() {
        engine.start()
    }

    fun cancel() {
        engine.cancel()
    }

    private suspend fun ensureProbeActive(cancellation: RealPingProbeHandle) {
        currentCoroutineContext().ensureActive()
        if (cancellation.isCancelled) throw CancellationException("Real ping cancelled")
    }

    private suspend fun startRealPing(guid: String, cancellation: RealPingProbeHandle): Long {
        val retFailure = -1L

        ensureProbeActive(cancellation)
        val config = MmkvManager.decodeServerConfig(guid) ?: return retFailure
        if (!config.configType.isComplexType()
            && config.configType != EConfigType.HYSTERIA2
            && config.configType != EConfigType.WIREGUARD
            && config.alpn?.startsWith("h3") != true
            && config.server.isNotNullEmpty()
            && config.serverPort?.toIntOrNull() != null
        ) {
            val url = config.server.orEmpty()
            val port = config.serverPort.orEmpty().toInt()
            val tcpTime = SpeedtestManager.socketConnectTime(url, port, TCP_PROBE_TIMEOUT_MS, cancellation)
            if (tcpTime <= -1L) {
                return retFailure
            }
        }

        ensureProbeActive(cancellation)
        val configResult = CoreConfigManager.getV2rayConfig4Speedtest(context, guid)
        if (!configResult.status) {
            return retFailure
        }
        val delay = RealPingExecutionLimiter.run(config.configType) {
            CoreNativeManager.measureOutboundDelay(configResult.content, SettingsManager.getDelayTestUrl())
        }
        // The bundled native API is blocking and has no cancellation token.
        // Do not publish its late return value if this probe was cancelled.
        ensureProbeActive(cancellation)
        return delay
    }

    private fun startTcping(guid: String, cancellation: RealPingProbeHandle): Long {
        val retFailure = -1L

        if (cancellation.isCancelled) throw CancellationException("Real ping cancelled")
        val config = MmkvManager.decodeServerConfig(guid) ?: return retFailure
        if (!config.configType.isComplexType()
            && config.configType != EConfigType.HYSTERIA2
            && config.configType != EConfigType.WIREGUARD
            && config.alpn?.split(',')?.all { it.trim().startsWith("h3") } != true
            && config.server.isNotNullEmpty()
            && config.serverPort?.toIntOrNull() != null
        ) {
            val url = config.server.orEmpty()
            val port = config.serverPort.orEmpty().toInt()
            val tcpTime = SpeedtestManager.socketConnectTime(url, port, TCP_PROBE_TIMEOUT_MS, cancellation)

            return tcpTime
        }

        return retFailure
    }

    private companion object {
        private const val TCP_PROBE_TIMEOUT_MS = 1000
    }
}
