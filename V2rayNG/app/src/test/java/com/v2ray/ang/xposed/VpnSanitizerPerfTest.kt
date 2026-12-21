package com.v2ray.ang.xposed

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VpnSanitizerPerfTest {

    @Test
    fun vpnInterfaceClassifierCoversAllTunnelPrefixesCaseInsensitively() {
        listOf("tun0", "tun", "TUN12", "ppp0", "PPP1", "tap0", "Tap9").forEach { name ->
            assertTrue(isVpnInterfaceName(name), "expected VPN interface: $name")
            assertTrue(VpnSanitizer.isVpnInterface(name), "public classifier parity: $name")
        }
    }

    @Test
    fun vpnInterfaceClassifierRejectsUnrelatedOrEmptyNames() {
        listOf(null, "", "wlan0", "rmnet_data0", "eth0", "wg0", "gre0", "lo", "notun0", "myppp0").forEach { name ->
            assertFalse(isVpnInterfaceName(name), "unexpected VPN interface: $name")
        }
    }

    @Test
    fun proxySelectionKeepsDefaultThenActiveThenNetworkPriority() {
        assertEquals(
            "default.example:8080",
            selectProxyForDetection(
                defaultProxy = "default.example:8080",
                activeProxy = "active.example:8081",
                networkProxies = listOf("network.example:8082"),
            ),
        )
        assertEquals(
            "active.example:8081",
            selectProxyForDetection(
                defaultProxy = "",
                activeProxy = "active.example:8081",
                networkProxies = listOf("network.example:8082"),
            ),
        )
        assertEquals(
            "second-network.example:8083",
            selectProxyForDetection(
                defaultProxy = null,
                activeProxy = "",
                networkProxies = listOf(null, "", "second-network.example:8083", "third-network.example:8084"),
            ),
        )
        assertNull(selectProxyForDetection(null, null, listOf(null, "")))
    }
}
