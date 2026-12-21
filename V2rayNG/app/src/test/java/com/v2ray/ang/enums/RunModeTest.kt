package com.v2ray.ang.enums

import com.v2ray.ang.AppConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RunModeTest {

    @Test
    fun storedValuesRoundTripAndUnknownValuesAreRejected() {
        RunMode.entries.forEach { mode ->
            assertEquals(mode, RunMode.fromStorage(mode.storageValue))
        }
        assertNull(RunMode.fromStorage(null))
        assertNull(RunMode.fromStorage(""))
        assertNull(RunMode.fromStorage("VPN "))
        assertNull(RunMode.fromStorage("VPN_MODE"))
    }

    @Test
    fun legacyRootSwitchWinsOverTheOldModeDropdown() {
        assertEquals(RunMode.ROOT, RunMode.resolveLegacy(AppConfig.VPN, legacyRootEnabled = true))
        assertEquals(
            RunMode.ROOT,
            RunMode.resolveLegacy(AppConfig.MODE_PROXY_ONLY, legacyRootEnabled = true)
        )
    }

    @Test
    fun legacyMigrationKeepsValidNonRootModesAndDefaultsOtherwise() {
        assertEquals(RunMode.VPN, RunMode.resolveLegacy(AppConfig.VPN, legacyRootEnabled = false))
        assertEquals(
            RunMode.PROXY_ONLY,
            RunMode.resolveLegacy(AppConfig.MODE_PROXY_ONLY, legacyRootEnabled = false)
        )
        assertEquals(RunMode.ROOT, RunMode.resolveLegacy(AppConfig.MODE_ROOT, legacyRootEnabled = false))
        assertEquals(RunMode.VPN, RunMode.resolveLegacy(null, legacyRootEnabled = false))
        assertEquals(RunMode.VPN, RunMode.resolveLegacy("unknown", legacyRootEnabled = false))
    }

    @Test
    fun modeCapabilitiesMatchTheirRuntimeRequirements() {
        assertEquals(RunModePrerequisite.ROOT_ACCESS, RunMode.ROOT.prerequisite)
        assertEquals(RunModePrerequisite.VPN_CONSENT, RunMode.VPN.prerequisite)
        assertEquals(RunModePrerequisite.NONE, RunMode.PROXY_ONLY.prerequisite)

        assertFalse(RunMode.ROOT.needsVpnService)
        assertTrue(RunMode.VPN.needsVpnService)
        assertFalse(RunMode.PROXY_ONLY.needsVpnService)

        assertTrue(RunMode.ROOT.canShareToLan)
        assertTrue(RunMode.VPN.canShareToLan)
        assertFalse(RunMode.PROXY_ONLY.canShareToLan)
    }
}
