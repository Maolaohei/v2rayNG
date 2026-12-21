package com.v2ray.ang.ui.main

import com.v2ray.ang.enums.RunMode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MainModeStateTest {
    private fun state(
        runMode: RunMode = RunMode.VPN,
        switching: Boolean = false,
        pending: RunMode? = null,
    ) = MainUiState(runMode = runMode, isSwitchingMode = switching, pendingRunMode = pending)

    @Test
    fun idleStateAdoptsExternalModeChangeWithoutDroppingUnrelatedFields() {
        val current = MainUiState(runMode = RunMode.VPN, selectedGuid = "server-1")

        val reconciled = current.reconcileModeState(RunMode.PROXY_ONLY)

        assertEquals(RunMode.PROXY_ONLY, reconciled.runMode)
        assertEquals("server-1", reconciled.selectedGuid)
        assertFalse(reconciled.isSwitchingMode)
        assertNull(reconciled.pendingRunMode)
    }

    @Test
    fun alreadyReconciledStateDoesNotAllocateAReplacement() {
        val idle = state(RunMode.VPN)
        assertSame(idle, idle.reconcileModeState(RunMode.VPN))

        val waiting = state(RunMode.VPN, switching = true, pending = RunMode.ROOT)
        assertSame(waiting, waiting.reconcileModeState(RunMode.VPN))
    }

    @Test
    fun pendingSwitchSurvivesResumeUntilPersistedTargetCatchesUp() {
        val waiting = state(RunMode.ROOT, switching = true, pending = RunMode.VPN)

        val stillWaiting = waiting.reconcileModeState(RunMode.ROOT)
        assertTrue(stillWaiting.isSwitchingMode)
        assertEquals(RunMode.VPN, stillWaiting.pendingRunMode)
        assertEquals(RunMode.ROOT, stillWaiting.runMode)

        val applied = stillWaiting.reconcileModeState(RunMode.VPN)
        assertFalse(applied.isSwitchingMode)
        assertNull(applied.pendingRunMode)
        assertEquals(RunMode.VPN, applied.runMode)
    }

    @Test
    fun actualModeAlwaysComesFromStorageWhileAnotherTargetIsPending() {
        val waiting = state(RunMode.VPN, switching = true, pending = RunMode.ROOT)

        val changedElsewhere = waiting.reconcileModeState(RunMode.PROXY_ONLY)

        assertEquals(RunMode.PROXY_ONLY, changedElsewhere.runMode)
        assertEquals(RunMode.ROOT, changedElsewhere.pendingRunMode)
        assertTrue(changedElsewhere.isSwitchingMode)
    }

    @Test
    fun switchingWithoutTargetCannotStick() {
        val inconsistent = state(RunMode.VPN, switching = true, pending = null)

        val reconciled = inconsistent.reconcileModeState(RunMode.ROOT)

        assertFalse(reconciled.isSwitchingMode)
        assertNull(reconciled.pendingRunMode)
        assertEquals(RunMode.ROOT, reconciled.runMode)
    }

    @Test
    fun idleStateDropsAStalePendingTarget() {
        val inconsistent = state(RunMode.VPN, switching = false, pending = RunMode.VPN)

        val reconciled = inconsistent.reconcileModeState(RunMode.VPN)

        assertFalse(reconciled.isSwitchingMode)
        assertNull(reconciled.pendingRunMode)
        assertEquals(RunMode.VPN, reconciled.runMode)
    }

    @Test
    fun activityRecreationRestoresIntentWithoutClaimingModeWasApplied() {
        val recreated = state(runMode = RunMode.ROOT, switching = false, pending = null)

        val restored = recreated.restoreModeSwitchState(RunMode.VPN, storedMode = RunMode.ROOT)

        assertEquals(RunMode.ROOT, restored.runMode)
        assertEquals(RunMode.VPN, restored.pendingRunMode)
        assertTrue(restored.isSwitchingMode)
        val whileDialogStillOpen = restored.reconcileModeState(RunMode.ROOT)
        assertEquals(RunMode.VPN, whileDialogStillOpen.pendingRunMode)
        assertTrue(whileDialogStillOpen.isSwitchingMode)
    }

    @Test
    fun beginAndCompleteSwitchKeepRepresentationConsistent() {
        val started = state(RunMode.ROOT).beginModeSwitchState(RunMode.VPN)
        assertTrue(started.isSwitchingMode)
        assertEquals(RunMode.VPN, started.pendingRunMode)
        assertEquals(RunMode.ROOT, started.runMode)

        val completed = started.completeModeSwitchState(RunMode.VPN)
        assertEquals(RunMode.VPN, completed.runMode)
        assertFalse(completed.isSwitchingMode)
        assertNull(completed.pendingRunMode)
    }

    @Test
    fun completingAnAlreadyAppliedSwitchClosesThePendingIntent() {
        val waiting = state(RunMode.VPN, switching = true, pending = RunMode.VPN)

        val completed = waiting.completeModeSwitchState(RunMode.VPN)

        assertFalse(completed.isSwitchingMode)
        assertNull(completed.pendingRunMode)
        assertEquals(RunMode.VPN, completed.runMode)
    }
}
