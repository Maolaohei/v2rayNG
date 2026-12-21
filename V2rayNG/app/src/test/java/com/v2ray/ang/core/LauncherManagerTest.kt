package com.v2ray.ang.core

import com.v2ray.ang.enums.RunMode
import com.v2ray.ang.service.CoreProxyOnlyService
import com.v2ray.ang.service.CoreRootService
import com.v2ray.ang.service.CoreVpnService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class LauncherManagerTest {

    @Test
    fun eachUnifiedRunModeSelectsExactlyOneDaemonService() {
        assertEquals(CoreRootService::class.java, LauncherManager.serviceClassFor(RunMode.ROOT))
        assertEquals(CoreVpnService::class.java, LauncherManager.serviceClassFor(RunMode.VPN))
        assertEquals(CoreProxyOnlyService::class.java, LauncherManager.serviceClassFor(RunMode.PROXY_ONLY))
    }
}
