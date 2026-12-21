package com.v2ray.ang.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.core.CoreNativeManager
import com.v2ray.ang.dto.RealPingEvent
import com.v2ray.ang.dto.SubscriptionUpdateMessage
import com.v2ray.ang.dto.SubscriptionUpdateResult
import com.v2ray.ang.dto.entities.SubscriptionCache
import com.v2ray.ang.enums.NotificationChannelType
import com.v2ray.ang.extension.serializable
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.handler.AppLocaleManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SubscriptionUpdateCoordinator
import com.v2ray.ang.handler.mapBoundedCatching
import com.v2ray.ang.helper.NotificationHelper
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

class SubscriptionUpdateService : Service() {

    companion object {
        /** Upper bound of subscriptions fetched/tested concurrently by one service instance. */
        internal const val MAX_CONCURRENT_UPDATES = 3
    }

    override fun attachBaseContext(newBase: Context?) {
        super.attachBaseContext(newBase?.let(AppLocaleManager::localizedContext))
    }

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.IO + CoroutineName("SubscriptionUpdateService"))

    // Lifecycle bookkeeping is shared between the main thread (onStartCommand/onDestroy) and
    // worker threads (job completion, ping worker callbacks).
    private val stateLock = Any()
    private var destroyed = false
    private var latestStartId = -1
    private var activeBatches = 0
    private val batchJobs = HashSet<Job>()
    private val activeWorkers = HashSet<RealPingWorkerService>()

    override fun onCreate() {
        super.onCreate()
        CoreNativeManager.initCoreEnv(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService is being destroyed")
        val workers: List<RealPingWorkerService>
        val jobs: List<Job>
        synchronized(stateLock) {
            destroyed = true
            workers = activeWorkers.toList()
            activeWorkers.clear()
            jobs = batchJobs.toList()
            batchJobs.clear()
            activeBatches = 0
            latestStartId = -1
        }
        jobs.forEach { it.cancel() }
        workers.forEach { it.cancel() }
        serviceJob.cancel()
        NotificationHelper.stopForeground(this)
        NotificationHelper.cancel(NotificationChannelType.SUBSCRIPTION_UPDATE, this)
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val message = intent?.serializable<SubscriptionUpdateMessage>("content")
        var jobsToCancel: List<Job> = emptyList()
        var workersToCancel: List<RealPingWorkerService> = emptyList()

        synchronized(stateLock) {
            if (destroyed) {
                LogUtil.w(AppConfig.TAG, "SubscriptionUpdateService ignored command after destroy")
                NotificationHelper.stopForeground(this)
                return START_NOT_STICKY
            }
            latestStartId = startId
            // Keep startForeground and batch registration under the same lock as completion, so
            // a finishing old batch can never tear down the foreground state of a new start.
            NotificationHelper.startForeground(
                this,
                NotificationChannelType.SUBSCRIPTION_UPDATE,
                getString(R.string.title_pref_auto_update_subscription),
                getString(R.string.app_name)
            )
            when (message?.key) {
                AppConfig.MSG_SUB_UPDATE_START -> registerBatchLocked(message.subIds, message.forcedUpdate)
                AppConfig.MSG_SUB_UPDATE_CANCEL -> {
                    jobsToCancel = batchJobs.toList()
                    workersToCancel = activeWorkers.toList()
                    NotificationHelper.stopForeground(this)
                    stopSelf(startId)
                }

                else -> {
                    NotificationHelper.stopForeground(this)
                    stopSelf(startId)
                }
            }
        }
        // Cancelling may invoke completion handlers that take stateLock, so do it outside.
        jobsToCancel.forEach { it.cancel() }
        workersToCancel.forEach { it.cancel() }
        return START_NOT_STICKY
    }

    private fun registerBatchLocked(rawSubIds: List<String>, forcedUpdate: Boolean) {
        if (destroyed || !serviceJob.isActive) return
        val subIds = rawSubIds.filter { it.isNotBlank() }.distinct()
        LogUtil.i(
            AppConfig.TAG,
            "SubscriptionUpdateService starting update task for ${subIds.size} subscriptions (forced=$forcedUpdate)"
        )
        activeBatches++
        val job = serviceScope.launch(start = CoroutineStart.LAZY) {
            runBatch(subIds, forcedUpdate)
        }
        batchJobs.add(job)
        job.invokeOnCompletion { onBatchCompleted(job) }
        job.start()
    }

    private fun onBatchCompleted(job: Job) {
        synchronized(stateLock) {
            batchJobs.remove(job)
            if (activeBatches > 0) activeBatches--
            if (!destroyed && activeBatches == 0 && activeWorkers.isEmpty() && serviceJob.isActive) {
                NotificationHelper.stopForeground(this)
                // stopSelf(startId) is ignored when a newer START arrived in the meantime.
                if (latestStartId > 0) stopSelf(latestStartId) else stopSelf()
            }
        }
    }

    private suspend fun runBatch(subIds: List<String>, forcedUpdate: Boolean) {
        try {
            val outcomes = mapBoundedCatching(subIds, MAX_CONCURRENT_UPDATES) { subId ->
                SubscriptionUpdateCoordinator.runSubscriptionUpdate(subId) {
                    updateSingle(subId, forcedUpdate)
                }
            }
            var aggregated = SubscriptionUpdateResult()
            var unexpectedFailures = 0
            for (outcome in outcomes) {
                outcome.fold(
                    onSuccess = { aggregated += it },
                    onFailure = { error ->
                        if (error is CancellationException) throw error
                        unexpectedFailures++
                        LogUtil.e(
                            AppConfig.TAG,
                            "SubscriptionUpdateService: unexpected failure for a subscription",
                            error
                        )
                    }
                )
            }
            LogUtil.i(
                AppConfig.TAG,
                "SubscriptionUpdateService batch finished: requested=${subIds.size}, " +
                    "success=${aggregated.successCount}, failed=${aggregated.failureCount + unexpectedFailures}, " +
                    "skipped=${aggregated.skipCount}, configs=${aggregated.configCount}"
            )
        } catch (e: CancellationException) {
            LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService update batch cancelled")
            throw e
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "SubscriptionUpdateService update batch failed", e)
        }
    }

    private suspend fun updateSingle(subId: String, forcedUpdate: Boolean): SubscriptionUpdateResult {
        currentCoroutineContext().ensureActive()
        val subItem = MmkvManager.decodeSubscription(subId)
            ?: return SubscriptionUpdateResult(skipCount = 1)
        if (!subItem.enabled || subItem.url.isEmpty()) {
            return SubscriptionUpdateResult(skipCount = 1)
        }

        val sub = SubscriptionCache(subId, subItem)

        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: Updating ${subItem.remarks}")
        showNotification(
            context = this,
            titleResId = R.string.title_pref_auto_update_subscription,
            content = getString(R.string.subscription_update_updating, subItem.remarks)
        )

        var result = SubscriptionUpdateResult(skipCount = 1)
        if (forcedUpdate || MmkvManager.decodeSettingsBool(AppConfig.PREF_UPDATE_SUBSCRIPTION, false)) {
            result = try {
                AngConfigManager.updateConfigViaSub(sub)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "SubscriptionUpdateService: update failed for ${subItem.remarks}", e)
                SubscriptionUpdateResult(failureCount = 1)
            }
        }
        currentCoroutineContext().ensureActive()

        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_TEST_AFTER_UPDATE_SUBSCRIPTION, false)) {
            try {
                testSubscriptionServers(sub)
                currentCoroutineContext().ensureActive()

                if (MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_REMOVE_INVALID_AFTER_TEST, false)) {
                    LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: removing invalid servers for ${subItem.remarks}")
                    showNotification(
                        context = this,
                        titleResId = R.string.title_del_invalid_config,
                        content = subItem.remarks
                    )
                    AngConfigManager.removeInvalidServer(subId)
                }
                currentCoroutineContext().ensureActive()

                if (MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_SORT_AFTER_TEST, false)) {
                    LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: sorting servers for ${subItem.remarks}")
                    showNotification(
                        context = this,
                        titleResId = R.string.title_sort_by_test_results,
                        content = subItem.remarks
                    )
                    AngConfigManager.sortByTestResultsForSub(subId)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A ping/sort failure only affects this subscription's post-processing; the
                // download result and other subscriptions are left intact.
                LogUtil.e(
                    AppConfig.TAG,
                    "SubscriptionUpdateService: test phase failed for ${subItem.remarks}",
                    e
                )
            }
        }

        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: Finished ${subItem.remarks} ($result)")
        return result
    }

    private suspend fun testSubscriptionServers(sub: SubscriptionCache) {
        val subId = sub.guid
        val remarks = sub.subscription.remarks
        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: starting test phase for $remarks")
        showNotification(
            context = this,
            titleResId = R.string.title_real_ping_all_server,
            content = remarks
        )

        val guids = MmkvManager.decodeServerList(subId)
        if (guids.isEmpty()) return

        val done = CompletableDeferred<Unit>()
        // Holder avoids capturing the worker before it is initialized: a synchronous callback
        // during construction must not read a lateinit var.
        val workerRef = AtomicReference<RealPingWorkerService?>()
        val worker = RealPingWorkerService(
            context = this,
            guids = guids,
            onEvent = { event ->
                handleWorkerEvent(event, remarks) {
                    workerRef.get()?.let { unregisterWorker(it) }
                    done.complete(Unit)
                }
            }
        )
        workerRef.set(worker)
        if (!registerWorker(worker)) {
            worker.cancel()
            return
        }
        try {
            worker.start()
            done.await()
        } finally {
            // RealPingWorkerService.cancel() does not emit Finish; make sure the worker is stopped
            // on cancellation as well, and always drop it from the registry so nothing leaks.
            if (!done.isCompleted) {
                worker.cancel()
            }
            unregisterWorker(worker)
        }
        LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: test phase finished for $remarks")
    }

    private fun registerWorker(worker: RealPingWorkerService): Boolean = synchronized(stateLock) {
        if (destroyed || !serviceJob.isActive) {
            false
        } else {
            activeWorkers.add(worker)
            true
        }
    }

    private fun unregisterWorker(worker: RealPingWorkerService) {
        synchronized(stateLock) {
            activeWorkers.remove(worker)
        }
    }

    private fun handleWorkerEvent(event: RealPingEvent, remarks: String, onWorkerDone: () -> Unit) {
        when (event) {
            is RealPingEvent.Progress -> {
                val notificationText = getString(
                    R.string.subscription_update_progress,
                    event.text,
                    remarks
                )
                showNotification(
                    context = this,
                    titleResId = R.string.title_real_ping_all_server,
                    content = notificationText
                )
                LogUtil.i(AppConfig.TAG, "SubscriptionUpdateService: ${event.text} in $remarks")
            }

            is RealPingEvent.Result -> {
                MmkvManager.encodeServerTestDelayMillis(event.guid, event.delayMillis)
            }

            is RealPingEvent.Finish -> {
                onWorkerDone()
            }
        }
    }

    private fun showNotification(context: Context, titleResId: Int, content: String) {
        NotificationHelper.notify(
            NotificationChannelType.SUBSCRIPTION_UPDATE,
            context,
            context.getString(titleResId),
            content
        )
    }
}
