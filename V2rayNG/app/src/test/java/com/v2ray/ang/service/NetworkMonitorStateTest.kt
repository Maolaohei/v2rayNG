package com.v2ray.ang.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NetworkMonitorStateTest {
    private val state = NetworkMonitorState<String>()

    @Test
    fun `first upstream is applied without a redundant reload`() {
        val transition = state.onAvailable("wifi")

        assertTrue(transition.applyUnderlying)
        assertEquals("wifi", transition.underlying)
        assertTrue(transition.notifyCore)
        assertFalse(transition.scheduleHandover)
        assertEquals("wifi", state.current())
    }

    @Test
    fun `duplicate availability does not restart the core again`() {
        state.onAvailable("wifi")

        val duplicate = state.onAvailable("wifi")

        assertFalse(duplicate.applyUnderlying)
        assertFalse(duplicate.notifyCore)
        assertFalse(duplicate.scheduleHandover)
        assertEquals("wifi", state.current())
    }

    @Test
    fun `handover keeps the new upstream when the old network is reported lost late`() {
        state.onAvailable("wifi")
        val handover = state.onAvailable("cellular")

        assertTrue(handover.applyUnderlying)
        assertEquals("cellular", handover.underlying)
        assertTrue(handover.scheduleHandover)
        assertTrue(handover.notifyCore)

        val staleLoss = state.onLost("wifi")

        assertFalse(staleLoss.applyUnderlying)
        assertFalse(staleLoss.notifyCore)
        assertFalse(staleLoss.cancelHandover)
        assertEquals("cellular", state.current())
    }

    @Test
    fun `stale capability callback cannot overwrite the active upstream`() {
        state.onAvailable("wifi")
        state.onAvailable("cellular")

        assertFalse(state.onCapabilitiesChanged("wifi").applyUnderlying)
        val current = state.onCapabilitiesChanged("cellular")
        assertTrue(current.applyUnderlying)
        assertEquals("cellular", current.underlying)
        assertFalse(current.notifyCore)
        assertFalse(current.scheduleHandover)
    }

    @Test
    fun `loss of current network clears state cancels pending handover and notifies core`() {
        state.onAvailable("wifi")
        state.onAvailable("cellular")

        val loss = state.onLost("cellular")

        assertTrue(loss.applyUnderlying)
        assertNull(loss.underlying)
        assertTrue(loss.notifyCore)
        assertTrue(loss.cancelHandover)
        assertNull(state.current())
    }

    @Test
    fun `reconnect after a gap reloads even though there is no previous network`() {
        state.onAvailable("wifi")
        state.onLost("wifi")

        val reconnect = state.onAvailable("wifi")

        assertTrue(reconnect.applyUnderlying)
        assertTrue(reconnect.scheduleHandover)
        assertEquals("wifi", state.current())
    }

    @Test
    fun `duplicate loss is ignored and reset forgets recovery state`() {
        state.onAvailable("wifi")
        assertTrue(state.onLost("wifi").cancelHandover)
        assertFalse(state.onLost("wifi").applyUnderlying)

        state.reset()
        val fresh = state.onAvailable("wifi")

        assertFalse(fresh.scheduleHandover)
    }
}
