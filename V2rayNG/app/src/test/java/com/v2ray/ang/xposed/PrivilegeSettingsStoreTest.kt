package com.v2ray.ang.xposed

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PrivilegeSettingsStoreTest {
    private fun config(
        enabled: Boolean = true,
        packages: Collection<String> = listOf("com.example.b", " com.example.a ", "", "com.example.a"),
        rename: Boolean = false,
        prefix: String = " tun-0 ",
        hideSelf: Boolean = true,
    ) = PrivilegeSettingsConfig.normalized(enabled, packages, rename, prefix, hideSelf)

    @Test
    fun normalizationAndSerializationAreCanonicalAndRoundTrip() {
        val normalized = config(prefix = " tun-0 ")
        assertEquals(listOf("com.example.a", "com.example.b"), normalized.packages.toList())
        assertEquals("tun0", normalized.interfacePrefix)
        assertEquals(
            normalized,
            PrivilegeSettingsConfig.normalized(
                enabled = true,
                packages = listOf("com.example.b", "com.example.a"),
                interfaceRenameEnabled = false,
                interfacePrefix = "tun0",
                hideSelfPackage = true,
            ),
        )

        val serialized = normalized.serialize()
        assertEquals(normalized, PrivilegeSettingsConfig.parse(serialized))
        assertEquals("en", PrivilegeSettingsConfig.normalizePrefix("   "))
        assertEquals("en", PrivilegeSettingsConfig.normalizePrefix("---"))
        assertEquals("wlan_2", PrivilegeSettingsConfig.normalizePrefix(" wlan_2 "))
    }

    @Test
    fun parserDefaultsMissingFieldsAndAcceptsLegacyBooleanSpellings() {
        assertEquals(PrivilegeSettingsConfig.DEFAULT, PrivilegeSettingsConfig.parse(""))
        val parsed = PrivilegeSettingsConfig.parse(
            """
            version=1
            enabled=TRUE
            rename=false
            prefix=
            hide_self=1
            packages= z.app , a.app,,
            """.trimIndent(),
        )
        assertTrue(parsed.enabled)
        assertFalse(parsed.interfaceRenameEnabled)
        assertTrue(parsed.hideSelfPackage)
        assertEquals("en", parsed.interfacePrefix)
        assertEquals(setOf("a.app", "z.app"), parsed.packages)
    }

    @Test
    fun stateSkipsUnchangedNormalizedConfigAndPublishesNewGenerationOnChange() {
        val state = PrivilegeSettingsState()
        val first = state.update(config())!!
        assertEquals(1L, first.generation)
        assertNull(state.update(config(packages = listOf("com.example.a", "com.example.b"))))
        assertEquals(first, state.snapshot)

        val changed = state.update(config(enabled = false))!!
        assertNotEquals(first.generation, changed.generation)
        assertEquals(changed, state.snapshot)
    }

    @Test
    fun oldSnapshotCacheCannotLeakIntoTargetedNewSnapshot() {
        val state = PrivilegeSettingsState()
        state.update(config(packages = listOf("old.pkg")))
        val old = state.snapshot

        val selectedOld = state.isUidSelected(10001) { listOf("old.pkg") }
        assertTrue(selectedOld)
        assertTrue(old.uidCache[10001] == true)

        val replacement = state.update(config(packages = listOf("new.pkg")))!!
        // If the old snapshot's true value were shared, this would incorrectly stay true.
        assertFalse(state.isUidSelected(10001) { listOf("old.pkg") })
        assertTrue(replacement.uidCache[10001] == false)
        // Old snapshot remains internally consistent and cannot mutate the new cache.
        assertTrue(old.uidCache[10001] == true)
    }

    @Test
    fun inFlightLookupOnOldSnapshotCannotAffectNewSnapshot() {
        val state = PrivilegeSettingsState()
        state.update(config(packages = listOf("old.pkg")))
        val oldSnapshot = state.snapshot
        val lookupStarted = CountDownLatch(1)
        val releaseLookup = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val oldResult = pool.submit<Boolean> {
                state.isUidSelected(20002) {
                    lookupStarted.countDown()
                    releaseLookup.await(5, TimeUnit.SECONDS)
                    listOf("old.pkg")
                }
            }
            assertTrue(lookupStarted.await(5, TimeUnit.SECONDS))
            state.update(config(packages = listOf("new.pkg")))
            releaseLookup.countDown()
            assertTrue(oldResult.get(5, TimeUnit.SECONDS))
            // Old work wrote only to oldSnapshot.uidCache.
            assertEquals(true, oldSnapshot.uidCache[20002])
            assertFalse(state.isUidSelected(20002) { listOf("old.pkg") })
            assertFalse(state.snapshot.uidCache[20002] ?: true)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun fileStoreAtomicallyReplacesContentWithoutLeavingTempFiles(@TempDir tempDir: Path) {
        val directory = tempDir.resolve("settings").toFile()
        val store = PrivilegeSettingsFileStore(directory)
        assertEquals(PrivilegeSettingsConfig.DEFAULT, store.read())

        val first = config(packages = listOf("first.pkg"))
        store.write(first)
        assertEquals(first, store.read())
        assertEquals(listOf("privilege_hidevpn.conf"), directory.list()?.toList())

        val second = config(enabled = false, packages = listOf("second.pkg"), hideSelf = false)
        store.write(second)
        assertEquals(second, store.read())
        assertEquals(listOf("privilege_hidevpn.conf"), directory.list()?.toList())
        assertEquals(second.serialize(), File(directory, "privilege_hidevpn.conf").readText())
    }

    @Test
    fun coalescingWriterDrainsLatestPendingAndRejectsAfterClose() {
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val writes = Collections.synchronizedList(mutableListOf<String>())
        val errors = AtomicInteger()
        val writer = CoalescingWriter<String>(
            name = "settings-writer-test",
            write = { value ->
                writes += value
                if (value == "first") {
                    firstStarted.countDown()
                    releaseFirst.await(5, TimeUnit.SECONDS)
                }
            },
            onError = { errors.incrementAndGet() },
        )
        try {
            writer.submit("first")
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
            writer.submit("superseded")
            writer.submit("latest")
            releaseFirst.countDown()
            assertTrue(writer.flush(5_000))
            assertEquals(listOf("first", "latest"), writes.toList())
            assertEquals(0, errors.get())
        } finally {
            assertTrue(writer.close(5_000))
        }
        writer.submit("after-close")
        assertTrue(writer.flush(1_000))
        assertEquals(listOf("first", "latest"), writes.toList())
    }

    @Test
    fun coalescingWriterReportsFailureButStillDrainsLaterValues() {
        val errors = Collections.synchronizedList(mutableListOf<String>())
        val writes = Collections.synchronizedList(mutableListOf<String>())
        val badStarted = CountDownLatch(1)
        val writer = CoalescingWriter<String>(
            name = "settings-writer-error-test",
            write = { value ->
                writes += value
                if (value == "bad") {
                    badStarted.countDown()
                    throw IllegalStateException("disk full")
                }
            },
            onError = { errors += it.message.orEmpty() },
        )
        try {
            writer.submit("bad")
            assertTrue(badStarted.await(5, TimeUnit.SECONDS))
            writer.submit("good")
            assertTrue(writer.flush(5_000))
            assertEquals(listOf("bad", "good"), writes.toList())
            assertEquals(listOf("disk full"), errors.toList())
        } finally {
            assertTrue(writer.close(5_000))
        }
    }
}
