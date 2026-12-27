package com.v2ray.ang.core

import android.app.Activity
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.OsConstants
import androidx.core.content.ContextCompat
import com.v2ray.ang.AppConfig
import com.v2ray.ang.contracts.IDialerService
import com.v2ray.ang.contracts.ServiceControl
import com.v2ray.ang.dto.ConnectionTestResult
import com.v2ray.ang.dto.CertPinMismatch
import com.v2ray.ang.dto.OutboundTrafficStat
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.BrowserDialerMode
import com.v2ray.ang.extension.isNotNullEmpty
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.CertificateFingerprintManager
import com.v2ray.ang.handler.NotificationManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.TrafficStatsManager
import com.v2ray.ang.handler.SpeedtestManager
import com.v2ray.ang.helper.MessageHelper
import com.v2ray.ang.service.DialerNativeService
import com.v2ray.ang.service.DialerWebviewService
import com.v2ray.ang.service.NetworkMonitor
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.jvm.Volatile
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.ProcessFinder
import java.lang.ref.SoftReference
import java.net.InetSocketAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

object CoreServiceManager {

    /** How long the core may take to release its sockets before a restart continues anyway. */
    private const val CORE_STOP_TIMEOUT_MS = 5_000L

    /** Upper bound for waiting on the core teardown while the service itself is going away. */
    private const val SERVICE_TEARDOWN_BLOCK_MS = 1_000L

    private const val CORE_STOP_POLL_INTERVAL_MS = 20L

    private val coreController: CoreController = CoreNativeManager.newCoreController(CoreCallback())
    private val mMsgReceive = ReceiveMessageHandler()
    private var currentConfig: ProfileItem? = null
    private var processFinder: XrayProcessFinder? = null
    private var browserDialer: IDialerService? = null
    @Volatile
    private var networkMonitor: NetworkMonitor? = null
    private val connectionTestScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Scope for awaiting asynchronous lifecycle work and coordinating ordered broadcasts. */
    private val coreOpScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Every native start, stop and in-place reload runs on this single daemon lane.
     * Connectivity callbacks, ordered restarts and service teardown therefore observe
     * one deterministic order instead of racing check-then-act on [isRunning].
     */
    private val lifecycleExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "v2rayng-core-lifecycle").apply { isDaemon = true }
    }

    /** Guards native calls that can outlive a service (measurement/traffic queries included). */
    private val nativeCallLock = ReentrantLock(true)

    /** Set only on the lifecycle lane; read by connection tests to reject work during reload. */
    /** Teardown started by [stopCoreLoop], null while no stop is in flight. */
    @Volatile
    private var stopJob: Job? = null

    @Volatile
    private var isReloading = false

    @Volatile
    private var receiverRegistered = false

    /** Tun descriptor the core was started with, null in the proxy only and root run modes. */
    private var currentVpnInterface: ParcelFileDescriptor? = null

    var serviceControl: SoftReference<ServiceControl>? = null
        set(value) {
            field = value
            val service = value?.get()?.getService()
            CoreNativeManager.initCoreEnv(service)
            if (service != null && processFinder == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                processFinder = XrayProcessFinder(service)
                coreController.registerProcessFinder(processFinder)
            }
        }

    /**
     * Checks if the V2Ray service is running.
     * @return True if the service is running, false otherwise.
     */
    fun isRunning() = coreController.isRunning

    /**
     * Gets the name of the currently running server.
     * @return The name of the running server.
     */
    fun getRunningServerName() = currentConfig?.remarks.orEmpty()

    /**
     * Refer to the official documentation for [registerReceiver](https://developer.android.com/reference/androidx/core/content/ContextCompat#registerReceiver(android.content.Context,android.content.BroadcastReceiver,android.content.IntentFilter,int):
     * `registerReceiver(Context, BroadcastReceiver, IntentFilter, int)`.
     * Starts the V2Ray core service.
     */
    fun startCoreLoop(
        vpnInterface: ParcelFileDescriptor?,
        notifyStartSuccess: Boolean = true
    ): Boolean {
        return submitLifecycle {
            startCoreLoopLocked(vpnInterface, notifyStartSuccess)
        }.awaitLifecycleResult("start") { false }
    }

    private fun startCoreLoopLocked(
        vpnInterface: ParcelFileDescriptor?,
        notifyStartSuccess: Boolean,
    ): Boolean {
        if (isRunning()) {
            LogUtil.w(AppConfig.TAG, "StartCore-Manager: Core already running")
            return false
        }

        val service = getService()
        if (service == null) {
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Service is null")
            return false
        }

        return try {
            doStartCoreLoop(service, vpnInterface, notifyStartSuccess)
            true
        } catch (e: Exception) {
            val message = e.message?.takeUnless { it.isBlank() } ?: e.javaClass.simpleName
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: $message", e)
            rollbackFailedStart(service)
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, message)
            false
        }
    }

    @Throws(Exception::class)
    private fun doStartCoreLoop(
        service: Service,
        vpnInterface: ParcelFileDescriptor?,
        notifyStartSuccess: Boolean
    ) {
        val mFilter = IntentFilter(AppConfig.BROADCAST_ACTION_SERVICE)
        mFilter.addAction(Intent.ACTION_SCREEN_ON)
        mFilter.addAction(Intent.ACTION_SCREEN_OFF)
        mFilter.addAction(Intent.ACTION_USER_PRESENT)
        if (!receiverRegistered) {
            ContextCompat.registerReceiver(service, mMsgReceive, mFilter, Utils.receiverFlags())
            receiverRegistered = true
        }

        currentVpnInterface = vpnInterface
        launchCore(service, vpnInterface, notifyStartSuccess = notifyStartSuccess)
        startNetworkMonitor(service)
    }

    @Throws(Exception::class)
    private fun launchCore(
        service: Service,
        vpnInterface: ParcelFileDescriptor?,
        isReload: Boolean = false,
        notifyStartSuccess: Boolean = true
    ) = nativeCallLock.withLock {
        launchCoreLocked(service, vpnInterface, isReload, notifyStartSuccess)
    }

    @Throws(Exception::class)
    private fun launchCoreLocked(
        service: Service,
        vpnInterface: ParcelFileDescriptor?,
        isReload: Boolean,
        notifyStartSuccess: Boolean,
    ) {
        val guid = MmkvManager.getSelectServer() ?: error("No server selected")
        val config = MmkvManager.decodeServerConfig(guid) ?: error("Failed to decode server config")

        LogUtil.i(AppConfig.TAG, "StartCore-Manager: Starting core loop for ${config.remarks}")
        val result = CoreConfigManager.getV2rayConfig(service, guid)
        LogUtil.d(AppConfig.TAG, result.content)
        if (!result.status) {
            error(result.errorMessage.ifBlank { "Failed to get V2Ray config" })
        }

        currentConfig = config
        var tunFd = vpnInterface?.fd ?: 0
        val dialerMode = BrowserDialerMode.from(config.browserDialerMode)
        val dialerAddr = if (dialerMode != null) {
            "127.0.0.1:${Utils.findRandomFreePort()}"
        } else {
            ""
        }
        if (SettingsManager.isUsingHevTun()) {
            tunFd = 0
        }

        NotificationManager.showNotification(currentConfig)
        if (dialerAddr.isNotNullEmpty()) {
            CoreNativeManager.reconcileBrowserDialer(dialerAddr)
        }
        try {
            coreController.startLoop(result.content, tunFd)

            if (!isRunning()) {
                error("Core failed to start")
            }
            // Opt in to Bray-Core's mobile fast-fail timeouts for this core run. The
            // NetworkMonitor callback below notifies the core again on every network change.
            CoreNativeManager.notifyNetworkChanged()
            TrafficStatsManager.startServiceTracking()

            if (browserDialer != null) {
                browserDialer!!.stop()
                browserDialer = null
            }
            when (dialerMode) {
                BrowserDialerMode.OKHTTP -> {
                    browserDialer = DialerNativeService()
                    browserDialer!!.start(service, dialerAddr)
                }

                BrowserDialerMode.WEBVIEW -> {
                    browserDialer = DialerWebviewService()
                    browserDialer!!.start(service, dialerAddr)
                }

                else -> {}
            }

            if (!isReload && notifyStartSuccess) {
                MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_SUCCESS, "")
            }
            verifyTlsPin(service, guid, config)
            NotificationManager.startSpeedNotification()
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core started successfully")
        } catch (e: Exception) {
            // A failure after startLoop must not leave a half-started native core or dialer behind.
            if (isRunning()) {
                try {
                    coreController.stopLoop()
                } catch (stopError: Exception) {
                    LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to roll back core", stopError)
                }
            }
            throw e
        }
    }

    /**
     * Probes the selected server with its configured TLS certificate pin after start.
     * Only a confirmed mismatch is surfaced to the UI; network failures stay silent so
     * this diagnostic never misreports a temporary outage as a broken pin.
     */
    private fun verifyTlsPin(service: Service, guid: String, config: ProfileItem) {
        if (config.pinnedCA256.isNullOrBlank()) return
        coreOpScope.launch {
            delay(1500L)
            if (MmkvManager.getSelectServer() != guid || !isRunning()) return@launch
            val check = CertificateFingerprintManager.checkPin(config)
            if (check is CertificateFingerprintManager.CertPinCheck.Mismatch) {
                if (MmkvManager.getSelectServer() != guid || !isRunning()) return@launch
                LogUtil.w(AppConfig.TAG, "StartCore-Manager: TLS pin mismatch for ${config.remarks}")
                MessageHelper.sendMsg2UI(
                    service,
                    AppConfig.MSG_STATE_CERT_PIN_MISMATCH,
                    CertPinMismatch(guid, check.pinned, check.actual, config.sni),
                )
            }
        }
    }

    /**
     * Stops the V2Ray core service.
     * Unregisters broadcast receivers, stops notifications, and shuts down plugins.
     * @return True if the core was stopped successfully, false otherwise.
     */
    fun stopCoreLoop(): Boolean {
        // Stop accepting network/measurement work immediately; queued native cleanup runs
        // after any already accepted lifecycle operation on the serial lane.
        connectionTestScope.coroutineContext.cancelChildren()
        networkMonitor?.unregister()
        networkMonitor = null

        return try {
            val future = submitLifecycle { stopCoreLoopLocked() }
            stopJob = coreOpScope.launch {
                try {
                    future.get()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "StartCore-Manager: Stop task failed", e)
                }
            }
            true
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to schedule stop", e)
            false
        }
    }

    /** Runs only on [lifecycleExecutor]. Always releases resources even if the service ref is gone. */
    private fun stopCoreLoopLocked(): Boolean {
        val service = getService()

        TrafficStatsManager.stopServiceTracking()
        networkMonitor?.unregister()
        networkMonitor = null

        try {
            nativeCallLock.withLock {
                if (isRunning()) {
                    try {
                        coreController.stopLoop()
                    } catch (e: Exception) {
                        LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to stop V2Ray loop", e)
                    }
                }
                stopDialerLocked()
            }
        } finally {
            currentVpnInterface = null

            if (service != null) {
                MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_STOP_SUCCESS, "")
            }
            NotificationManager.cancelNotification()

            if (receiverRegistered && service != null) {
                try {
                    service.unregisterReceiver(mMsgReceive)
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to unregister receiver", e)
                }
            }
            receiverRegistered = false
        }
        return true
    }

    /** Best-effort rollback for a start or reload that threw after touching native state. */
    private fun rollbackFailedStart(service: Service?) {
        connectionTestScope.coroutineContext.cancelChildren()
        TrafficStatsManager.stopServiceTracking()
        networkMonitor?.unregister()
        networkMonitor = null
        try {
            nativeCallLock.withLock {
                if (isRunning()) {
                    try {
                        coreController.stopLoop()
                    } catch (e: Exception) {
                        LogUtil.e(AppConfig.TAG, "StartCore-Manager: Rollback stop failed", e)
                    }
                }
                stopDialerLocked()
            }
        } finally {
            currentVpnInterface = null
            NotificationManager.cancelNotification()
            if (receiverRegistered && service != null) {
                try {
                    service.unregisterReceiver(mMsgReceive)
                } catch (e: Exception) {
                    LogUtil.w(AppConfig.TAG, "StartCore-Manager: Failed to unregister receiver during rollback", e)
                }
            }
            receiverRegistered = false
        }
    }

    /** Caller holds [nativeCallLock]. */
    private fun stopDialerLocked() {
        CoreNativeManager.reconcileBrowserDialer("")
        if (browserDialer != null) {
            try {
                browserDialer!!.stop()
            } catch (e: Exception) {
                LogUtil.w(AppConfig.TAG, "StartCore-Manager: Failed to stop browser dialer", e)
            }
            browserDialer = null
        }
    }

    /**
     * Waits for the teardown started by [stopCoreLoop] to finish, so callers that have to act on a
     * stopped core no longer guess with a fixed sleep.
     *
     * @param timeoutMs upper bound for the wait; the core is reported as stopped when the Go side
     *   is no longer running.
     * @return True when the core is stopped, false when the wait timed out with it still running.
     */
    suspend fun awaitCoreStopped(timeoutMs: Long = CORE_STOP_TIMEOUT_MS): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        stopJob?.let { job ->
            withTimeoutOrNull(timeoutMs) { job.join() }
        }
        // A stop that was never started leaves the flag to the Go side, so poll the last bit out.
        while (isRunning() && SystemClock.elapsedRealtime() < deadline) {
            delay(CORE_STOP_POLL_INTERVAL_MS)
        }

        if (!isRunning()) return true

        LogUtil.w(AppConfig.TAG, "StartCore-Manager: Core still running after ${timeoutMs}ms")
        return false
    }

    /**
     * Blocking [awaitCoreStopped] for the service teardown, which has to close the tun descriptor
     * only after the core released it. Bounded, so a stuck core cannot hold the teardown open.
     */
    fun awaitCoreStoppedBlocking(timeoutMs: Long = SERVICE_TEARDOWN_BLOCK_MS): Boolean =
        runBlocking { awaitCoreStopped(timeoutMs) }

    /**
     * Subscribes to upstream network changes for whichever run mode is active.
     * All three services share this manager, so the tunnel recovers from a handover in proxy only
     * and root mode as well, not just behind the VPN interface.
     */
    private fun startNetworkMonitor(service: Service) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        if (networkMonitor != null) return

        val connectivity = service.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        networkMonitor = NetworkMonitor(
            connectivity = connectivity,
            onUnderlyingNetworksChanged = { networks -> serviceControl?.get()?.setUnderlyingNetworks(networks) },
            onHandover = { reloadCore() },
            onNetworkChanged = { nativeCallLock.withLock { CoreNativeManager.notifyNetworkChanged() } },
        ).also { it.register() }
    }

    /**
     * Restarts the core in place after the upstream network changed: the service, the notification
     * and the VPN interface all stay up, so nothing of this is visible.
     *
     * The config is rebuilt on purpose, outbound server domains are resolved while building it and
     * an address resolved on a network that is gone can be unusable on the new one.
     *
     * @return True if the core is running again.
     */
    private fun reloadCore(): Boolean {
        return try {
            submitLifecycle { reloadCoreLocked() }
                .awaitLifecycleResult("reload") { false }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to schedule reload", e)
            false
        }
    }

    /** Serialized on [lifecycleExecutor]; never runs concurrently with start/stop. */
    private fun reloadCoreLocked(): Boolean {
        if (isReloading) return false
        val service = getService() ?: return false
        if (!isRunning()) return false

        isReloading = true
        return try {
            val tunFd = currentVpnInterface

            connectionTestScope.coroutineContext.cancelChildren()
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core reload start...")

            nativeCallLock.withLock {
                coreController.stopLoop()
                launchCoreLocked(service, tunFd, isReload = true, notifyStartSuccess = true)
            }

            LogUtil.i(AppConfig.TAG, "StartCore-Manager: Core reload finished")
            true
        } catch (e: Exception) {
            val message = e.message?.takeUnless { it.isBlank() } ?: e.javaClass.simpleName
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to reload core: $message", e)
            rollbackFailedStart(service)
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_STATE_START_FAILURE, message)
            false
        } finally {
            isReloading = false
        }
    }

    /**
     * Queries and resets all outbound traffic counters in one core call.
     * Go side format: tag,direction,value;tag,direction,value;
     */
    fun queryAllOutboundTrafficStats(): List<OutboundTrafficStat> {
        // The stats manager is gone once the core stops, querying it then reaches into freed state.
        if (!isRunning()) return emptyList()

        // Re-check under the same lock that serializes native stop/reload. A concurrent
        // teardown can no longer free the Go stats manager between the check and the call.
        val payload = nativeCallLock.withLock {
            if (!isRunning()) return@withLock null
            coreController.queryAllOutboundTrafficStats()
        } ?: return emptyList()

        val result = ArrayList<OutboundTrafficStat>()

        payload.split(';').forEach { entry ->
            if (entry.isBlank()) return@forEach

            val parts = entry.split(',', limit = 3)
            if (parts.size != 3) return@forEach

            val value = parts[2].toLongOrNull() ?: return@forEach

            result.add(
                OutboundTrafficStat(
                    tag = parts[0],
                    direction = parts[1],
                    value = value,
                )
            )
        }
//        LogUtil.d(AppConfig.TAG, "Queried outbound traffic stats: $result")
        return result
    }

    /**
     * Measures the connection delay for the current V2Ray configuration.
     * Tests with primary URL first, then falls back to alternative URL if needed.
     * Also fetches remote IP information if the delay test was successful.
     */
    private fun measureV2rayDelay(requestId: String) {
        val service = getService() ?: return
        if (!isRunning() || isReloading) {
            MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
            return
        }

        connectionTestScope.coroutineContext.cancelChildren()
        connectionTestScope.launch {
            var time = -1L
            var errorStr = ""

            val primary = try {
                measureDelayLocked(useBackupUrl = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to measure delay", e)
                errorStr = e.message?.substringAfter("\":").orEmpty()
                -1L
            }
            if (primary == null) {
                MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
                return@launch
            }
            time = primary
            if (time == -1L) {
                ensureActive()
                val backup = try {
                    measureDelayLocked(useBackupUrl = true)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "StartCore-Manager: Failed to measure delay", e)
                    errorStr = e.message?.substringAfter("\":").orEmpty()
                    -1L
                }
                if (backup == null) {
                    MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
                    return@launch
                }
                time = backup
            }

            ensureActive()
            val initialResult = ConnectionTestResult(
                delayMillis = time,
                errorMessage = errorStr,
                country = null,
                ipAddress = null,
            )
            withContext(Dispatchers.Main.immediate) {
                if (isRunning()) {
                    MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_RESULT, initialResult, requestId)
                } else {
                    MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
                    return@withContext
                }
            }

            if (time >= 0) {
                val endpoint = SpeedtestManager.getRemoteIPInfo()
                if (endpoint != null && (endpoint.country != null || endpoint.ipAddress != null)) {
                    ensureActive()
                    val fullResult = ConnectionTestResult(
                        delayMillis = time,
                        errorMessage = errorStr,
                        country = endpoint.country,
                        ipAddress = endpoint.ipAddress,
                    )
                    withContext(Dispatchers.Main.immediate) {
                        if (isRunning()) {
                            MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_RESULT, fullResult, requestId)
                        }
                    }
                }
            }
        }.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                MessageHelper.sendMsg2UI(service, AppConfig.MSG_MEASURE_DELAY_CANCEL, "", requestId)
            }
        }
    }

    /**
     * Gets the current service instance.
     * @return The current service instance, or null if not available.
     */
    private fun getService(): Service? {
        return serviceControl?.get()?.getService()
    }

    /**
     * Returns null when no live core is available. Holding [nativeCallLock] across both
     * checks and the native call prevents teardown from freeing the core mid-measurement.
     */
    private fun measureDelayLocked(useBackupUrl: Boolean): Long? {
        return nativeCallLock.withLock {
            if (!isRunning() || isReloading) return@withLock null
            coreController.measureDelay(SettingsManager.getDelayTestUrl(useBackupUrl))
        }
    }

    private fun <T> submitLifecycle(block: () -> T): CompletableFuture<T> {
        return CompletableFuture.supplyAsync(block, lifecycleExecutor)
    }

    private fun <T> CompletableFuture<T>.awaitLifecycleResult(operation: String, fallback: () -> T): T {
        return try {
            get()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: Interrupted waiting for $operation", e)
            fallback()
        } catch (e: Exception) {
            val cause = (e as? java.util.concurrent.ExecutionException)?.cause ?: e
            LogUtil.e(AppConfig.TAG, "StartCore-Manager: $operation failed: ${cause.message}", cause)
            fallback()
        }
    }

    /**
     * Core callback handler implementation for handling V2Ray core events.
     * Handles startup, shutdown, socket protection, and status emission.
     */
    private class CoreCallback : CoreCallbackHandler {
        /**
         * Called when V2Ray core starts up.
         * @return 0 for success, any other value for failure.
         */
        override fun startup(): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback startup")
            return 0
        }

        /**
         * Called when V2Ray core shuts down.
         * @return 0 for success, any other value for failure.
         */
        override fun shutdown(): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback shutdown")
            return 0
        }

        /**
         * Called when V2Ray core emits status information.
         * @param l Status code.
         * @param s Status message.
         * @return Always returns 0.
         */
        override fun onEmitStatus(l: Long, s: String?): Long {
            LogUtil.i(AppConfig.TAG, "StartCore-Manager: CoreCallback onEmitStatus $s")
            return 0
        }
    }

    /**
     * Process finder implementation for Xray core.
     * Uses ConnectivityManager to find the owning UID of a connection based on network parameters.
     */
    private class XrayProcessFinder(context: Context) : ProcessFinder {
        private val cm: ConnectivityManager? = context.getSystemService(ConnectivityManager::class.java)

        override fun findProcessByConnection(network: String, srcIP: String, srcPort: Long, destIP: String, destPort: Long): Long {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return -1L
            if (cm == null) return -1L
            val proto = when (network) {
                "tcp" -> OsConstants.IPPROTO_TCP
                "udp" -> OsConstants.IPPROTO_UDP
                else -> return -1L
            }

            if (destIP.isBlank() || destPort == 0L) {
                LogUtil.d(AppConfig.TAG, "ProcessFinder: Find $network connection from $srcIP:$srcPort to :$destPort, (no dest)")
                return -1L
            }

            return try {
                val uid = cm.getConnectionOwnerUid(
                    proto,
                    InetSocketAddress(srcIP, srcPort.toInt()),
                    InetSocketAddress(destIP, destPort.toInt())
                ).toLong()
                LogUtil.d(AppConfig.TAG, "ProcessFinder: Find $network connection from $srcIP:$srcPort to $destIP:$destPort, uid=$uid")
                //LogUtil.d(AppConfig.TAG, "ProcessFinder: Find $network connection from $srcIP:$srcPort to $destIP:$destPort, uid=$uid,${PackageUidResolver.uidToPackageName(uid.toString())}")

                uid
            } catch (_: Exception) {
                -1L
            }
        }
    }

    /**
     * Broadcast receiver for handling messages sent to the service.
     * Handles registration, service control, and screen events.
     */
    private class ReceiveMessageHandler : BroadcastReceiver() {
        /**
         * Handles received broadcast messages.
         * Processes service control messages and screen state changes.
         * @param ctx The context in which the receiver is running.
         * @param intent The intent being received.
         */
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val serviceControl = serviceControl?.get() ?: return
            when (intent?.getIntExtra("key", 0)) {
                AppConfig.MSG_REGISTER_CLIENT -> {
                    if (isRunning()) {
                        MessageHelper.sendMsg2UI(serviceControl.getService(), AppConfig.MSG_STATE_RUNNING, "")
                    } else {
                        MessageHelper.sendMsg2UI(serviceControl.getService(), AppConfig.MSG_STATE_NOT_RUNNING, "")
                    }
                }

                AppConfig.MSG_UNREGISTER_CLIENT -> {
                    // nothing to do
                }

                AppConfig.MSG_STATE_START -> {
                    // nothing to do
                }

                AppConfig.MSG_STATE_STOP -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Stop service")
                    serviceControl.stopService()
                }

                AppConfig.MSG_STATE_RESTART -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Restart service")
                    // The UI and daemon run in separate processes, so acknowledge the active
                    // daemon before stopping it instead of relying on possibly stale UI state.
                    if (isOrderedBroadcast) resultCode = Activity.RESULT_OK

                    val pendingResult = goAsync()
                    coreOpScope.launch {
                        try {
                            serviceControl.stopService()
                            // Wait for the old daemon to release its port before the new one binds it,
                            // instead of sleeping a fixed 500ms and hoping the teardown won the race.
                            awaitCoreStopped()
                            LauncherManager.startService(serviceControl.getService())
                        } finally {
                            pendingResult.finish()
                        }
                    }
                }

                AppConfig.MSG_MEASURE_DELAY -> {
                    if (isOrderedBroadcast) resultCode = Activity.RESULT_OK
                    measureV2rayDelay(intent.getStringExtra("content").orEmpty())
                }
            }

            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Screen off")
                    NotificationManager.stopSpeedNotification()
                }

                Intent.ACTION_SCREEN_ON -> {
                    LogUtil.i(AppConfig.TAG, "StartCore-Manager: Screen on")
                    NotificationManager.startSpeedNotification()
                }
            }
        }
    }
}
