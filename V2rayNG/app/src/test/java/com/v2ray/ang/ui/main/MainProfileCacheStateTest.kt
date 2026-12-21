package com.v2ray.ang.ui.main

import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MainProfileCacheStateTest {
    private fun profile(server: String, chains: MutableList<String>? = null) = ProfileItem(
        configType = EConfigType.VLESS,
        server = server,
        proxyChainProfileList = chains,
    )

    @Test
    fun repeatedGuidIsDecodedOnceAndEveryCallerGetsAnIsolatedCopy() {
        val cache = DecodedProfileCache(8)
        val sourceChains = mutableListOf("hop-a")
        val source = profile("edge.example", sourceChains)
        var decodes = 0

        val first = cache.getOrDecode("guid-1") {
            decodes += 1
            source
        }!!
        val second = cache.getOrDecode("guid-1") {
            decodes += 1
            profile("unexpected")
        }!!

        assertEquals(1, decodes)
        assertEquals("edge.example", first.server)
        assertEquals("edge.example", second.server)
        assertNotSame(first, second)
        assertNotSame(first, source)
        assertNotSame(first.proxyChainProfileList, second.proxyChainProfileList)
        sourceChains += "late-mutation"
        assertEquals(listOf("hop-a"), second.proxyChainProfileList)
        assertEquals(listOf("hop-a"), cache.getOrDecode("guid-1") { error("cache miss") }!!.proxyChainProfileList)
    }

    @Test
    fun leastRecentlyUsedEntryIsEvictedAtTheConfiguredBound() {
        val cache = DecodedProfileCache(2)
        var decodes = 0
        fun load(guid: String): String = cache.getOrDecode(guid) {
            decodes += 1
            profile(guid)
        }!!.server!!

        assertEquals("a", load("a"))
        assertEquals("b", load("b"))
        assertEquals("a", load("a"))
        assertEquals("c", load("c"))
        assertEquals(3, decodes)
        assertEquals(2, cache.size)

        // "a" is still cached; "b" was the least recently used and must be decoded again.
        assertEquals("a", load("a"))
        assertEquals(3, decodes)
        assertEquals("b", load("b"))
        assertEquals(4, decodes)
        assertEquals("b", load("b"))
        assertEquals(4, decodes)
        assertEquals(2, cache.size)
    }

    @Test
    fun clearForcesFreshDecodeForEveryGuid() {
        val cache = DecodedProfileCache(4)
        var decodes = 0
        fun load(): String = cache.getOrDecode("guid") {
            decodes += 1
            profile("version-$decodes")
        }!!.server!!

        assertEquals("version-1", load())
        assertEquals("version-1", load())
        cache.clear()
        assertEquals(0, cache.size)
        assertEquals("version-2", load())
        assertEquals(2, decodes)
    }

    @Test
    fun missingProfilesAreNotCachedAndCanBeRetried() {
        val cache = DecodedProfileCache(4)
        var attempts = 0

        assertNull(cache.getOrDecode("missing") { attempts += 1; null })
        assertNull(cache.getOrDecode("missing") { attempts += 1; null })

        assertEquals(2, attempts)
        assertEquals(0, cache.size)
    }

    @Test
    fun invalidationWaitsForInFlightLoadAndLeavesNoStaleEntry() {
        val cache = DecodedProfileCache(4)
        val loaderEntered = CountDownLatch(1)
        val releaseLoader = CountDownLatch(1)
        val invalidated = CountDownLatch(1)
        val loader = Thread {
            cache.getOrDecode("guid") {
                loaderEntered.countDown()
                releaseLoader.await(2, TimeUnit.SECONDS)
                profile("stale")
            }
        }
        loader.start()
        assertTrue(loaderEntered.await(2, TimeUnit.SECONDS))
        val invalidator = Thread {
            cache.clear()
            invalidated.countDown()
        }
        invalidator.start()

        assertTrue(invalidated.await(50, TimeUnit.MILLISECONDS).not())
        releaseLoader.countDown()
        loader.join(2000)
        assertTrue(invalidated.await(2, TimeUnit.SECONDS))
        invalidator.join(2000)
        assertEquals(0, cache.size)
        assertEquals("fresh", cache.getOrDecode("guid") {
            profile("fresh")
        }!!.server)
    }

    @Test
    fun zeroCapacityIsRejectedRatherThanSilentlyUnbounded() {
        assertThrows(IllegalArgumentException::class.java) { DecodedProfileCache(0) }
    }
}
