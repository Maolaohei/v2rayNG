package com.v2ray.ang.xposed.hooks.hidevpn

import android.net.NetworkCapabilities
import android.os.Build
import android.os.Parcel
import android.os.Process
import com.v2ray.ang.xposed.HookErrorStore
import com.v2ray.ang.xposed.HookStatusStore
import com.v2ray.ang.xposed.VpnHideContext
import com.v2ray.ang.xposed.VpnSanitizer
import com.v2ray.ang.xposed.hooks.SafeMethodHook
import com.v2ray.ang.xposed.hooks.XHook
import com.v2ray.ang.xposed.hooks.XposedApi
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Pure decision for whether sanitization can change a capability parcel.
 * Avoids copying/parceling unchanged capabilities on the writeToParcel hot path.
 */
internal object NetworkCapabilitiesChangePlan {
    fun requiresSanitization(
        hasVpnTransport: Boolean,
        hasNotVpnCapability: Boolean,
        hasVpnTransportInfo: Boolean,
        hasUnderlyingNetworks: Boolean,
        ownerUid: Int?,
        invalidOwnerUid: Int = -1,
    ): Boolean {
        if (hasVpnTransport) return true
        if (!hasNotVpnCapability) return true
        if (hasVpnTransportInfo) return true
        if (hasUnderlyingNetworks) return true
        return ownerUid != null && ownerUid != invalidOwnerUid
    }

    fun isVpnTransportInfo(info: Any?): Boolean =
        info != null && info.javaClass.name.contains("VpnTransportInfo")
}

class HookNetworkCapabilitiesWriteToParcel : XHook {
    private companion object {
        private const val SOURCE = "HookNCWriteToParcel"
    }

    /** Resolved at most once; failures are cached as well so hot calls don't repeat reflection lookup. */
    private class ReflectionHandles {
        val sdkInt: Int = Build.VERSION.SDK_INT
        val copyCtor: Constructor<*> = if (sdkInt >= Build.VERSION_CODES.S) {
            NetworkCapabilities::class.java.getDeclaredConstructor(
                NetworkCapabilities::class.java,
                Long::class.javaPrimitiveType,
            ).apply { isAccessible = true }
        } else {
            NetworkCapabilities::class.java.getDeclaredConstructor(
                NetworkCapabilities::class.java,
            ).apply { isAccessible = true }
        }
        val removeTransportTypeMethod: Method =
            NetworkCapabilities::class.java.getMethod("removeTransportType", Int::class.javaPrimitiveType)
        val addCapabilityMethod: Method =
            NetworkCapabilities::class.java.getMethod("addCapability", Int::class.javaPrimitiveType)

        val transportInfoField: Field? = if (sdkInt >= Build.VERSION_CODES.Q) {
            XposedApi.findField(NetworkCapabilities::class.java, "mTransportInfo")
        } else {
            null
        }

        val underlyingNetworksField: Field? = when {
            sdkInt >= Build.VERSION_CODES.TIRAMISU ->
                XposedApi.findField(NetworkCapabilities::class.java, "mUnderlyingNetworks")
            sdkInt >= Build.VERSION_CODES.S ->
                XposedApi.findFieldIfExists(NetworkCapabilities::class.java, "mUnderlyingNetworks")
            else -> null
        }

        val ownerUidField: Field? = if (sdkInt >= Build.VERSION_CODES.R) {
            XposedApi.findField(NetworkCapabilities::class.java, "mOwnerUid")
        } else {
            null
        }
    }

    private val handles: Result<ReflectionHandles> by lazy {
        runCatching { ReflectionHandles() }
    }

    private val inWrite = ThreadLocal.withInitial { false }

    override fun injectHook() {
        XposedApi.findAndHookMethod(
            NetworkCapabilities::class.java,
            "writeToParcel",
            Parcel::class.java,
            Int::class.javaPrimitiveType!!,
            object : SafeMethodHook(SOURCE) {
                override fun beforeHook(param: SafeMethodHook.HookParam) {
                    if (inWrite.get() == true) {
                        return
                    }
                    val targetUid = VpnHideContext.peekTargetUid()
                    val shouldHide = when {
                        targetUid != null -> VpnSanitizer.shouldHide(targetUid)
                        else -> VpnSanitizer.shouldHide(VpnHideContext.effectiveCallerUid())
                    }
                    if (!shouldHide) {
                        return
                    }
                    val caps = param.thisObject as? NetworkCapabilities ?: return
                    val resolved = handles.getOrElse { error ->
                        HookErrorStore.w(
                            SOURCE,
                            "reflection handles unavailable; keep original capabilities: ${error.message}",
                        )
                        return
                    }
                    val sanitized = try {
                        if (!needsSanitization(caps, resolved)) {
                            return
                        }
                        copyNetworkCapabilities(caps, resolved).also {
                            sanitizeNetworkCapabilities(it, resolved)
                        }
                    } catch (e: Throwable) {
                        // Fail open: leave the original method/parcel untouched if inspection or copying fails.
                        HookErrorStore.w(
                            SOURCE,
                            "sanitize skipped; keep original capabilities: ${e.message}",
                        )
                        return
                    }
                    HookStatusStore.markPatched()
                    inWrite.set(true)
                    try {
                        XposedApi.invokeOriginalMethod(param.method, sanitized, param.args)
                        param.result = null
                    } finally {
                        inWrite.set(false)
                    }
                }
            },
        )
        HookErrorStore.i(SOURCE, "Hooked NetworkCapabilities.writeToParcel (sender)")
    }

    private fun needsSanitization(caps: NetworkCapabilities, h: ReflectionHandles): Boolean {
        // Cheap capability checks first; field reads are only needed when these don't already decide.
        val hasVpnTransport = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        val hasNotVpnCapability = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        if (hasVpnTransport || !hasNotVpnCapability) return true

        val transportInfo = h.transportInfoField?.get(caps)
        val hasVpnTransportInfo = NetworkCapabilitiesChangePlan.isVpnTransportInfo(transportInfo)
        if (hasVpnTransportInfo) return true

        val hasUnderlyingNetworks = h.underlyingNetworksField?.get(caps) != null
        if (hasUnderlyingNetworks) return true

        val ownerUid = h.ownerUidField?.getInt(caps)
        return NetworkCapabilitiesChangePlan.requiresSanitization(
            hasVpnTransport = hasVpnTransport,
            hasNotVpnCapability = hasNotVpnCapability,
            hasVpnTransportInfo = hasVpnTransportInfo,
            hasUnderlyingNetworks = hasUnderlyingNetworks,
            ownerUid = ownerUid,
            invalidOwnerUid = Process.INVALID_UID,
        )
    }

    private fun copyNetworkCapabilities(
        caps: NetworkCapabilities,
        h: ReflectionHandles,
    ): NetworkCapabilities = if (h.sdkInt >= Build.VERSION_CODES.S) {
        h.copyCtor.newInstance(caps, 0L) as NetworkCapabilities
    } else {
        h.copyCtor.newInstance(caps) as NetworkCapabilities
    }

    private fun sanitizeNetworkCapabilities(caps: NetworkCapabilities, h: ReflectionHandles) {
        h.removeTransportTypeMethod.invoke(caps, NetworkCapabilities.TRANSPORT_VPN)
        h.addCapabilityMethod.invoke(caps, NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        // The copy may carry VPN state even when the source only needed capability flags fixed.
        val transportInfoField = h.transportInfoField
        val info = transportInfoField?.get(caps)
        if (transportInfoField != null && NetworkCapabilitiesChangePlan.isVpnTransportInfo(info)) {
            transportInfoField.set(caps, null)
        }
        h.underlyingNetworksField?.set(caps, null)
        h.ownerUidField?.setInt(caps, Process.INVALID_UID)
    }
}
