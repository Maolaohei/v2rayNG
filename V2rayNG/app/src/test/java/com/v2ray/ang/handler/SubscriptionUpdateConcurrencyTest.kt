package com.v2ray.ang.handler

import com.v2ray.ang.dto.SubscriptionUpdateResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

class SubscriptionUpdateConcurrencyTest {

    @Test
    fun singleFlightRunsOnceForConcurrentCallersAndReleasesSlot() = runBlocking {
        val flights = SingleFlight<String, String>()
        val calls = AtomicInteger(0)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val block: suspend () -> String = {
            val invocation = calls.incrementAndGet()
            if (invocation == 1) {
                entered.complete(Unit)
                release.await()
            }
            "result-$invocation"
        }

        val leader = async { flights.run("sub") { block() } }
        entered.await()
        val followers = (1..5).map { async(Dispatchers.Default) { flights.run("sub") { block() } } }
        delay(150)
        assertEquals(1, calls.get())
        assertEquals(1, flights.inFlightCount())

        release.complete(Unit)
        val results = listOf(leader) + followers
        assertEquals(List(6) { "result-1" }, results.map { withTimeout(2000) { it.await() } })
        assertEquals(1, calls.get())
        assertEquals(0, flights.inFlightCount())

        // The slot was released: a later caller performs fresh work.
        assertEquals("result-2", flights.run("sub") { block() })
        assertEquals(2, calls.get())
        assertEquals(0, flights.inFlightCount())
    }

    @Test
    fun differentKeysAreNotSerializedBySingleFlight() = runBlocking {
        val flights = SingleFlight<String, Int>()
        val entered = AtomicInteger(0)
        val bothEntered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = async {
            flights.run("a") {
                if (entered.incrementAndGet() == 2) bothEntered.complete(Unit)
                release.await()
                1
            }
        }
        val second = async {
            flights.run("b") {
                if (entered.incrementAndGet() == 2) bothEntered.complete(Unit)
                release.await()
                2
            }
        }

        withTimeout(2000) { bothEntered.await() }
        release.complete(Unit)
        assertEquals(1, withTimeout(2000) { first.await() })
        assertEquals(2, withTimeout(2000) { second.await() })
        assertEquals(0, flights.inFlightCount())
    }

    @Test
    fun cancelledLeaderIsReplacedByAnActiveFollower() = runBlocking {
        val flights = SingleFlight<String, String>()
        val calls = AtomicInteger(0)
        val entered = CompletableDeferred<Unit>()
        val block: suspend () -> String = {
            val invocation = calls.incrementAndGet()
            if (invocation == 1) {
                entered.complete(Unit)
                awaitCancellation()
            } else {
                "follower-$invocation"
            }
        }

        val leader = async { flights.run("sub") { block() } }
        entered.await()
        val follower = async(Dispatchers.Default) { flights.run("sub") { block() } }
        delay(150)
        leader.cancelAndJoin()

        assertEquals("follower-2", withTimeout(2000) { follower.await() })
        assertEquals(2, calls.get())
        assertEquals(0, flights.inFlightCount())
    }

    @Test
    fun cancelledFollowerDoesNotCancelTheLeader() = runBlocking {
        val flights = SingleFlight<String, String>()
        val calls = AtomicInteger(0)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val block: suspend () -> String = {
            calls.incrementAndGet()
            entered.complete(Unit)
            release.await()
            "leader-result"
        }

        val leader = async { flights.run("sub") { block() } }
        entered.await()
        val follower = async(Dispatchers.Default) { flights.run("sub") { block() } }
        delay(150)
        follower.cancelAndJoin()
        assertTrue(leader.isActive)

        release.complete(Unit)
        assertEquals("leader-result", withTimeout(2000) { leader.await() })
        assertEquals(1, calls.get())
        assertEquals(0, flights.inFlightCount())
    }

    @Test
    fun failedLeaderPropagatesFailureAndReleasesSlot() = runBlocking {
        val flights = SingleFlight<String, String>()
        val calls = AtomicInteger(0)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val failingBlock: suspend () -> String = {
            calls.incrementAndGet()
            entered.complete(Unit)
            release.await()
            throw IllegalStateException("boom")
        }

        val leader = async { runCatching { flights.run("sub") { failingBlock() } } }
        entered.await()
        val follower = async(Dispatchers.Default) {
            runCatching { flights.run("sub") { failingBlock() } }
        }
        delay(150)
        release.complete(Unit)

        val leaderOutcome = withTimeout(2000) { leader.await() }
        val followerOutcome = withTimeout(2000) { follower.await() }
        assertTrue(leaderOutcome.isFailure)
        assertTrue(followerOutcome.isFailure)
        assertEquals("boom", leaderOutcome.exceptionOrNull()?.message)
        assertEquals("boom", followerOutcome.exceptionOrNull()?.message)
        assertEquals(1, calls.get())
        assertEquals(0, flights.inFlightCount())

        assertEquals("recovered", flights.run("sub") { calls.incrementAndGet(); "recovered" })
        assertEquals(2, calls.get())
        assertEquals(0, flights.inFlightCount())
    }

    @Test
    fun mapBoundedLimitsConcurrencyAndPreservesOrder() = runBlocking {
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val results = mapBounded((1..12).toList(), 3) { value ->
            val current = active.incrementAndGet()
            maxActive.updateAndGet { maxOf(it, current) }
            try {
                delay(25)
                value * 2
            } finally {
                active.decrementAndGet()
            }
        }

        assertEquals((1..12).map { it * 2 }, results)
        assertEquals(3, maxActive.get())
        assertEquals(0, active.get())
    }

    @Test
    fun mapBoundedCatchingIsolatesFailuresAndKeepsResultsOrdered() = runBlocking {
        val results = mapBoundedCatching(listOf(1, 2, 3, 4, 5), 2) { value ->
            if (value == 2 || value == 5) throw IllegalStateException("bad-$value")
            delay(5)
            value * 10
        }

        assertEquals(listOf(10, null, 30, 40, null), results.map { it.getOrNull() })
        assertEquals("bad-2", results[1].exceptionOrNull()?.message)
        assertEquals("bad-5", results[4].exceptionOrNull()?.message)
        assertEquals(0, mapBoundedCatching(emptyList<Int>(), 2) { it }.size)
    }

    @Test
    fun mapBoundedCatchingRethrowsCancellationInsteadOfCapturingIt() {
        val started = AtomicInteger(0)
        val outcome = runCatching {
            runBlocking {
                mapBoundedCatching(listOf(1, 2, 3, 4), 2) { value ->
                    started.incrementAndGet()
                    if (value == 1) throw CancellationException("child cancelled")
                    delay(1000)
                    value
                }
            }
        }

        assertTrue(outcome.isFailure)
        assertNotNull(outcome.exceptionOrNull() as? CancellationException)
        assertTrue(started.get() >= 1)
    }

    @Test
    fun coordinatorCoalescesTheWholePipelineForSameSubscription() = runBlocking {
        val key = "coordinator-test-${System.nanoTime()}"
        val calls = AtomicInteger(0)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val expected = SubscriptionUpdateResult(configCount = 2, successCount = 1)
        val first = async {
            SubscriptionUpdateCoordinator.runSubscriptionUpdate(key) {
                calls.incrementAndGet()
                entered.complete(Unit)
                release.await()
                expected
            }
        }
        entered.await()
        val second = async(Dispatchers.Default) {
            SubscriptionUpdateCoordinator.runSubscriptionUpdate(key) {
                calls.incrementAndGet()
                SubscriptionUpdateResult(failureCount = 1)
            }
        }
        delay(150)
        release.complete(Unit)

        val firstResult = withTimeout(2000) { first.await() }
        val secondResult = withTimeout(2000) { second.await() }
        assertEquals(1, calls.get())
        assertSame(expected, firstResult)
        assertSame(expected, secondResult)
        assertEquals(0, SubscriptionUpdateCoordinator.inFlightCount())
    }

    @Test
    fun boundedTimeoutCancelsChildrenAndReleasesPermits() {
        val calls = AtomicInteger(0)
        val active = AtomicInteger(0)
        assertTimeoutPreemptively(Duration.ofSeconds(5)) {
            runBlocking {
                val completed = withTimeoutOrNull(100) {
                    mapBounded((1..8).toList(), 2) { value ->
                        calls.incrementAndGet()
                        active.incrementAndGet()
                        try {
                            delay(10_000)
                            value
                        } finally {
                            active.decrementAndGet()
                        }
                    }
                }
                assertEquals(null, completed)
                assertEquals(0, active.get())
                assertTrue(calls.get() <= 2)
                assertEquals(0, SubscriptionUpdateCoordinator.inFlightCount())
            }
        }
    }
}
