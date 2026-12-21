package com.v2ray.ang.root

import android.content.Context
import com.v2ray.ang.AppConfig
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch


object RootLanSharing {

    private val stateLock = Any()
    @Volatile
    private var active = false
    @OptIn(ExperimentalCoroutinesApi::class)
    private val serialDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + serialDispatcher)
    private var lanShareJob: Job? = null

    /**
     * Optional root feature: share the proxy with tethered LAN/USB clients while the
     * device itself stays on the VpnService. Runs a dedicated client hev-socks5-tunnel
     * on a serial IO lane so root probes and su calls never block the main thread.
     * The actual root state is probed here even if the UI process has not cached it.
     */
    fun startClientSharing(context: Context): Boolean {
        if (!MmkvManager.decodeSettingsBool(AppConfig.PREF_ROOT_LAN_SHARING)) return true
        val appContext = context.applicationContext
        synchronized(stateLock) {
            if (active) return true
            active = true
            lanShareJob = scope.launch {
                try {
                    // Force a fresh probe for every sharing session; a previous timeout or a
                    // stale cache from before the root daemon became ready must not stick.
                    val rootAvailable = RootManager.refresh()
                    if (!rootAvailable) {
                        LogUtil.w(AppConfig.TAG, "RootLanSharing: root unavailable, sharing skipped")
                        return@launch
                    }
                    if (!active) return@launch
                    if (!RootProxyManager.startClientSharing(appContext)) {
                        LogUtil.e(AppConfig.TAG, "RootLanSharing: LAN sharing setup failed")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "RootLanSharing: LAN sharing setup failed", e)
                }
            }
        }
        return true
    }

    /**
     * Request removal of LAN/tethering rules. This never blocks the caller (it may be the
     * main thread). Work is queued after any in-flight setup on the same serial lane, so a
     * late setup can never reinstall orphan rules after teardown.
     */
    fun stopClientSharing(context: Context) {
        val appContext = context.applicationContext
        synchronized(stateLock) {
            if (!active) return
            active = false
            lanShareJob = null
        }
        scope.launch {
            try {
                RootProxyManager.stop(appContext)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "RootLanSharing: failed to remove sharing rules", e)
            }
        }
    }
}
