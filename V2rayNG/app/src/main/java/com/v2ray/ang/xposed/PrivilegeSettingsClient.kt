package com.v2ray.ang.xposed

import android.content.Context
import android.os.RemoteException
import com.v2ray.ang.AppConfig
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.xposed.PrivilegeSettingsClient.ModuleStatus
import com.v2ray.ang.xposed.PrivilegeSettingsClient.Probe
import com.v2ray.ang.xposed.PrivilegeSettingsClient.ProbeResult
import com.v2ray.ang.xposed.ipc.PackageEntry
import com.v2ray.ang.xposed.ipc.ParceledListSlice
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Canonical update payload; equal requests have identical wire-visible content. */
internal data class PrivilegeSyncRequest(
    val enabled: Boolean,
    val packages: List<String>,
    val renameEnabled: Boolean,
    val prefix: String,
    val hideSelfPackage: Boolean,
) {
    fun normalized(): PrivilegeSyncRequest = of(
        enabled = enabled,
        packages = packages,
        renameEnabled = renameEnabled,
        prefix = prefix,
        hideSelfPackage = hideSelfPackage,
    )

    companion object {
        fun of(
            enabled: Boolean,
            packages: Collection<String>,
            renameEnabled: Boolean,
            prefix: String,
            hideSelfPackage: Boolean,
        ): PrivilegeSyncRequest = PrivilegeSyncRequest(
            enabled = enabled,
            packages = packages.asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .sorted()
                .toList(),
            renameEnabled = renameEnabled,
            prefix = PrivilegeSettingsConfig.normalizePrefix(prefix),
            hideSelfPackage = hideSelfPackage,
        )
    }
}

internal interface PrivilegeSettingsTransport {
    fun probe(): Probe

    /**
     * @return null when the update transaction was accepted; otherwise the
     * failure probe that should become the latest effective state.
     */
    fun update(request: PrivilegeSyncRequest): Probe?
}

/**
 * Pure state/ordering core for the Android client.
 *
 * All transport calls are serialized. A successful update publishes an active
 * effective state (unless a probe already proved the IPC hook is loaded but
 * inactive), and repeated identical updates within the monotonic TTL reuse that
 * result without another Binder call. An explicit refresh always probes.
 */
internal class PrivilegeSettingsClientCoordinator(
    private val transport: PrivilegeSettingsTransport,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val dedupeWindowMs: Long = 1_500L,
) {
    private data class SuccessfulSync(val request: PrivilegeSyncRequest, val atMs: Long)

    private val lock = ReentrantLock(true)

    @Volatile
    private var latestProbe: Probe = Probe(ProbeResult.BINDER_UNAVAILABLE, detail = "not probed")

    private var lastSuccessfulSync: SuccessfulSync? = null

    fun lastProbe(): Probe = latestProbe

    fun refresh(): Probe = lock.withLock {
        val probe = callProbe { transport.probe() }
        latestProbe = probe
        if (probe.result != ProbeResult.ACTIVE) {
            lastSuccessfulSync = null
        }
        probe
    }

    fun sync(request: PrivilegeSyncRequest): Boolean = lock.withLock {
        val normalized = request.normalized()
        val now = clockMs()
        val recent = lastSuccessfulSync
        if (recent != null &&
            recent.request == normalized &&
            now >= recent.atMs &&
            now - recent.atMs < dedupeWindowMs
        ) {
            return true
        }

        val failure = callUpdate { transport.update(normalized) }
        if (failure == null) {
            lastSuccessfulSync = SuccessfulSync(normalized, now)
            publishSyncSuccess()
            true
        } else {
            lastSuccessfulSync = null
            latestProbe = failure
            false
        }
    }

    /** Publish a client-side error without allowing it to look like a successful sync. */
    fun recordError(probe: Probe) = lock.withLock {
        lastSuccessfulSync = null
        latestProbe = probe
        Unit
    }

    private fun publishSyncSuccess() {
        val previousStatus = latestProbe.status
        latestProbe = if (previousStatus != null && !previousStatus.active) {
            Probe(
                ProbeResult.HOOK_LOADED_INACTIVE,
                previousStatus,
                detail = "privilege settings synced; hook reported inactive",
            )
        } else {
            Probe(
                ProbeResult.ACTIVE,
                previousStatus?.takeIf { it.active },
                detail = "privilege settings synced",
            )
        }
    }

    private inline fun callProbe(block: () -> Probe): Probe {
        return try {
            block()
        } catch (t: Throwable) {
            transportFailure(t)
        }
    }

    private inline fun callUpdate(block: () -> Probe?): Probe? {
        return try {
            block()
        } catch (t: Throwable) {
            transportFailure(t)
        }
    }

    private fun transportFailure(t: Throwable): Probe = when (t) {
        is SecurityException -> Probe(ProbeResult.UNAUTHORIZED, detail = t.message)
        is RemoteException -> Probe(ProbeResult.ERROR, detail = t.message)
        else -> Probe(ProbeResult.ERROR, detail = t.message ?: t.javaClass.simpleName)
    }
}

/**
 * App-side bridge for LSPosed hidevpn:
 * - query module status via private IConnectivityManager transaction
 * - push privilege settings into system_server hooks
 *
 * Aligned with SFA HookStatusClient + PrivilegeSettingsClient design.
 */
object PrivilegeSettingsClient {
    private const val TAG = "PrivilegeSettingsClient"
    private const val SYNC_DEDUPE_WINDOW_MS = 1_500L
    private const val WORKER_NAME = "v2rayng-privilege-client"
    private const val DEFAULT_FLUSH_TIMEOUT_MS = 5_000L

    data class ModuleStatus(
        val active: Boolean,
        val lastPatchedAt: Long,
        val version: Int,
        val systemPid: Int,
    )

    enum class ProbeResult {
        ACTIVE,
        HOOK_LOADED_INACTIVE,
        TRANSACTION_UNHANDLED,
        UNAUTHORIZED,
        BINDER_UNAVAILABLE,
        ERROR,
    }

    data class Probe(
        val result: ProbeResult,
        val status: ModuleStatus? = null,
        val detail: String? = null,
    )

    @Volatile
    private var appContext: Context? = null

    private val workerThread = AtomicReference<Thread?>(null)
    private val warmupScheduled = AtomicBoolean(false)

    private val ioExecutor: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, WORKER_NAME).apply {
                isDaemon = true
                workerThread.set(this)
            }
        }
    }

    private val coordinator: PrivilegeSettingsClientCoordinator by lazy {
        PrivilegeSettingsClientCoordinator(
            transport = object : PrivilegeSettingsTransport {
                override fun probe(): Probe = probeModule()

                override fun update(request: PrivilegeSyncRequest): Probe? = updateModule(request)
            },
            dedupeWindowMs = SYNC_DEDUPE_WINDOW_MS,
        )
    }

    /**
     * Synchronous warm-up kept for API compatibility. Prefer [registerAsync]
     * from lifecycle callbacks so the main thread never waits on Binder.
     */
    fun register(context: Context) {
        appContext = context.applicationContext ?: context
        refresh()
        sync()
    }

    /**
     * Stores the application context and schedules a coalesced background
     * refresh + settings push. Returns immediately without invoking Binder.
     */
    fun registerAsync(context: Context) {
        appContext = context.applicationContext ?: context
        if (!warmupScheduled.compareAndSet(false, true)) return
        try {
            ioExecutor.execute {
                try {
                    coordinator.refresh()
                    coordinator.sync(readSyncRequestFromPrefs())
                } catch (t: Throwable) {
                    LogUtil.w(AppConfig.TAG, "$TAG: background warm-up failed: ${t.message}")
                } finally {
                    warmupScheduled.set(false)
                }
            }
        } catch (t: Throwable) {
            warmupScheduled.set(false)
            LogUtil.w(AppConfig.TAG, "$TAG: schedule warm-up failed: ${t.message}")
        }
    }

    fun lastProbe(): Probe = coordinator.lastProbe()

    /** Explicit probe; never deduplicated against recent settings updates. */
    fun refresh(): Probe = callOnWorker(
        onFailure = { t -> Probe(ProbeResult.ERROR, detail = t.message ?: t.javaClass.simpleName) },
    ) {
        coordinator.refresh()
    }

    /** Non-blocking explicit probe on the shared serial worker. */
    fun refreshAsync(): CompletableFuture<Probe> {
        return try {
            CompletableFuture.supplyAsync({
                try {
                    coordinator.refresh()
                } catch (t: Throwable) {
                    Probe(ProbeResult.ERROR, detail = t.message ?: t.javaClass.simpleName)
                }
            }, ioExecutor)
        } catch (t: Throwable) {
            LogUtil.w(AppConfig.TAG, "$TAG: schedule refresh failed: ${t.message}")
            CompletableFuture.completedFuture(
                Probe(ProbeResult.ERROR, detail = t.message ?: t.javaClass.simpleName),
            )
        }
    }

    fun isModuleActive(): Boolean {
        val probe = refresh()
        return probe.result == ProbeResult.ACTIVE ||
            (probe.status?.active == true)
    }

    /** Synchronous settings push kept for existing callers; safe to call off main. */
    fun sync(): Boolean = callOnWorker(
        onFailure = { t ->
            LogUtil.w(AppConfig.TAG, "$TAG: sync failed: ${t.message}")
            false
        },
    ) {
        coordinator.sync(readSyncRequestFromPrefs())
    }

    /** Non-blocking settings push on the shared serial worker. */
    fun syncAsync(): CompletableFuture<Boolean> {
        return try {
            CompletableFuture.supplyAsync({
                try {
                    coordinator.sync(readSyncRequestFromPrefs())
                } catch (t: Throwable) {
                    LogUtil.w(AppConfig.TAG, "$TAG: async sync failed: ${t.message}")
                    false
                }
            }, ioExecutor)
        } catch (t: Throwable) {
            LogUtil.w(AppConfig.TAG, "$TAG: schedule sync failed: ${t.message}")
            CompletableFuture.completedFuture(false)
        }
    }

    fun sync(
        enabled: Boolean,
        packages: Collection<String>,
        renameEnabled: Boolean,
        prefix: String,
        hideSelfPackage: Boolean = false,
    ): Boolean {
        val request = try {
            PrivilegeSyncRequest.of(
                enabled = enabled,
                packages = packages,
                renameEnabled = renameEnabled,
                prefix = prefix,
                hideSelfPackage = hideSelfPackage,
            )
        } catch (t: Throwable) {
            LogUtil.w(AppConfig.TAG, "$TAG: bad sync request: ${t.message}")
            return false
        }
        return callOnWorker(
            onFailure = { t ->
                LogUtil.w(AppConfig.TAG, "$TAG: sync failed: ${t.message}")
                false
            },
        ) {
            coordinator.sync(request)
        }
    }

    /**
     * Waits for all work submitted before this call to drain. Returns true
     * immediately when called from the worker (the current task cannot await itself).
     */
    fun flush(timeoutMs: Long = DEFAULT_FLUSH_TIMEOUT_MS): Boolean {
        if (Thread.currentThread() === workerThread.get()) return true
        return try {
            ioExecutor.submit { }.get(timeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            true
        } catch (_: TimeoutException) {
            false
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (_: Throwable) {
            false
        }
    }

    /** Alias of [flush] for tests and self-test callers. */
    fun awaitIdle(timeoutMs: Long = DEFAULT_FLUSH_TIMEOUT_MS): Boolean = flush(timeoutMs)

    private fun <T> callOnWorker(onFailure: (Throwable) -> T, block: () -> T): T {
        if (Thread.currentThread() === workerThread.get()) {
            return try {
                block()
            } catch (t: Throwable) {
                onFailure(t)
            }
        }
        val future = try {
            ioExecutor.submit(Callable { block() })
        } catch (t: Throwable) {
            return onFailure(t)
        }
        return try {
            future.get()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            onFailure(e)
        } catch (e: ExecutionException) {
            onFailure(e.cause ?: e)
        } catch (t: Throwable) {
            onFailure(t)
        }
    }

    private fun readSyncRequestFromPrefs(): PrivilegeSyncRequest {
        val enabled = MmkvManager.decodeSettingsBool(AppConfig.PREF_PRIVILEGE_HIDE_VPN, false)
        val packages = MmkvManager.decodeSettingsStringSet(AppConfig.PREF_PRIVILEGE_HIDE_VPN_APPS)
            ?.toList()
            .orEmpty()
        // Create-time iface rename is retired (compatibility issues). Always push rename=false.
        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_PRIVILEGE_IFACE_RENAME, false)) {
            MmkvManager.encodeSettings(AppConfig.PREF_PRIVILEGE_IFACE_RENAME, false)
        }
        val prefix = MmkvManager.decodeSettingsString(AppConfig.PREF_PRIVILEGE_IFACE_PREFIX, "wlan") ?: "wlan"
        val hideSelf = MmkvManager.decodeSettingsBool(AppConfig.PREF_PRIVILEGE_HIDE_SELF_PACKAGE, false)
        return PrivilegeSyncRequest.of(
            enabled = enabled,
            packages = packages,
            renameEnabled = false,
            prefix = prefix,
            hideSelfPackage = hideSelf,
        )
    }

    /**
     * Performs the update transaction on the serial worker.
     * @return null on success, otherwise a probe describing the failure.
     */
    private fun updateModule(request: PrivilegeSyncRequest): Probe? {
        return try {
            val binder = ConnectivityBinderUtils.getBinder(appContext) ?: run {
                LogUtil.w(AppConfig.TAG, "$TAG: connectivity binder null")
                return Probe(ProbeResult.BINDER_UNAVAILABLE, detail = "binder null on sync")
            }
            ConnectivityBinderUtils.withParcel { data, reply ->
                data.writeInterfaceToken(HookStatusKeys.DESCRIPTOR)
                data.writeInt(if (request.enabled) 1 else 0)
                val entries = request.packages.map { PackageEntry(it) }
                ParceledListSlice(entries).writeToParcel(data, 0)
                data.writeInt(if (request.renameEnabled) 1 else 0)
                data.writeString(request.prefix)
                data.writeInt(if (request.hideSelfPackage) 1 else 0)
                val ok = binder.transact(
                    HookStatusKeys.TRANSACTION_UPDATE_PRIVILEGE_SETTINGS,
                    data,
                    reply,
                    0,
                )
                reply.readException()
                if (!ok) {
                    LogUtil.w(AppConfig.TAG, "$TAG: update transaction not handled (module inactive?)")
                    return@withParcel Probe(ProbeResult.TRANSACTION_UNHANDLED, detail = "update not handled")
                }
                LogUtil.i(
                    AppConfig.TAG,
                    "$TAG: synced enabled=${request.enabled} apps=${request.packages.size} " +
                        "rename=${request.renameEnabled} prefix=${request.prefix} " +
                        "hideSelf=${request.hideSelfPackage}",
                )
                null
            }
        } catch (e: SecurityException) {
            LogUtil.w(AppConfig.TAG, "$TAG: sync unauthorized: ${e.message}")
            Probe(ProbeResult.UNAUTHORIZED, detail = e.message)
        } catch (e: RemoteException) {
            LogUtil.w(AppConfig.TAG, "$TAG: sync remote: ${e.message}")
            Probe(ProbeResult.ERROR, detail = e.message)
        } catch (e: Throwable) {
            LogUtil.w(AppConfig.TAG, "$TAG: sync failed: ${e.message}")
            Probe(ProbeResult.ERROR, detail = e.message)
        }
    }

    private fun probeModule(): Probe {
        return try {
            val binder = ConnectivityBinderUtils.getBinder(appContext)
                ?: return Probe(ProbeResult.BINDER_UNAVAILABLE, detail = "connectivity binder null")
            ConnectivityBinderUtils.withParcel { data, reply ->
                data.writeInterfaceToken(HookStatusKeys.DESCRIPTOR)
                val ok = binder.transact(HookStatusKeys.TRANSACTION_STATUS, data, reply, 0)
                if (!ok) {
                    LogUtil.w(AppConfig.TAG, "$TAG: status transaction not handled")
                    return@withParcel Probe(
                        ProbeResult.TRANSACTION_UNHANDLED,
                        detail = "status code not handled; check LSPosed scope=system/android and reboot",
                    )
                }
                reply.readException()
                val status = ModuleStatus(
                    active = reply.readInt() != 0,
                    lastPatchedAt = reply.readLong(),
                    version = reply.readInt(),
                    systemPid = reply.readInt(),
                )
                LogUtil.i(
                    AppConfig.TAG,
                    "$TAG: status active=${status.active} ver=${status.version} pid=${status.systemPid} patched=${status.lastPatchedAt}",
                )
                if (status.active) {
                    Probe(ProbeResult.ACTIVE, status)
                } else {
                    // Hook path answered us, so system_server injection works; hide hooks may still be pending.
                    Probe(ProbeResult.HOOK_LOADED_INACTIVE, status, detail = "hooks loaded but active flag false")
                }
            }
        } catch (e: SecurityException) {
            LogUtil.w(AppConfig.TAG, "$TAG: status unauthorized: ${e.message}")
            Probe(ProbeResult.UNAUTHORIZED, detail = e.message)
        } catch (e: RemoteException) {
            LogUtil.w(AppConfig.TAG, "$TAG: status remote: ${e.message}")
            Probe(ProbeResult.ERROR, detail = e.message)
        } catch (e: Throwable) {
            LogUtil.w(AppConfig.TAG, "$TAG: status failed: ${e.message}")
            Probe(ProbeResult.ERROR, detail = e.message)
        }
    }
}
