package com.v2ray.ang.ui.main

import com.v2ray.ang.enums.RunMode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class MainVpnConsentStateTest {
    @Test
    fun startConsentRoundTripsWithoutAModeTarget() {
        val pending = PendingVpnConsent.StartService

        assertEquals(
            pending,
            PendingVpnConsent.restore(pending.purposeName(), pending.targetName())
        )
        assertNull(pending.targetName())
    }

    @Test
    fun everySwitchTargetSurvivesSavedState() {
        RunMode.entries.forEach { target ->
            val pending: PendingVpnConsent = PendingVpnConsent.SwitchMode(target)

            assertEquals(
                pending,
                PendingVpnConsent.restore(pending.purposeName(), pending.targetName())
            )
        }
    }

    @Test
    fun legacySwitchStateWithoutTargetStillMeansVpn() {
        assertEquals(
            PendingVpnConsent.SwitchMode(RunMode.VPN),
            PendingVpnConsent.restore(PendingVpnConsent.PURPOSE_SWITCH_MODE, null)
        )
    }

    @Test
    fun unknownSavedValuesDoNotLeaveAPhantomConsent() {
        assertNull(PendingVpnConsent.restore(null, null))
        assertNull(PendingVpnConsent.restore("SOMETHING_ELSE", RunMode.ROOT.name))
        assertEquals(
            PendingVpnConsent.SwitchMode(RunMode.VPN),
            PendingVpnConsent.restore(PendingVpnConsent.PURPOSE_SWITCH_MODE, "REMOVED_MODE")
        )
    }
}
