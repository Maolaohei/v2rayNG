package com.v2ray.ang.xposed

import com.v2ray.ang.xposed.PrivilegeSettingsClient.ModuleStatus
import com.v2ray.ang.xposed.PrivilegeSettingsClient.Probe
import com.v2ray.ang.xposed.PrivilegeSettingsClient.ProbeResult
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class PrivilegeSettingsClientTest {
    private class FakeTransport : PrivilegeSettingsTransport {
        val probeCalls = AtomicInteger()
        val updateCalls = AtomicInteger()
        val seenRequests = Collections.synchronizedList(mutableListOf<PrivilegeSyncRequest>())
        val probeOutcomes = ArrayDeque<Probe>()
        val updateOutcomes = ArrayDeque<Probe?>()
        var probeFailure: Throwable? = null
        var updateFailure: Throwable? = null
        var probeGate: CountDownLatch? = null
        var probeEntered: CountDownLatch? = null

        override fun probe(): Probe {
            probeCalls.incrementAndGet()
            probeEntered?.countDown()
            probeGate?.await(5, TimeUnit.SECONDS)
            probeFailure?.let { throw it }
            return if (probeOutcomes.isEmpty()) activeProbe() else probeOutcomes.removeFirst()
        }

        override fun update(request: PrivilegeSyncRequest): Probe? {
            updateCalls.incrementAndGet()
            seenRequests += request
            updateFailure?.let { throw it }
            return if (updateOutcomes.isEmpty()) null else updateOutcomes.removeFirst()
        }

        companion object {
            fun activeProbe() = Probe(ProbeResult.ACTIVE, ModuleStatus(true, 1234L, 4, 999))
            fun inactiveProbe() = Probe(
                ProbeResult.HOOK_LOADED_INACTIVE,
                ModuleStatus(false, 0L, 4, 999),
                "partial install",
            )
        }
    }

    private val request = PrivilegeSyncRequest.of(
        enabled = true,
        packages = listOf("b.app", " a.app ", "", "b.app"),
        renameEnabled = false,
        prefix = " tun-1 ",
        hideSelfPackage = false,
    )

    @Test
    fun requestNormalizationMatchesWireEquivalentInputsAndSortsPackages() {
        val other = PrivilegeSyncRequest.of(
            enabled = true,
            packages = listOf("a.app", "b.app"),
            renameEnabled = false,
            prefix = "tun1",
            hideSelfPackage = false,
        )
        assertEquals(listOf("a.app", "b.app"), request.packages)
        assertEquals("tun1", request.prefix)
        assertEquals(request, other)
        assertEquals(request, request.copy(packages = listOf("b.app", "a.app")).normalized())
    }

    @Test
    fun successfulSyncPublishesActiveStateEvenWithoutPriorProbe() {
        val transport = FakeTransport()
        val coordinator = PrivilegeSettingsClientCoordinator(transport, clockMs = { 1_000L })
        assertEquals(ProbeResult.BINDER_UNAVAILABLE, coordinator.lastProbe().result)

        assertTrue(coordinator.sync(request))
        assertEquals(1, transport.updateCalls.get())
        assertEquals(ProbeResult.ACTIVE, coordinator.lastProbe().result)
        assertEquals("privilege settings synced", coordinator.lastProbe().detail)
    }

    @Test
    fun identicalConfigIsDeduplicatedOnlyInsideMonotonicWindow() {
        val now = AtomicLong(10_000L)
        val transport = FakeTransport()
        val coordinator = PrivilegeSettingsClientCoordinator(
            transport = transport,
            clockMs = now::get,
            dedupeWindowMs = 1_500L,
        )
        assertTrue(coordinator.sync(request))
        now.set(11_499L)
        assertTrue(coordinator.sync(request.copy(packages = listOf("b.app", "a.app"), prefix = "tun1")))
        assertEquals(1, transport.updateCalls.get())

        // Any material change bypasses dedupe immediately.
        assertTrue(coordinator.sync(request.copy(enabled = false)))
        assertEquals(2, transport.updateCalls.get())
        now.set(13_000L)
        assertTrue(coordinator.sync(request.copy(enabled = false)))
        assertEquals(3, transport.updateCalls.get())

        assertTrue(coordinator.sync(request.copy(enabled = false)))
        assertEquals(3, transport.updateCalls.get())
        now.set(13_000L + 1_500L)
        assertTrue(coordinator.sync(request.copy(enabled = false)))
        assertEquals(4, transport.updateCalls.get())
    }

    @Test
    fun explicitRefreshAlwaysProbesAndUsesLatestProbeState() {
        val transport = FakeTransport()
        val coordinator = PrivilegeSettingsClientCoordinator(transport, clockMs = { 500L })
        assertTrue(coordinator.sync(request))
        transport.probeOutcomes += FakeTransport.activeProbe()
        val probes = (1..3).map { coordinator.refresh() }
        assertEquals(3, transport.probeCalls.get())
        assertTrue(probes.all { it.result == ProbeResult.ACTIVE && it.status?.active == true })
        assertEquals(probes.last(), coordinator.lastProbe())
        assertEquals(1, transport.updateCalls.get())
    }

    @Test
    fun failedRefreshClearsDedupeAndInactiveProbePreventsFalseActiveAfterSync() {
        val transport = FakeTransport()
        val coordinator = PrivilegeSettingsClientCoordinator(transport, clockMs = { 100L })
        assertTrue(coordinator.sync(request))
        transport.probeOutcomes += FakeTransport.activeProbe()
        coordinator.refresh()

        transport.probeOutcomes += FakeTransport.inactiveProbe()
        assertEquals(ProbeResult.HOOK_LOADED_INACTIVE, coordinator.refresh().result)
        assertTrue(coordinator.sync(request))
        assertEquals(2, transport.updateCalls.get(), "failed refresh must clear the sync dedupe")
        assertEquals(ProbeResult.HOOK_LOADED_INACTIVE, coordinator.lastProbe().result)
        assertFalse(coordinator.lastProbe().status?.active ?: true)
    }

    @Test
    fun failedSyncPublishesFailureAndNextIdenticalSyncRetries() {
        val transport = FakeTransport()
        val coordinator = PrivilegeSettingsClientCoordinator(transport, clockMs = { 777L })
        assertTrue(coordinator.sync(request))
        val denied = Probe(ProbeResult.UNAUTHORIZED, detail = "denied")
        transport.updateOutcomes += denied
        assertFalse(coordinator.sync(request.copy(enabled = false)))
        assertEquals(denied, coordinator.lastProbe())
        assertEquals(2, transport.updateCalls.get())

        // Failure cleared the prior successful dedupe key.
        assertTrue(coordinator.sync(request))
        assertEquals(3, transport.updateCalls.get())
        assertEquals(ProbeResult.ACTIVE, coordinator.lastProbe().result)
        // A later changed request still reaches transport and a new failure replaces active.
        transport.updateOutcomes += Probe(ProbeResult.ERROR, detail = "later failure")
        assertFalse(coordinator.sync(request.copy(enabled = false)))
        assertEquals("later failure", coordinator.lastProbe().detail)
    }

    @Test
    fun transportExceptionsBecomeFailureProbesAndReleaseTheLock() {
        val transport = FakeTransport()
        val coordinator = PrivilegeSettingsClientCoordinator(transport, clockMs = { 100L })
        transport.probeFailure = IllegalStateException("probe boom")
        val probe = coordinator.refresh()
        assertEquals(ProbeResult.ERROR, probe.result)
        assertEquals("probe boom", probe.detail)
        assertEquals(probe, coordinator.lastProbe())

        transport.updateFailure = SecurityException("sync denied")
        assertFalse(coordinator.sync(request))
        assertEquals(ProbeResult.UNAUTHORIZED, coordinator.lastProbe().result)
        assertEquals("sync denied", coordinator.lastProbe().detail)

        transport.updateFailure = null
        assertTrue(coordinator.sync(request))
        assertEquals(ProbeResult.ACTIVE, coordinator.lastProbe().result)
    }

    @Test
    fun slowProbeCannotBeOverwrittenByEarlierOrLaterRequestsOutOfOrder() {
        val transport = FakeTransport()
        val coordinator = PrivilegeSettingsClientCoordinator(transport, clockMs = { 100L })
        val entered = CountDownLatch(1)
        transport.probeEntered = entered
        transport.probeGate = CountDownLatch(1)
        transport.probeOutcomes += FakeTransport.inactiveProbe()
        val pool = Executors.newSingleThreadExecutor()
        try {
            val slowRefresh = pool.submit<Probe> { coordinator.refresh() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            val syncPool = Executors.newSingleThreadExecutor()
            try {
                val laterSync = syncPool.submit<Boolean> { coordinator.sync(request) }
                // The later sync must wait behind the in-flight probe rather than racing its publication.
                Thread.sleep(100)
                assertFalse(laterSync.isDone)
                transport.probeGate?.countDown()
                assertEquals(ProbeResult.HOOK_LOADED_INACTIVE, slowRefresh.get(5, TimeUnit.SECONDS).result)
                assertTrue(laterSync.get(5, TimeUnit.SECONDS))
                // Probe was older; sync is newer and remains latest.
                assertEquals("privilege settings synced; hook reported inactive", coordinator.lastProbe().detail)
                assertEquals(ProbeResult.HOOK_LOADED_INACTIVE, coordinator.lastProbe().result)
            } finally {
                syncPool.shutdownNow()
            }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, transport.probeCalls.get())
        assertEquals(1, transport.updateCalls.get())
    }
}
