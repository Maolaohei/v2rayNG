package com.v2ray.ang.service

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.v2ray.ang.AppConfig
import com.v2ray.ang.extension.delay
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Pure decision logic for the upstream network callbacks.
 *
 * Connectivity callbacks can arrive out of order during make-before-break handovers:
 * the new network may be available before the old one is reported lost. Only the
 * currently selected upstream is allowed to mutate state, so a late loss of the old
 * network cannot erase the new one.
 */
internal data class NetworkTransition<T>(
    val applyUnderlying: Boolean = false,
    val underlying: T? = null,
    val notifyCore: Boolean = false,
    val scheduleHandover: Boolean = false,
    val cancelHandover: Boolean = false,
)

internal class NetworkMonitorState<T> {
    private var upstream: T? = null
    private var recoveringAfterLoss = false

    fun current(): T? = upstream

    fun onAvailable(network: T): NetworkTransition<T> {
        val previous = upstream
        if (previous == network) return NetworkTransition()
        upstream = network
        val needsHandover = previous != null || recoveringAfterLoss
        recoveringAfterLoss = false
        return NetworkTransition(
            applyUnderlying = true,
            underlying = network,
            notifyCore = true,
            scheduleHandover = needsHandover,
            cancelHandover = needsHandover,
        )
    }

    fun onCapabilitiesChanged(network: T): NetworkTransition<T> {
        if (upstream != network) return NetworkTransition()
        return NetworkTransition(applyUnderlying = true, underlying = network)
    }

    fun onLost(network: T): NetworkTransition<T> {
        // A stale loss (typically the old Wi-Fi/cellular network after handover) is ignored.
        if (upstream != network) return NetworkTransition()
        upstream = null
        recoveringAfterLoss = true
        return NetworkTransition(
            applyUnderlying = true,
            underlying = null,
            notifyCore = true,
            cancelHandover = true,
        )
    }

    fun reset() {
        upstream = null
        recoveringAfterLoss = false
    }
}

/**
 * Watches the network that carries the tunnel and reports topology changes.
 *
 * Cellular -> Wi-Fi is a make-before-break handover: the new network is announced while the old one
 * is still connected. [NetworkMonitorState] filters stale callbacks; this class only applies the
 * resulting transition. Handover callbacks run on one serial IO lane so a slow reload can never
 * overlap another reload, and only the newest debounced request survives.
 *
 * Only used from Android P and above, see CoreServiceManager.startNetworkMonitor().
 * [onHandover] is invoked on a background thread after the debounce window and may block.
 * [onNetworkChanged] is invoked immediately from the NetworkCallback so the core can
 * drop connections and cached DNS state that belong to the previous network.
 */
class NetworkMonitor(
    private val connectivity: ConnectivityManager,
    private val onUnderlyingNetworksChanged: (Array<Network>?) -> Unit,
    private val onHandover: () -> Unit,
    private val onNetworkChanged: () -> Unit = {},
    private val handoverDelayMs: Long = HANDOVER_DEBOUNCE_MS,
) {
    private companion object {
        const val HANDOVER_DEBOUNCE_MS = 1000L
    }

    private val lock = Any()
    private val state = NetworkMonitorState<Network>()
    private var handoverJob: Job? = null
    private var registered = false

    @OptIn(ExperimentalCoroutinesApi::class)
    private val handoverScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO.limitedParallelism(1)
    )

    /**
     * Unfortunately registerDefaultNetworkCallback is going to return our VPN interface:
     * https://android.googlesource.com/platform/frameworks/base/+/dda156ab0c5d66ad82bdcf76cda07cbc0a9c8a2e
     *
     * This makes doing a requestNetwork with REQUEST necessary so that we don't get ALL possible networks that
     * satisfies default network capabilities but only THE default network. Unfortunately we need to have
     * android.permission.CHANGE_NETWORK_STATE to be able to call requestNetwork.
     *
     * Source: https://android.googlesource.com/platform/frameworks/base/+/2df4c7d/services/core/java/com/android/server/ConnectivityService.java#887
     */
    private val request by lazy {
        NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            .build()
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val transition = synchronized(lock) {
                if (!registered) return
                state.onAvailable(network)
            }
            apply(transition, network)
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val transition = synchronized(lock) {
                if (!registered) return
                state.onCapabilitiesChanged(network)
            }
            apply(transition, network)
        }

        override fun onLost(network: Network) {
            val transition = synchronized(lock) {
                if (!registered) return
                state.onLost(network).also {
                    if (it.cancelHandover) cancelHandoverLocked()
                }
            }
            apply(transition, network)
        }
    }

    private fun apply(transition: NetworkTransition<Network>, source: Network) {
        if (!transition.applyUnderlying) return
        try {
            onUnderlyingNetworksChanged(transition.underlying?.let { arrayOf(it) })
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "NetworkMonitor: Failed to update underlying networks", e)
        }
        if (transition.notifyCore) notifyNetworkChanged()
        if (transition.scheduleHandover) scheduleHandover(source)
    }

    /**
     * Starts watching. Safe to call more than once, only the first call registers.
     */
    fun register() {
        synchronized(lock) {
            if (registered) return
            state.reset()
            // Publish registration before calling the framework: a callback may arrive
            // before requestNetwork() returns on some implementations.
            registered = true
            try {
                connectivity.requestNetwork(request, callback)
            } catch (e: Exception) {
                registered = false
                state.reset()
                LogUtil.e(AppConfig.TAG, "NetworkMonitor: Failed to request network", e)
            }
        }
    }

    /**
     * Stops watching and drops the tracked state. Safe to call more than once.
     * Callbacks already queued by the framework are ignored after [registered] is cleared.
     */
    fun unregister() {
        val wasRegistered: Boolean
        synchronized(lock) {
            wasRegistered = registered
            registered = false
            state.reset()
            cancelHandoverLocked()
        }
        if (!wasRegistered) return
        try {
            connectivity.unregisterNetworkCallback(callback)
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "NetworkMonitor: Failed to unregister callback", e)
        }
    }

    private fun cancelHandoverLocked() {
        handoverJob?.cancel()
        handoverJob = null
    }

    private fun scheduleHandover(network: Network) {
        LogUtil.i(AppConfig.TAG, "NetworkMonitor: Upstream is now $network")
        synchronized(lock) {
            if (!registered) return
            cancelHandoverLocked()
            handoverJob = handoverScope.launch {
                try {
                    delay(handoverDelayMs)
                    val stillCurrent = synchronized(lock) {
                        registered && state.current() == network
                    }
                    if (!stillCurrent) return@launch
                    onHandover()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "NetworkMonitor: Failed to handle upstream change", e)
                }
            }
        }
    }

    private fun notifyNetworkChanged() {
        try {
            onNetworkChanged()
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "NetworkMonitor: Failed to notify core of network change", e)
        }
    }
}
