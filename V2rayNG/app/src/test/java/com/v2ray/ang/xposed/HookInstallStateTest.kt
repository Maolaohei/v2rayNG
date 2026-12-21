package com.v2ray.ang.xposed

import com.v2ray.ang.xposed.hooks.hidevpn.NetworkCapabilitiesChangePlan
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HookInstallStateTest {
    private data class Report(val complete: Boolean)
    private class VpnTransportInfo
    private class WifiTransportInfo

    @Test
    fun incompleteAttemptIsNotCommittedAndCanBeRetried() {
        val gate = InstallOnceGate()
        val attempts = AtomicInteger()
        val commits = AtomicInteger()
        fun attempt(isComplete: Boolean): Report = gate.run(
            alreadyInstalled = { Report(true) },
            isComplete = { it.complete },
            onCommit = { commits.incrementAndGet() },
            attempt = {
                attempts.incrementAndGet()
                Report(isComplete)
            },
        )

        assertFalse(attempt(false).complete)
        assertFalse(gate.isInstalled)
        assertEquals(0, commits.get())
        assertFalse(attempt(false).complete)
        assertFalse(gate.isInstalled)
        assertEquals(2, attempts.get())
        assertEquals(0, commits.get())

        assertTrue(attempt(true).complete)
        assertTrue(gate.isInstalled)
        assertEquals(1, commits.get())
        assertEquals(3, attempts.get())

        // Once complete, repeated install requests are skipped and never re-committed.
        assertTrue(attempt(false).complete)
        assertEquals(3, attempts.get())
        assertEquals(1, commits.get())
    }

    @Test
    fun concurrentAttemptsAreSerializedAndOnlyOneFullInstallCommits() {
        val gate = InstallOnceGate()
        val attempts = AtomicInteger()
        val commits = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = (1..4).map {
                pool.submit<String> {
                    gate.run(
                        alreadyInstalled = { "already" },
                        isComplete = { it == "installed" },
                        onCommit = { commits.incrementAndGet() },
                        attempt = {
                            attempts.incrementAndGet()
                            entered.countDown()
                            release.await(5, TimeUnit.SECONDS)
                            "installed"
                        },
                    )
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            Thread.sleep(50)
            assertEquals(1, attempts.get(), "other callers wait instead of starting parallel installs")
            release.countDown()
            val outcomes = futures.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, outcomes.count { it == "installed" })
            assertEquals(3, outcomes.count { it == "already" })
            assertEquals(1, attempts.get())
            assertEquals(1, commits.get())
            assertTrue(gate.isInstalled)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun vpnRelevantFlagsOrFieldsDecideWhetherCapabilitiesNeedCopy() {
        assertFalse(NetworkCapabilitiesChangePlan.requiresSanitization(
            hasVpnTransport = false,
            hasNotVpnCapability = true,
            hasVpnTransportInfo = false,
            hasUnderlyingNetworks = false,
            ownerUid = -1,
        ))
        assertTrue(NetworkCapabilitiesChangePlan.requiresSanitization(
            hasVpnTransport = true,
            hasNotVpnCapability = true,
            hasVpnTransportInfo = false,
            hasUnderlyingNetworks = false,
            ownerUid = -1,
        ))
        assertTrue(NetworkCapabilitiesChangePlan.requiresSanitization(
            hasVpnTransport = false,
            hasNotVpnCapability = false,
            hasVpnTransportInfo = false,
            hasUnderlyingNetworks = false,
            ownerUid = -1,
        ))
        assertTrue(NetworkCapabilitiesChangePlan.requiresSanitization(
            hasVpnTransport = false,
            hasNotVpnCapability = true,
            hasVpnTransportInfo = true,
            hasUnderlyingNetworks = false,
            ownerUid = -1,
        ))
        assertTrue(NetworkCapabilitiesChangePlan.requiresSanitization(
            hasVpnTransport = false,
            hasNotVpnCapability = true,
            hasVpnTransportInfo = false,
            hasUnderlyingNetworks = true,
            ownerUid = -1,
        ))
        assertTrue(NetworkCapabilitiesChangePlan.requiresSanitization(
            hasVpnTransport = false,
            hasNotVpnCapability = true,
            hasVpnTransportInfo = false,
            hasUnderlyingNetworks = false,
            ownerUid = 10234,
        ))
        // null means the owner field is not applicable on this SDK.
        assertFalse(NetworkCapabilitiesChangePlan.requiresSanitization(
            hasVpnTransport = false,
            hasNotVpnCapability = true,
            hasVpnTransportInfo = false,
            hasUnderlyingNetworks = false,
            ownerUid = null,
        ))
    }

    @Test
    fun onlyVpnTransportInfoMarkerMatches() {
        assertTrue(NetworkCapabilitiesChangePlan.isVpnTransportInfo(VpnTransportInfo()))
        assertFalse(NetworkCapabilitiesChangePlan.isVpnTransportInfo(WifiTransportInfo()))
        assertFalse(NetworkCapabilitiesChangePlan.isVpnTransportInfo(null))
    }
}
