package com.v2ray.ang.ui.settings

import android.content.Context
import android.util.Log
import com.v2ray.ang.AppConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/**
 * Process-scoped queue for hide/ports changes. Leaving the settings page must not cancel
 * a preference-to-system reconciliation that the user already confirmed.
 */
internal object PrivilegeOperationQueue {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val gate = Mutex()
    private val generationCounter = AtomicLong()

    fun nextGeneration(): Long = generationCounter.incrementAndGet()

    fun submitHideOperation(
        context: Context,
        work: suspend () -> String?,
        onCompleted: (message: String?, summary: String?) -> Unit,
    ) {
        val appContext = context.applicationContext
        scope.launch {
            val result = gate.withLock {
                val message = withContext(Dispatchers.IO) {
                    runCatching { work() }
                        .onFailure { Log.w(AppConfig.TAG, "Privilege operation failed", it) }
                        .getOrNull()
                }
                val summary = withContext(Dispatchers.IO) {
                    runCatching { moduleStatusSummary(appContext) }
                        .onFailure { Log.w(AppConfig.TAG, "Privilege module probe failed", it) }
                        .getOrNull()
                }
                message to summary
            }
            onCompleted(result.first, result.second)
        }
    }
}
