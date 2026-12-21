package com.v2ray.ang.handler

import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

class SubscriptionUpdateRefreshTest {

    private fun profile(
        remarks: String,
        server: String = "$remarks.example.com",
        port: String = "443",
        path: String? = null,
        type: EConfigType = EConfigType.VLESS,
    ): ProfileItem = ProfileItem.create(type).apply {
        subscriptionId = "sub"
        addedTime = 1000L
        this.remarks = remarks
        this.server = server
        serverPort = port
        this.path = path
        description = "$server : $port"
    }

    private fun group(remarks: String): ProfileItem = profile(remarks, type = EConfigType.POLICYGROUP)

    private fun guidGenerator(): Pair<() -> String, AtomicInteger> {
        val counter = AtomicInteger(0)
        return ({ "new-${counter.incrementAndGet()}" } to counter)
    }

    @Test
    fun identicalRefreshKeepsGuidsAndPlansNoWrites() {
        val oldA = profile("A", path = "/a")
            .copy(configVersion = 3, subscriptionId = "old-sub")
            .apply { addedTime = 1L }
        val oldB = profile("B", path = "/b").apply {
            addedTime = 2L
        }
        val existingGuids = listOf("guid-a", "guid-b")
        val existingProfiles = mapOf("guid-a" to oldA, "guid-b" to oldB)
        val existingRaw = mapOf("guid-a" to "raw-a", "guid-b" to "raw-b")

        // Top-to-bottom order reversed by saveServerProfiles: parsed order was B then A.
        val parsed = listOf(
            ParsedProfile(oldB.copy(addedTime = 999L, configVersion = 4, subscriptionId = "sub"), "raw-b"),
            ParsedProfile(oldA.copy(addedTime = 555L, configVersion = 4, subscriptionId = "sub"), "raw-a"),
        )
        val (newGuid, generated) = guidGenerator()
        val plan = SubscriptionRefreshPlanner.plan(
            existingGuids = existingGuids,
            existingProfiles = existingProfiles,
            existingRawConfigs = existingRaw,
            parsed = parsed,
            newGuid = newGuid,
        )

        assertEquals(listOf("guid-b", "guid-a"), plan.profiles.keys.toList())
        assertEquals(oldB.copy(addedTime = 999L, configVersion = 4, subscriptionId = "sub"), plan.profiles["guid-b"])
        assertEquals(oldA.copy(addedTime = 555L, configVersion = 4, subscriptionId = "sub"), plan.profiles["guid-a"])
        assertEquals(mapOf("guid-b" to "raw-b", "guid-a" to "raw-a"), plan.rawConfigs)
        assertEquals(existingGuids, plan.finalIndex)
        assertTrue(plan.createdGuids.isEmpty())
        assertTrue(plan.expiredGuids.isEmpty())
        assertFalse(plan.needsProfileWrite)
        assertFalse(plan.needsIndexWrite)
        assertFalse(plan.needsWrite)
        assertEquals(0, generated.get())
    }

    @Test
    fun changedContentReplacesOnlyThatGuidAndKeepsUnchangedGuid() {
        val oldA = profile("A", path = "/a")
        val oldB = profile("B", path = "/b")
        val existingGuids = listOf("guid-b", "guid-a")
        val existingProfiles = mapOf("guid-a" to oldA, "guid-b" to oldB)
        val existingRaw = mapOf("guid-a" to "raw-a", "guid-b" to "raw-b")
        val changedA = oldA.copy(path = "/changed")
        val parsed = listOf(
            ParsedProfile(oldB, "raw-b"),
            ParsedProfile(changedA, "raw-a2"),
        )
        val (newGuid, generated) = guidGenerator()
        val plan = SubscriptionRefreshPlanner.plan(
            existingGuids = existingGuids,
            existingProfiles = existingProfiles,
            existingRawConfigs = existingRaw,
            parsed = parsed,
            newGuid = newGuid,
        )

        assertEquals(listOf("guid-b", "new-1"), plan.profiles.keys.toList())
        assertEquals(changedA, plan.profiles["new-1"])
        assertEquals(listOf("new-1", "guid-b"), plan.finalIndex)
        assertEquals(listOf("new-1"), plan.createdGuids)
        assertEquals(listOf("guid-a"), plan.expiredGuids)
        assertEquals(mapOf("guid-b" to "raw-b", "new-1" to "raw-a2"), plan.rawConfigs)
        assertTrue(plan.needsProfileWrite)
        assertTrue(plan.needsIndexWrite)
        assertEquals(1, generated.get())
    }

    @Test
    fun changedRawConfigAloneIsTreatedAsChangedContent() {
        val oldA = profile("A", path = "/a")
        val oldB = profile("B", path = "/b")
        val existingGuids = listOf("guid-b", "guid-a")
        val existingProfiles = mapOf("guid-a" to oldA, "guid-b" to oldB)
        val existingRaw = mapOf("guid-a" to "raw-a", "guid-b" to "raw-b")
        val parsed = listOf(
            ParsedProfile(oldB.copy(), "raw-b"),
            ParsedProfile(oldA.copy(), "raw-a-updated"),
        )
        val (newGuid, generated) = guidGenerator()
        val plan = SubscriptionRefreshPlanner.plan(
            existingGuids = existingGuids,
            existingProfiles = existingProfiles,
            existingRawConfigs = existingRaw,
            parsed = parsed,
            newGuid = newGuid,
        )

        assertEquals(listOf("guid-b", "new-1"), plan.profiles.keys.toList())
        assertEquals("raw-a-updated", plan.rawConfigs["new-1"])
        assertEquals(listOf("new-1"), plan.createdGuids)
        assertEquals(listOf("guid-a"), plan.expiredGuids)
        assertTrue(plan.needsProfileWrite)
        assertEquals(1, generated.get())
    }

    @Test
    fun nullAndEmptyRawConfigsAreDistinct() {
        val oldA = profile("A")
        val existingProfiles = mapOf("guid-a" to oldA)
        val (newGuid, _) = guidGenerator()
        val plan = SubscriptionRefreshPlanner.plan(
            existingGuids = listOf("guid-a"),
            existingProfiles = existingProfiles,
            existingRawConfigs = mapOf("guid-a" to ""),
            parsed = listOf(ParsedProfile(oldA.copy(), null)),
            newGuid = newGuid,
        )

        assertTrue(plan.needsProfileWrite)
        assertEquals(listOf("guid-a"), plan.expiredGuids)
        assertEquals(listOf("new-1"), plan.createdGuids)
        assertFalse("new-1" in plan.rawConfigs)
    }

    @Test
    fun duplicateEntriesReuseEachOldGuidOnceAndAllocateOnlyMissingOnes() {
        val oldCopy1 = profile("A", path = "/a")
        val oldCopy2 = profile("A", path = "/a")
        // Newest first in the stored index; FIFO matching keeps both existing GUIDs stable.
        val existingGuids = listOf("guid-1", "guid-2")
        val existingProfiles = mapOf("guid-1" to oldCopy1, "guid-2" to oldCopy2)
        val existingRaw = mapOf("guid-1" to "raw", "guid-2" to "raw")
        val parsed = listOf(
            ParsedProfile(oldCopy2.copy(addedTime = 42L), "raw"),
            ParsedProfile(oldCopy1.copy(addedTime = 43L), "raw"),
            ParsedProfile(oldCopy1.copy(addedTime = 44L), "raw"),
        )
        val (newGuid, generated) = guidGenerator()
        val plan = SubscriptionRefreshPlanner.plan(
            existingGuids = existingGuids,
            existingProfiles = existingProfiles,
            existingRawConfigs = existingRaw,
            parsed = parsed,
            newGuid = newGuid,
        )

        // Existing index [guid-1, guid-2] recovers parse order [guid-2, guid-1] bottom-up.
        assertEquals(listOf("guid-2", "guid-1", "new-1"), plan.profiles.keys.toList())
        assertEquals(listOf("new-1", "guid-1", "guid-2"), plan.finalIndex)
        assertEquals(listOf("new-1"), plan.createdGuids)
        assertTrue(plan.expiredGuids.isEmpty())
        assertTrue(plan.needsProfileWrite)
        assertEquals(1, generated.get())
    }

    @Test
    fun unchangedDuplicateEntriesProduceNoWrites() {
        val oldCopy1 = profile("A", path = "/a")
        val oldCopy2 = profile("A", path = "/a")
        val existingGuids = listOf("guid-1", "guid-2")
        val existingProfiles = mapOf("guid-1" to oldCopy1, "guid-2" to oldCopy2)
        val existingRaw = mapOf("guid-1" to "raw", "guid-2" to "raw")
        val parsed = listOf(
            ParsedProfile(oldCopy2.copy(addedTime = 42L), "raw"),
            ParsedProfile(oldCopy1.copy(addedTime = 43L), "raw"),
        )
        val (newGuid, generated) = guidGenerator()
        val plan = SubscriptionRefreshPlanner.plan(
            existingGuids = existingGuids,
            existingProfiles = existingProfiles,
            existingRawConfigs = existingRaw,
            parsed = parsed,
            newGuid = newGuid,
        )

        assertEquals(listOf("guid-2", "guid-1"), plan.profiles.keys.toList())
        assertEquals(existingGuids, plan.finalIndex)
        assertFalse(plan.needsProfileWrite)
        assertFalse(plan.needsIndexWrite)
        assertEquals(0, generated.get())
    }

    @Test
    fun keptGroupsSurviveRemovedNodesAndKeepUnchangedGuids() {
        val manualGroup = group("Mine")
        val oldA = profile("A", path = "/a")
        val oldB = profile("B", path = "/b")
        val stale = profile("Stale", path = "/stale")
        val existingGuids = listOf("group-manual", "guid-b", "guid-a", "guid-stale")
        val existingProfiles = mapOf(
            "group-manual" to manualGroup,
            "guid-a" to oldA,
            "guid-b" to oldB,
            "guid-stale" to stale,
        )
        val existingRaw = mapOf(
            "guid-a" to "raw-a",
            "guid-b" to "raw-b",
            "guid-stale" to "raw-stale",
        )
        // Previous parsed order [stale, A, B] became [B, A, stale] after head insertion.
        // This refresh removes Stale and keeps B, A unchanged.
        val parsed = listOf(ParsedProfile(oldB.copy(), "raw-b"), ParsedProfile(oldA.copy(), "raw-a"))
        val (newGuid, generated) = guidGenerator()
        val plan = SubscriptionRefreshPlanner.plan(
            existingGuids = existingGuids,
            existingProfiles = existingProfiles,
            existingRawConfigs = existingRaw,
            parsed = parsed,
            newGuid = newGuid,
        )

        assertEquals(listOf("guid-b", "guid-a"), plan.profiles.keys.toList())
        assertFalse("group-manual" in plan.profiles)
        assertFalse("guid-stale" in plan.profiles)
        // Mirrors MmkvManager.saveServerProfiles: each reused/new profile GUID is inserted at
        // the head of the kept-groups list, newest parsed first, so kept groups stay at the tail.
        assertEquals(listOf("guid-a", "guid-b", "group-manual"), plan.finalIndex)
        assertTrue(plan.createdGuids.isEmpty())
        assertEquals(listOf("guid-stale"), plan.expiredGuids)
        assertTrue(plan.needsProfileWrite)
        assertTrue(plan.needsIndexWrite)
        assertEquals(0, generated.get())
    }

    @Test
    fun manuallyImportedGroupWithSameNameAsImportedGroupIsNotKept() {
        val staleImportedGroup = group("Auto").apply { policyGroupFilter = "old-filter" }
        val oldA = profile("A")
        val existingGuids = listOf("old-group", "guid-a")
        val existingProfiles = mapOf("old-group" to staleImportedGroup, "guid-a" to oldA)
        val importedGroup = group("Auto").apply { policyGroupFilter = "new-filter" }
        val parsed = listOf(ParsedProfile(oldA.copy(), null), ParsedProfile(importedGroup, null))
        val (newGuid, generated) = guidGenerator()
        val plan = SubscriptionRefreshPlanner.plan(
            existingGuids = existingGuids,
            existingProfiles = existingProfiles,
            existingRawConfigs = emptyMap(),
            parsed = parsed,
            newGuid = newGuid,
        )

        assertEquals(listOf("guid-a", "new-1"), plan.profiles.keys.toList())
        assertEquals(listOf("new-1", "guid-a"), plan.finalIndex)
        assertEquals(listOf("new-1"), plan.createdGuids)
        assertEquals(listOf("old-group"), plan.expiredGuids)
        assertTrue(plan.needsProfileWrite)
        assertEquals(1, generated.get())
    }

    @Test
    fun indexOrderOnlyDifferenceDoesNotRewriteProfiles() {
        val oldA = profile("A", path = "/a")
        val oldB = profile("B", path = "/b")
        // Existing index is [B, A] while the canonical refresh order is [A, B].
        val existingGuids = listOf("guid-b", "guid-a")
        val existingProfiles = mapOf("guid-a" to oldA, "guid-b" to oldB)
        val existingRaw = mapOf("guid-a" to "raw-a", "guid-b" to "raw-b")
        val parsed = listOf(ParsedProfile(oldB, "raw-b"), ParsedProfile(oldA, "raw-a"))
        val (newGuid, generated) = guidGenerator()
        val plan = SubscriptionRefreshPlanner.plan(
            existingGuids = existingGuids,
            existingProfiles = existingProfiles,
            existingRawConfigs = existingRaw,
            parsed = parsed,
            newGuid = newGuid,
        )

        assertEquals(listOf("guid-a", "guid-b"), plan.finalIndex)
        assertTrue(plan.expiredGuids.isEmpty())
        assertTrue(plan.createdGuids.isEmpty())
        assertFalse(plan.needsProfileWrite)
        assertTrue(plan.needsIndexWrite)
        assertEquals(0, generated.get())
    }

    @Test
    fun firstInstallCreatesAllGuidsAndMatchesSaveServerProfilesOrdering() {
        val a = profile("A", path = "/a")
        val b = profile("B", path = "/b")
        val parsed = listOf(ParsedProfile(a, "raw-a"), ParsedProfile(b, null))
        val (newGuid, generated) = guidGenerator()
        val plan = SubscriptionRefreshPlanner.plan(
            existingGuids = emptyList(),
            existingProfiles = emptyMap(),
            existingRawConfigs = emptyMap(),
            parsed = parsed,
            newGuid = newGuid,
        )

        assertEquals(listOf("new-1", "new-2"), plan.profiles.keys.toList())
        assertEquals(listOf("new-2", "new-1"), plan.finalIndex)
        assertEquals(listOf("new-1", "new-2"), plan.createdGuids)
        assertTrue(plan.expiredGuids.isEmpty())
        assertEquals(mapOf("new-1" to "raw-a"), plan.rawConfigs)
        assertTrue(plan.needsProfileWrite)
        assertTrue(plan.needsIndexWrite)
        assertEquals(2, generated.get())
    }

    @Test
    fun missingOldPayloadIsReplacedInsteadOfPreservingDanglingGuid() {
        val oldA = profile("A")
        val existingGuids = listOf("guid-a")
        val parsed = listOf(ParsedProfile(oldA.copy(), null))
        val (newGuid, generated) = guidGenerator()
        val plan = SubscriptionRefreshPlanner.plan(
            existingGuids = existingGuids,
            existingProfiles = mapOf("guid-a" to null),
            existingRawConfigs = emptyMap(),
            parsed = parsed,
            newGuid = newGuid,
        )

        assertEquals(listOf("new-1"), plan.profiles.keys.toList())
        assertEquals(listOf("new-1"), plan.createdGuids)
        assertEquals(listOf("guid-a"), plan.expiredGuids)
        assertEquals(listOf("new-1"), plan.finalIndex)
        assertTrue(plan.needsProfileWrite)
        assertEquals(1, generated.get())
    }

    @Test
    fun fingerprintIgnoresVolatileFieldsButTracksConnectionData() {
        val base = profile("A", path = "/a")
        val reparsed = base.copy(
            configVersion = 9,
            subscriptionId = "another",
            addedTime = System.currentTimeMillis() + 12345L,
        )
        assertEquals(
            SubscriptionRefreshPlanner.fingerprint(base, "raw"),
            SubscriptionRefreshPlanner.fingerprint(reparsed, "raw"),
        )
        assertNotEquals(
            SubscriptionRefreshPlanner.fingerprint(base, "raw"),
            SubscriptionRefreshPlanner.fingerprint(base.copy(path = "/b"), "raw"),
        )
        assertNotEquals(
            SubscriptionRefreshPlanner.fingerprint(base, "raw"),
            SubscriptionRefreshPlanner.fingerprint(base, "raw2"),
        )
        assertNotEquals(
            SubscriptionRefreshPlanner.fingerprint(base, null),
            SubscriptionRefreshPlanner.fingerprint(base, ""),
        )
        assertFalse(SubscriptionRefreshPlanner.fingerprint(base, "raw").isEmpty())
    }
}
