package com.v2ray.ang.xposed

import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.net.ProxyInfo
import android.net.RouteInfo
import android.os.Build
import android.os.Parcel
import android.os.Process
import com.v2ray.ang.xposed.hooks.XposedApi
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

private val VPN_INTERFACE_PREFIXES = arrayOf("tun", "ppp", "tap")

internal fun isVpnInterfaceName(iface: String?): Boolean {
    if (iface.isNullOrEmpty()) return false
    val name = iface.lowercase(Locale.ROOT)
    return VPN_INTERFACE_PREFIXES.any { name.startsWith(it) }
}

object VpnSanitizer {
    private val getStackedLinksMethod by lazy {
        LinkProperties::class.java.getMethod("getStackedLinks")
    }
    private val removeStackedLinkMethod by lazy {
        LinkProperties::class.java.getMethod("removeStackedLink", String::class.java)
    }
    private val setHttpProxyMethod by lazy {
        LinkProperties::class.java.getMethod("setHttpProxy", ProxyInfo::class.java)
    }
    private val removeTransportTypeMethod by lazy {
        NetworkCapabilities::class.java.getMethod("removeTransportType", Int::class.javaPrimitiveType)
    }
    private val addCapabilityMethod by lazy {
        NetworkCapabilities::class.java.getMethod("addCapability", Int::class.javaPrimitiveType)
    }

    // Class metadata is stable for the process lifetime; LinkProperties/NetworkCapabilities
    // values (interfaces, routes, underlying networks) are intentionally never cached.
    private val linkAddressesField by lazy {
        XposedApi.findFieldIfExists(LinkProperties::class.java, "mLinkAddresses")
    }
    private val dnsesField by lazy {
        XposedApi.findFieldIfExists(LinkProperties::class.java, "mDnses")
    }
    private val pcscfAddressesField by lazy {
        XposedApi.findFieldIfExists(LinkProperties::class.java, "mPcscfAddresses")
    }
    private val routesField by lazy {
        XposedApi.findFieldIfExists(LinkProperties::class.java, "mRoutes")
    }
    private val underlyingNetworksField by lazy {
        XposedApi.findFieldIfExists(NetworkCapabilities::class.java, "mUnderlyingNetworks")
    }
    private val ownerUidField by lazy {
        XposedApi.findFieldIfExists(NetworkCapabilities::class.java, "mOwnerUid")
    }
    private val transportInfoField by lazy {
        XposedApi.findFieldIfExists(NetworkCapabilities::class.java, "mTransportInfo")
    }

    private class RouteInterfaceLookup(val method: Method?)
    private val routeInterfaceLookups = ConcurrentHashMap<Class<*>, RouteInterfaceLookup>()

    fun shouldHide(uid: Int): Boolean {
        if (!PrivilegeSettingsStore.shouldHideUid(uid)) {
            return false
        }
        if (VpnAppStore.isVpnUidExcludeSelf(uid)) {
            return false
        }
        return true
    }

    fun sanitizeRequestCapabilities(source: NetworkCapabilities): NetworkCapabilities {
        val caps = NetworkCapabilities(source)
        sanitizeTransport(caps)
        return caps
    }

    fun sanitizeNetworkCapabilities(source: NetworkCapabilities): NetworkCapabilities {
        val caps = NetworkCapabilities(source)
        sanitizeTransport(caps)
        clearUnderlyingNetworks(caps)
        clearOwnerUid(caps)
        clearVpnTransportInfo(caps)
        return caps
    }

    fun sanitizeLinkProperties(source: LinkProperties): LinkProperties {
        val lp = cloneLinkProperties(source)
        scrubLinkProperties(lp)
        for (link in stackedLinks(lp).toList()) {
            val stackedIface = link.interfaceName
            if (isVpnInterface(stackedIface)) {
                clearHttpProxy(link)
                try {
                    removeStackedLinkMethod.invoke(lp, stackedIface)
                } catch (_: Throwable) {
                }
            } else {
                scrubLinkProperties(link)
            }
        }
        return lp
    }

    private fun scrubLinkProperties(lp: LinkProperties) {
        clearHttpProxy(lp)
        val vpnIface = isVpnInterface(lp.interfaceName)
        val routes = try {
            lp.routes.orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }
        var hasVpnRoute = false
        val keptRoutes = ArrayList<RouteInfo>(routes.size)
        for (route in routes) {
            if (isVpnInterface(routeInterfaceName(route))) {
                hasVpnRoute = true
            } else {
                keptRoutes.add(route)
            }
        }
        if (!vpnIface && !hasVpnRoute) return
        if (vpnIface) {
            lp.setInterfaceName(null)
        }
        // Deep scrub: tunnel addressing / DNS / VPN routes leak as hard fingerprints.
        clearListField(lp, linkAddressesField)
        clearListField(lp, dnsesField)
        clearListField(lp, pcscfAddressesField)
        if (hasVpnRoute) {
            replaceRoutes(lp, keptRoutes)
        }
    }

    private fun clearListField(lp: LinkProperties, field: Field?) {
        if (field == null) return
        try {
            val value = field.get(lp)
            if (value is MutableCollection<*>) {
                value.clear()
            }
        } catch (_: Throwable) {
        }
    }

    private fun replaceRoutes(lp: LinkProperties, keep: List<RouteInfo>) {
        val field = routesField ?: return
        try {
            val value = field.get(lp) as? MutableCollection<*> ?: return
            value.clear()
        } catch (_: Throwable) {
            return
        }
        for (route in keep) {
            runCatching { lp.addRoute(route) }
        }
    }

    private fun routeInterfaceName(route: Any?): String? {
        if (route == null) return null
        val routeClass = route.javaClass
        var lookup = routeInterfaceLookups[routeClass]
        if (lookup == null) {
            val method = try {
                val methods = routeClass.methods
                methods.firstOrNull { it.name == "getInterface" && it.parameterCount == 0 }
                    ?: methods.firstOrNull { it.name == "getInterfaceName" && it.parameterCount == 0 }
            } catch (_: Throwable) {
                return null
            }
            val created = RouteInterfaceLookup(method)
            lookup = routeInterfaceLookups.putIfAbsent(routeClass, created) ?: created
        }
        val method = lookup.method ?: return null
        return try {
            method.invoke(route) as? String
        } catch (_: Throwable) {
            null
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun stackedLinks(lp: LinkProperties): List<LinkProperties> {
        return try {
            (getStackedLinksMethod.invoke(lp) as? List<LinkProperties>).orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun hasVpnInterface(lp: LinkProperties): Boolean {
        if (isVpnInterface(lp.interfaceName)) {
            return true
        }
        return stackedLinks(lp).any { isVpnInterface(it.interfaceName) }
    }

    fun isVpnInterface(iface: String?): Boolean = isVpnInterfaceName(iface)

    private fun sanitizeTransport(caps: NetworkCapabilities) {
        try {
            removeTransportTypeMethod.invoke(caps, NetworkCapabilities.TRANSPORT_VPN)
        } catch (_: Throwable) {
        }
        try {
            addCapabilityMethod.invoke(caps, NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        } catch (_: Throwable) {
        }
    }

    private fun clearUnderlyingNetworks(caps: NetworkCapabilities) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        try {
            underlyingNetworksField?.set(caps, null)
        } catch (_: Throwable) {
        }
    }

    private fun clearOwnerUid(caps: NetworkCapabilities) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            ownerUidField?.setInt(caps, Process.INVALID_UID)
        } catch (_: Throwable) {
        }
    }

    private fun clearVpnTransportInfo(caps: NetworkCapabilities) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return
        }
        try {
            val field = transportInfoField ?: return
            val info = field.get(caps) ?: return
            if (info.javaClass.name.contains("VpnTransportInfo")) {
                field.set(caps, null)
            }
        } catch (_: Throwable) {
        }
    }

    private fun clearHttpProxy(lp: LinkProperties) {
        try {
            setHttpProxyMethod.invoke(lp, null as ProxyInfo?)
        } catch (_: Throwable) {
        }
    }

    fun cloneLinkProperties(source: LinkProperties): LinkProperties {
        val parcel = Parcel.obtain()
        return try {
            source.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            LinkProperties.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    fun cloneNetworkInfo(source: NetworkInfo): NetworkInfo {
        val parcel = Parcel.obtain()
        return try {
            source.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            NetworkInfo.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }
}
