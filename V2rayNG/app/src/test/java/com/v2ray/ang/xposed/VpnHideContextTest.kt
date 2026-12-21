package com.v2ray.ang.xposed

import com.v2ray.ang.xposed.hooks.hidevpn.VpnHideTargetUidScope
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class VpnHideContextTest {
    @AfterEach
    fun clearContext() {
        VpnHideContext.clear()
    }

    @Test
    fun legacySetPeekConsumeAndClearKeepFlatBehavior() {
        assertNull(VpnHideContext.peekTargetUid())
        assertNull(VpnHideContext.consumeTargetUid())

        VpnHideContext.setTargetUid(101)
        VpnHideContext.setTargetUid(202)
        assertEquals(202, VpnHideContext.peekTargetUid())
        assertEquals(202, VpnHideContext.consumeTargetUid())
        assertNull(VpnHideContext.peekTargetUid())
        assertNull(VpnHideContext.consumeTargetUid())

        VpnHideContext.setTargetUid(303)
        VpnHideContext.clear()
        assertNull(VpnHideContext.peekTargetUid())
        assertNull(VpnHideContext.consumeTargetUid())
    }

    @Test
    fun effectiveCallerUidUsesTargetOnlyForSystemAndRootBinderUids() {
        VpnHideContext.setTargetUid(10042)

        assertEquals(10042, VpnHideContext.effectiveCallerUid(1000))
        assertEquals(10042, VpnHideContext.effectiveCallerUid(0))
        assertEquals(20001, VpnHideContext.effectiveCallerUid(20001))

        VpnHideContext.clear()
        assertEquals(1000, VpnHideContext.effectiveCallerUid(1000))
        assertEquals(0, VpnHideContext.effectiveCallerUid(0))
        assertEquals(20001, VpnHideContext.effectiveCallerUid(20001))
    }

    @Test
    fun nestedPushRestoresOuterValueAndLegacyBaseline() {
        VpnHideContext.setTargetUid(100)
        val outer = VpnHideContext.pushTargetUid(200)
        val inner = VpnHideContext.pushTargetUid(300)

        assertEquals(300, VpnHideContext.peekTargetUid())
        VpnHideContext.restoreTargetUid(inner)
        assertEquals(200, VpnHideContext.peekTargetUid())
        VpnHideContext.restoreTargetUid(outer)
        assertEquals(100, VpnHideContext.peekTargetUid())

        VpnHideContext.clear()
        assertNull(VpnHideContext.peekTargetUid())
    }

    @Test
    fun restoreIsTokenCheckedIdempotentAndSafeOutOfOrder() {
        val outer = VpnHideContext.pushTargetUid(1)
        val inner = VpnHideContext.pushTargetUid(2)

        // Outer cleanup while inner is active must not discard inner.
        VpnHideContext.restoreTargetUid(outer)
        assertEquals(2, VpnHideContext.peekTargetUid())

        VpnHideContext.restoreTargetUid(inner)
        assertEquals(1, VpnHideContext.peekTargetUid())

        // Repeating inner cleanup must not pop the still-active outer frame.
        VpnHideContext.restoreTargetUid(inner)
        assertEquals(1, VpnHideContext.peekTargetUid())

        VpnHideContext.restoreTargetUid(outer)
        assertNull(VpnHideContext.peekTargetUid())

        VpnHideContext.restoreTargetUid(outer)
        assertNull(VpnHideContext.peekTargetUid())
    }

    @Test
    fun consumePopsOnlyTopFrameAndDoesNotInvalidateOuterCleanup() {
        val outer = VpnHideContext.pushTargetUid(11)
        val inner = VpnHideContext.pushTargetUid(22)

        assertEquals(22, VpnHideContext.consumeTargetUid())
        assertEquals(11, VpnHideContext.peekTargetUid())

        // Inner frame is already gone, so its cleanup is a no-op.
        VpnHideContext.restoreTargetUid(inner)
        assertEquals(11, VpnHideContext.peekTargetUid())

        VpnHideContext.restoreTargetUid(outer)
        assertNull(VpnHideContext.peekTargetUid())
    }

    @Test
    fun clearInvalidatesAllNestedTokens() {
        val outer = VpnHideContext.pushTargetUid(51)
        val inner = VpnHideContext.pushTargetUid(52)

        VpnHideContext.clear()
        assertNull(VpnHideContext.peekTargetUid())
        VpnHideContext.restoreTargetUid(inner)
        VpnHideContext.restoreTargetUid(outer)
        assertNull(VpnHideContext.peekTargetUid())
        assertNull(VpnHideContext.consumeTargetUid())
    }

    @Test
    fun targetUidDoesNotLeakAcrossPooledThreads() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            VpnHideContext.setTargetUid(909)

            val initialWorkerValue = executor.submit(Callable { VpnHideContext.peekTargetUid() })
                .get(5, TimeUnit.SECONDS)
            assertNull(initialWorkerValue)

            val workerOutcome = executor.submit(Callable {
                VpnHideContext.setTargetUid(808)
                val during = VpnHideContext.peekTargetUid()
                VpnHideContext.consumeTargetUid()
                during to VpnHideContext.peekTargetUid()
            }).get(5, TimeUnit.SECONDS)
            assertEquals(808 to null, workerOutcome)

            assertEquals(909, VpnHideContext.peekTargetUid())
        } finally {
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun hookGuardRestoresFramesOnNestedNormalCompletion() {
        val baseline = VpnHideContext.pushTargetUid(10)
        val guard = VpnHideTargetUidScope()

        guard.enter(20) {
            assertEquals(20, VpnHideContext.peekTargetUid())
            guard.enter(30) {
                assertEquals(30, VpnHideContext.peekTargetUid())
            }
            // Inner afterHook runs before the outer original call finishes.
            guard.restore()
            assertEquals(20, VpnHideContext.peekTargetUid())
        }
        guard.restore()

        assertEquals(10, VpnHideContext.peekTargetUid())
        VpnHideContext.restoreTargetUid(baseline)
        assertNull(VpnHideContext.peekTargetUid())
    }

    @Test
    fun hookGuardRestoresFramesWhenNestedBeforeHookThrows() {
        val baseline = VpnHideContext.pushTargetUid(100)
        val guard = VpnHideTargetUidScope()
        val failure = IllegalStateException("beforeHook failed")

        val thrown = assertThrows(IllegalStateException::class.java) {
            guard.enter(200) {
                assertEquals(200, VpnHideContext.peekTargetUid())
                guard.enter(300) {
                    assertEquals(300, VpnHideContext.peekTargetUid())
                    throw failure
                }
            }
        }

        assertSame(failure, thrown)
        assertEquals(100, VpnHideContext.peekTargetUid())

        // No pending token is left for afterHook to pop.
        guard.restore()
        assertEquals(100, VpnHideContext.peekTargetUid())

        VpnHideContext.restoreTargetUid(baseline)
        assertNull(VpnHideContext.peekTargetUid())
    }
}
