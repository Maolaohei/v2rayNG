package com.v2ray.ang.handler

import android.annotation.SuppressLint
import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkerParameters
import androidx.work.multiprocess.RemoteWorkManager
import androidx.work.workDataOf
import com.v2ray.ang.AngApplication
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.SubscriptionUpdateMessage
import com.v2ray.ang.dto.SubscriptionUpdateResult
import com.v2ray.ang.helper.MessageHelper
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.TimeUnit

/**
 * Coalesces concurrent work for the same key while keeping cancellation cooperative.
 *
 * The leader itself executes [block], so no detached coroutine is created. Followers await the
 * leader's [CompletableDeferred]. If the leader is cancelled, active followers re-elect a leader
 * instead of permanently failing; when the leader completes, fails or is cancelled, the slot is
 * released and the next caller starts fresh work.
 */
internal class SingleFlight<K : Any, V : Any> {
    private class InFlight<V : Any> {
        val result = CompletableDeferred<V>()
    }

    private val lock = Any()
    private val inFlight = HashMap<K, InFlight<V>>()

    suspend fun run(key: K, block: suspend () -> V): V {
        while (true) {
            val existing = synchronized(lock) { inFlight[key] }
            if (existing != null) {
                try {
                    return existing.result.await()
                } catch (cancelled: CancellationException) {
                    // Only the waiter's own cancellation propagates directly. If the wait was
                    // interrupted because the leader was cancelled, this active caller retries
                    // the election and becomes the new leader.
                    if (!currentCoroutineContext().isActive) throw cancelled
                    synchronized(lock) {
                        if (inFlight[key] === existing) inFlight.remove(key)
                    }
                    continue
                }
            }

            val created = InFlight<V>()
            val won = synchronized(lock) {
                if (inFlight.containsKey(key)) {
                    false
                } else {
                    inFlight[key] = created
                    true
                }
            }
            if (!won) continue

            try {
                val value = block()
                created.result.complete(value)
                return value
            } catch (t: Throwable) {
                created.result.completeExceptionally(t)
                throw t
            } finally {
                synchronized(lock) {
                    if (inFlight[key] === created) inFlight.remove(key)
                }
            }
        }
    }

    internal fun inFlightCount(): Int = synchronized(lock) { inFlight.size }
}

/**
 * Runs [transform] over [items] with at most [maxConcurrency] invocations in flight.
 * Results keep input order. Cancellation is always rethrown so structured parents can cancel.
 */
internal suspend fun <T, R> mapBounded(
    items: List<T>,
    maxConcurrency: Int,
    transform: suspend (T) -> R
): List<R> {
    if (items.isEmpty()) return emptyList()
    require(maxConcurrency > 0) { "maxConcurrency must be positive" }
    val permits = Semaphore(maxConcurrency)
    return coroutineScope {
        items.map { item ->
            async {
                permits.withPermit { transform(item) }
            }
        }.awaitAll()
    }
}

/**
 * Like [mapBounded], but an ordinary failure of one item is captured in its own [Result] and
 * does not cancel the siblings. Cancellation of the caller/scope still cancels every child.
 */
internal suspend fun <T, R> mapBoundedCatching(
    items: List<T>,
    maxConcurrency: Int,
    transform: suspend (T) -> R
): List<Result<R>> {
    if (items.isEmpty()) return emptyList()
    require(maxConcurrency > 0) { "maxConcurrency must be positive" }
    val permits = Semaphore(maxConcurrency)
    return coroutineScope {
        items.map { item ->
            async {
                permits.withPermit {
                    try {
                        Result.success(transform(item))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        Result.failure(e)
                    }
                }
            }
        }.awaitAll()
    }
}

/**
 * Process-wide single-flight for the whole subscription update pipeline (fetch, parse, write,
 * optional tests). The blocking single-flight inside AngConfigManager.updateConfigViaSub covers
 * callers that do not pass through here (for example subscription list refreshes).
 */
internal object SubscriptionUpdateCoordinator {
    private val pipelineFlights = SingleFlight<String, SubscriptionUpdateResult>()

    suspend fun runSubscriptionUpdate(
        subId: String,
        block: suspend () -> SubscriptionUpdateResult
    ): SubscriptionUpdateResult = pipelineFlights.run(subId, block)

    internal fun inFlightCount(): Int = pipelineFlights.inFlightCount()
}

object SubscriptionUpdater {

    // -------------------------------------------------------------------------
    // Public API — the only methods external callers should ever use
    // -------------------------------------------------------------------------

    /**
     * Sync all subscription tasks with current settings.
     *
     * Startup/boot callers should use the default mode so existing periodic work is kept.
     * Use forceReschedule=true only when the next run time needs to be recalculated from
     * the latest persisted subscription state (for example after a manual refresh).
     * Call from: MainActivity.onCreate(), BootReceiver.onReceive().
     */
    fun sync(
        context: Context = AngApplication.application,
        forceReschedule: Boolean = false
    ) {
        val existingWorkPolicy =
            if (forceReschedule) {
                ExistingPeriodicWorkPolicy.REPLACE
            } else {
                ExistingPeriodicWorkPolicy.KEEP
            }

        MmkvManager.decodeSubscriptions()
            .filter { it.subscription.autoUpdate && it.subscription.url.isNotEmpty() }
            .forEach { sub ->
                scheduleOne(
                    context = context,
                    subId = sub.guid,
                    existingWorkPolicy = existingWorkPolicy
                )
            }
        LogUtil.i(
            AppConfig.TAG,
            "SubscriptionUpdater: sync complete forceReschedule=$forceReschedule"
        )
    }

    /**
     * Sync a single subscription's task.
     * Call from: SubEditActivity after saving, after a manual update (to reset the timer).
     */
    fun syncOne(context: Context = AngApplication.application, subId: String) {
        scheduleOne(
            context = context,
            subId = subId,
            existingWorkPolicy = ExistingPeriodicWorkPolicy.REPLACE
        )
    }

    /**
     * Cancel the auto-update task for a single subscription.
     * Call from: when a subscription is deleted.
     */
    fun cancelOne(context: Context = AngApplication.application, subId: String) {
        RemoteWorkManager.getInstance(context)
            .cancelUniqueWork(taskName(subId))
    }

    /**
     * Update the last updated timestamp and reschedule the task.
     * This is used to reset the periodic timer and prevent rapid rescheduling loops.
     */
    fun updateLastUpdatedAndReschedule(context: Context = AngApplication.application, subId: String) {
        val subItem = MmkvManager.decodeSubscription(subId) ?: return
        subItem.lastUpdated = System.currentTimeMillis()
        MmkvManager.encodeSubscription(subId, subItem)
        syncOne(context, subId)
    }

    // -------------------------------------------------------------------------
    // Internal scheduling logic
    // -------------------------------------------------------------------------

    private fun taskName(subId: String) = "${AppConfig.SUBSCRIPTION_UPDATE_TASK_NAME}_$subId"

    private fun scheduleOne(
        context: Context,
        subId: String,
        existingWorkPolicy: ExistingPeriodicWorkPolicy
    ) {
        val subItem = MmkvManager.decodeSubscription(subId) ?: return
        val rw = RemoteWorkManager.getInstance(context)
        if (!subItem.autoUpdate) {
            cancelOne(context, subId)
            LogUtil.d(AppConfig.TAG, "SubscriptionUpdater: cancelled task for ${subItem.remarks}")
            return
        }

        if (subItem.url.isEmpty()) {
            LogUtil.i(AppConfig.TAG, "SubscriptionUpdater: url isEmpty for ${subItem.remarks}, skip")
            return
        }

        val intervalMinutes = maxOf(
            AppConfig.SUBSCRIPTION_MIN_INTERVAL_MINUTES,
            subItem.updateInterval
        )

        // Base initial delay on the last successful update time persisted in subscription.
        val lastUpdated = subItem.lastUpdated
        val intervalMillis = intervalMinutes * 60 * 1000L
        val now = System.currentTimeMillis()
        var initialDelayMillis = if (lastUpdated <= 0L) {
            0L
        } else {
            maxOf(0L, lastUpdated + intervalMillis - now)
        }

        // Add a small floor to initial delay to prevent rapid rescheduling loops.
        if (existingWorkPolicy == ExistingPeriodicWorkPolicy.REPLACE && initialDelayMillis < 5000L) {
            initialDelayMillis = 5000L
        }

        val request = PeriodicWorkRequestBuilder<UpdateTask>(intervalMinutes, TimeUnit.MINUTES)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .setInputData(workDataOf(KEY_SUB_ID to subId))
            .setInitialDelay(initialDelayMillis, TimeUnit.MILLISECONDS)
            .addTag(AppConfig.SUBSCRIPTION_UPDATE_TASK_NAME)
            .build()

        rw.enqueueUniquePeriodicWork(
            taskName(subId),
            existingWorkPolicy,
            request
        )

        LogUtil.i(
            AppConfig.TAG,
            "SubscriptionUpdater: scheduled [${subItem.remarks}] interval=${intervalMinutes}min " +
                    "initialDelay=${initialDelayMillis / 1000}s policy=$existingWorkPolicy"
        )
    }

    // -------------------------------------------------------------------------
    // Worker
    // -------------------------------------------------------------------------

    private const val KEY_SUB_ID = "subId"

    class UpdateTask(context: Context, params: WorkerParameters) :
        CoroutineWorker(context, params) {

        @SuppressLint("MissingPermission")
        override suspend fun doWork(): Result {
            val subId = inputData.getString(KEY_SUB_ID)
            LogUtil.i(AppConfig.TAG, "SubscriptionUpdater update starting via Service: $subId")

            if (subId.isNullOrEmpty()) {
                LogUtil.w(AppConfig.TAG, "SubscriptionUpdater: missing subId in worker input")
                return Result.success()
            }

            updateLastUpdatedAndReschedule(applicationContext, subId)

            MessageHelper.sendMsg2SubscriptionService(
                applicationContext,
                SubscriptionUpdateMessage(AppConfig.MSG_SUB_UPDATE_START, true, listOf(subId))
            )

            return Result.success()
        }
    }
}
