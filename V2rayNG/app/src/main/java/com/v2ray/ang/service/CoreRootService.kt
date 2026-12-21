package com.v2ray.ang.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import com.v2ray.ang.AppConfig
import com.v2ray.ang.contracts.ServiceControl
import com.v2ray.ang.core.CoreServiceManager
import com.v2ray.ang.handler.AppLocaleManager
import com.v2ray.ang.handler.NotificationManager
import com.v2ray.ang.helper.MessageHelper
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.root.RootProxyManager
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.lang.ref.SoftReference
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground service for the root (system-wide) run modes. Unlike [CoreVpnService] it
 * does not use Android VpnService — traffic is routed by iptables instead
 * (see [RootProxyManager]).
 *
 * The foreground notification is posted on the main thread first, then the in-process core
 * and root routing rules are started sequentially off the main thread. On teardown the rules
 * are removed before the core stops.
 */
class CoreRootService : Service(), ServiceControl {

    private val lifecycle = RootServiceLifecycle(
        ensureForeground = { NotificationManager.ensureForeground() },
        isCoreRunning = { CoreServiceManager.isRunning() },
        startCoreLoop = { CoreServiceManager.startCoreLoop(null, notifyStartSuccess = false) },
        startRootProxy = { RootProxyManager.start(this) },
        stopRootProxy = { RootProxyManager.stop(this) },
        stopCoreLoop = {
            CoreServiceManager.stopCoreLoop()
            // Runs on the lifecycle's IO lane; wait so a queued restart cannot observe
            // the old native loop as still running and skip its own setup.
            CoreServiceManager.awaitCoreStoppedBlocking()
        },
        stopSelf = { stopSelf() },
        onStarted = {
            MessageHelper.sendMsg2UI(this, AppConfig.MSG_STATE_START_SUCCESS, "")
        },
        onSetupFailed = { message ->
            MessageHelper.sendMsg2UI(this, AppConfig.MSG_STATE_START_FAILURE, message)
        },
    )

    override fun onCreate() {
        super.onCreate()
        LogUtil.i(AppConfig.TAG, "StartCore-Root: Service created")
        CoreServiceManager.serviceControl = SoftReference(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return lifecycle.onStartCommand()
    }

    override fun onDestroy() {
        super.onDestroy()
        lifecycle.onDestroy()
    }

    override fun getService(): Service = this

    override fun startService() {
        // do nothing
    }

    override fun stopService() {
        lifecycle.requestStop()
    }

    override fun vpnProtect(socket: Int): Boolean = true

    override fun onBind(intent: Intent?): IBinder? = null

    override fun attachBaseContext(newBase: Context?) {
        val context = newBase?.let(AppLocaleManager::localizedContext)
        super.attachBaseContext(context)
    }
}

/**
 * Coordinates [CoreRootService] start/stop transitions and keeps core startup and root
 * routing setup off the main thread while preserving foreground-first and teardown invariants.
 */
internal class RootServiceLifecycle(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val ensureForeground: () -> Unit,
    private val isCoreRunning: () -> Boolean,
    private val startCoreLoop: () -> Boolean,
    private val startRootProxy: () -> Boolean,
    private val stopRootProxy: () -> Unit,
    private val stopCoreLoop: () -> Unit,
    private val stopSelf: () -> Unit,
    private val logInfo: (String) -> Unit = { LogUtil.i(AppConfig.TAG, it) },
    private val logWarn: (String) -> Unit = { LogUtil.w(AppConfig.TAG, it) },
    private val logError: (String, Throwable?) -> Unit = { message, error ->
        if (error != null) LogUtil.e(AppConfig.TAG, message, error) else LogUtil.e(AppConfig.TAG, message)
    },
    private val onStarted: () -> Unit = {},
    private val onSetupFailed: (String) -> Unit = {},
) {
    private val stateLock = Any()
    private val serviceJob = SupervisorJob()
    @OptIn(ExperimentalCoroutinesApi::class)
    private val serialDispatcher = ioDispatcher.limitedParallelism(1)
    private val serviceScope = CoroutineScope(serviceJob + serialDispatcher)
    private val hasTornDown = AtomicBoolean(false)

    @Volatile
    private var isStopping = false
    private var setupJob: Job? = null
    private var cleanupJob: Job? = null
    @Volatile
    private var routed = false

    fun onStartCommand(): Int {
        ensureForeground()
        logInfo("StartCore-Root: command received")

        synchronized(stateLock) {
            if (isStopping) {
                logWarn("StartCore-Root: start ignored while service is stopping")
                return Service.START_NOT_STICKY
            }

            if (setupJob?.isActive == true) {
                logInfo("StartCore-Root: start already in progress")
                return Service.START_STICKY
            }

            if (routed && isCoreRunning()) {
                logInfo("StartCore-Root: Core is already running")
                return Service.START_STICKY
            }

            setupJob = serviceScope.launch {
                runSetup()
            }
        }

        return Service.START_STICKY
    }

    fun requestStop() {
        synchronized(stateLock) {
            isStopping = true
            routed = false
            setupJob?.cancel()
        }
        stopSelf()
    }

    /**
     * Non-blocking teardown. A single cleanup task is queued on the same serial lane
     * as setup, so it runs only after any in-flight (possibly uncancellable) root
     * script returns. It can therefore never overlap or race with late setup.
     */
    fun onDestroy() {
        synchronized(stateLock) {
            isStopping = true
            routed = false
            setupJob?.cancel()
            if (cleanupJob == null) {
                cleanupJob = serviceScope.launch { runCleanup() }
            }
        }
    }

    private fun runCleanup() {
        if (hasTornDown.compareAndSet(false, true)) {
            // Remove routing rules BEFORE stopping the core so traffic is never redirected
            // to a dead listener.
            try {
                stopRootProxy()
            } catch (e: Exception) {
                logError("StartCore-Root: failed to remove root routing during teardown", e)
            }
            try {
                stopCoreLoop()
            } catch (e: Exception) {
                logError("StartCore-Root: failed to stop core during teardown", e)
            }
        }
    }

    private fun CoroutineScope.runSetup() {
        var coreStarted = false
        try {
            if (!isActive || isStopping) {
                return
            }

            if (!startCoreLoop()) {
                logError("StartCore-Root: setup failed to start core loop", null)
                stopOnSetupFailure()
                return
            }
            coreStarted = true

            if (!isActive || isStopping) {
                logInfo("StartCore-Root: setup cancelled before installing root routing")
                return
            }

            if (!startRootProxy()) {
                logError("StartCore-Root: setup failed to install root routing", null)
                onSetupFailed(ROOT_ROUTE_SETUP_FAILED)
                stopOnSetupFailure()
                return
            }
            if (!isActive || isStopping) {
                return
            }
            routed = true
            onStarted()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logError("StartCore-Root: setup failed unexpectedly during core startup", e)
            if (coreStarted) onSetupFailed(e.message?.takeIf { it.isNotBlank() } ?: ROOT_ROUTE_SETUP_FAILED)
            stopOnSetupFailure()
        }
    }

    private fun stopOnSetupFailure() {
        synchronized(stateLock) {
            if (isStopping) {
                return
            }
            isStopping = true
        }
        stopSelf()
    }

    companion object {
        internal const val ROOT_ROUTE_SETUP_FAILED =
            "ROOT routing setup failed. Check root access and logs."
    }
}
