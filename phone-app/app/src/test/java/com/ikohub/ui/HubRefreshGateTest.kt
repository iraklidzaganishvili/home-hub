package com.ikohub.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HubRefreshGateTest {
    @Test
    fun pullSpinsForAtLeastTheMinimumEvenWhenTheReloadIsInstant() = runTest {
        var fetches = 0
        val gate = HubRefreshGate { fetches++ }
        assertTrue(gate.pull(this))
        runCurrent()
        assertEquals(1, fetches)
        assertTrue(gate.refreshing)
        advanceTimeBy(HubRefreshGate.MIN_VISIBLE_MS - 1)
        runCurrent()
        assertTrue("spinner must not flash", gate.refreshing)
        advanceTimeBy(2)
        runCurrent()
        assertFalse(gate.refreshing)
    }

    @Test
    fun pullSpinsUntilASlowReloadFinishes() = runTest {
        val done = CompletableDeferred<Unit>()
        val gate = HubRefreshGate { done.await() }
        gate.pull(this)
        advanceTimeBy(5_000)
        assertTrue(gate.refreshing)
        done.complete(Unit)
        runCurrent()
        assertFalse(gate.refreshing)
    }

    @Test
    fun aPullWhileRefreshingIsIgnored() = runTest {
        var fetches = 0
        val done = CompletableDeferred<Unit>()
        val gate = HubRefreshGate { fetches++; done.await() }
        assertTrue(gate.pull(this))
        runCurrent()
        assertFalse(gate.pull(this))
        runCurrent()
        done.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, fetches)
        assertFalse(gate.refreshing)
    }

    @Test
    fun aDisabledGateIgnoresPulls() = runTest {
        var fetches = 0
        val gate = HubRefreshGate { fetches++ }
        gate.enabled = false
        assertFalse(gate.pull(this))
        advanceUntilIdle()
        assertEquals(0, fetches)
        assertFalse(gate.refreshing)
    }

    @Test
    fun spinnerIsClearedWhenTheReloadFails() = runTest {
        val gate = HubRefreshGate { error("offline") }
        gate.pull(this) // a failed reload must not crash the screen either
        advanceUntilIdle()
        assertFalse(gate.refreshing)
    }

    @Test
    fun leavingTheForegroundClearsTheSpinnerAndCancelsThePull() = runTest {
        val never = CompletableDeferred<Unit>()
        var cancelled = false
        val gate = HubRefreshGate {
            try { never.await() } catch (e: kotlinx.coroutines.CancellationException) { cancelled = true; throw e }
        }
        gate.pull(this)
        runCurrent()
        gate.enabled = false
        runCurrent()
        assertFalse(gate.refreshing)
        assertTrue(cancelled)
        // Back in the foreground a new pull works again (the lock was released).
        gate.enabled = true
        assertTrue(gate.pull(this))
        runCurrent()
        assertTrue(gate.refreshing)
        gate.enabled = false
    }

    @Test
    fun autoReloadAndPullShareOneFetchWhenTheyOverlap() = runTest {
        var fetches = 0
        val done = CompletableDeferred<Unit>()
        val gate = HubRefreshGate { fetches++; done.await() }
        val auto = launch { gate.reload() }
        runCurrent()
        assertTrue(gate.pull(this))
        runCurrent()
        assertEquals("pull joins the running reload instead of starting a second", 1, fetches)
        assertTrue(gate.refreshing)
        done.complete(Unit)
        advanceUntilIdle()
        auto.join()
        assertEquals(1, fetches)
        assertFalse(gate.refreshing)
    }

    /** after an edit the reload must not join a fetch that started before the edit. */
    @Test
    fun aFreshReloadWaitsForTheRunningOneThenFetchesAgain() = runTest {
        var fetches = 0
        val first = CompletableDeferred<Unit>()
        val gate = HubRefreshGate { fetches++; if (fetches == 1) first.await() }
        val auto = launch { gate.reload() }
        runCurrent()
        val fresh = launch { gate.reloadFresh() }
        runCurrent()
        assertEquals("waits for the running fetch", 1, fetches)
        first.complete(Unit)
        advanceUntilIdle()
        auto.join(); fresh.join()
        assertEquals("then fetches again", 2, fetches)
    }

    @Test
    fun autoReloadNeverShowsTheSpinner() = runTest {
        val done = CompletableDeferred<Unit>()
        val gate = HubRefreshGate { done.await() }
        launch { gate.reload() }
        runCurrent()
        assertFalse(gate.refreshing)
        done.complete(Unit)
        advanceUntilIdle()
        assertFalse(gate.refreshing)
    }

    @Test
    fun sequentialReloadsEachFetch() = runTest {
        var fetches = 0
        val gate = HubRefreshGate { fetches++ }
        gate.reload()
        gate.reload()
        assertEquals(2, fetches)
    }

    @Test
    fun theReloadActionCanBeSwappedForTheLatestScreenState() = runTest {
        val seen = mutableListOf<String>()
        val gate = HubRefreshGate { seen += "old" }
        gate.action = { seen += "new" }
        gate.reload()
        assertEquals(listOf("new"), seen)
    }
}
