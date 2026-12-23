package com.ikohub.claude

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** R3 3.7: when "done" / "needs you" fire. This is what would misfire live, so every edge is pinned here. */
class ClaudeTurnWatchTest {
    private fun hooks(phase: CBoxLive.Phase, turnStart: Double? = null, since: Double? = null, wait: CBoxLive.Wait? = null,
                      system: Boolean = false, agents: Int = 0) =
        CBoxLive(phase = phase, turnStartedAt = turnStart, since = since, wait = wait, turnSystem = system, agentsRunning = agents)

    private fun chat(id: String = "c1", state: CBoxState = CBoxState.Idle, live: CBoxLive? = null, title: String = "fix grades",
                     prompt: CBoxPrompt? = null) = CBoxSession(id, title = title, state = state, live = live, prompt = prompt)

    private fun working(id: String = "c1", start: Double = 100.0, system: Boolean = false) =
        chat(id, CBoxState.Working, hooks(CBoxLive.Phase.Working, turnStart = start, system = system))
    private fun idle(id: String = "c1", since: Double? = null, agents: Int = 0) =
        chat(id, CBoxState.Idle, hooks(CBoxLive.Phase.Idle, since = since, agents = agents))
    private fun question(id: String = "c1", q: String = "Which DB?", since: Double = 150.0) =
        chat(id, CBoxState.Working, hooks(CBoxLive.Phase.Waiting, turnStart = 100.0,
            wait = CBoxLive.Wait("question", since, listOf(CBoxLive.Question(q, listOf("pg", "sqlite"))))))

    @Test fun workingThenIdleHeldPostsDoneWithTheTurnLength() {
        val w = ClaudeTurnWatch()
        assertEquals(emptyList<ClaudeAlert>(), w.step(listOf(working()), 110.0))
        assertTrue(w.busy)
        assertEquals(emptyList<ClaudeAlert>(), w.step(listOf(idle(since = 225.0)), 226.0))
        assertTrue("the hold keeps the watch stepping", w.pending)
        assertEquals(emptyList<ClaudeAlert>(), w.step(listOf(idle(since = 225.0)), 228.0))
        val done = w.step(listOf(idle(since = 225.0)), 229.5)
        assertEquals(listOf(ClaudeAlert.Done("c1", "fix grades", 125L)), done)
        assertEquals("fix grades: done · worked 2m 05s", ClaudeAlerts.titleOf(done.single()))
        assertFalse(w.busy)
        // Once only.
        assertEquals(emptyList<ClaudeAlert>(), w.step(listOf(idle(since = 225.0)), 240.0))
    }

    @Test fun aHiddenTurnInsideTheHoldIsOneTurnNotTwoDones() {
        val w = ClaudeTurnWatch()
        w.step(listOf(working(start = 100.0)), 101.0)
        w.step(listOf(idle(agents = 1)), 200.0)
        // A background agent reports back: Claude works again 1 s later, the "done" waits.
        assertEquals(emptyList<ClaudeAlert>(), w.step(listOf(working(start = 201.0, system = true)), 201.0))
        assertEquals(emptyList<ClaudeAlert>(), w.step(listOf(idle(since = 230.0)), 230.0))
        val out = w.step(listOf(idle(since = 230.0)), 233.0)
        assertEquals(1, out.size)
        assertEquals("the first turn's start is kept", 130L, (out.single() as ClaudeAlert.Done).workedSecs)
    }

    @Test fun aSystemTurnAfterTheDoneIsQuiet() {
        val w = ClaudeTurnWatch()
        w.step(listOf(working(start = 100.0)), 101.0)
        w.step(listOf(idle()), 200.0)
        assertEquals(1, w.step(listOf(idle()), 204.0).size)
        w.step(listOf(working(start = 300.0, system = true)), 300.0)
        w.step(listOf(idle()), 310.0)
        val again = w.step(listOf(idle()), 314.0).single() as ClaudeAlert.Done
        assertTrue(again.quiet)
        assertFalse(ClaudeAlerts.loud(again, 314.0))
    }

    @Test fun waitingPostsNeedsYouOncePerWaitAfterItsHold() {
        val w = ClaudeTurnWatch()
        w.step(listOf(working()), 101.0)
        assertEquals(emptyList<ClaudeAlert>(), w.step(listOf(question()), 150.0))
        assertEquals(listOf(ClaudeAlert.NeedsYou("c1", "fix grades", "Which DB?")), w.step(listOf(question()), 151.6))
        assertEquals(emptyList<ClaudeAlert>(), w.step(listOf(question()), 170.0))
        // Answered, works on, asks something else: a new wait.
        w.step(listOf(working()), 180.0)
        w.step(listOf(question(q = "Deploy now?", since = 190.0)), 190.0)
        assertEquals("Deploy now?", (w.step(listOf(question(q = "Deploy now?", since = 190.0)), 192.0).single() as ClaudeAlert.NeedsYou).what)
    }

    @Test fun aFlashOfWaitingShorterThanTheHoldSaysNothing() {
        val w = ClaudeTurnWatch()
        w.step(listOf(working()), 101.0)
        w.step(listOf(question()), 150.0)
        assertEquals(emptyList<ClaudeAlert>(), w.step(listOf(working()), 151.0))
    }

    @Test fun waitingThenIdleIsNotDone() {
        val w = ClaudeTurnWatch()
        w.step(listOf(working()), 101.0)
        w.step(listOf(question()), 150.0)
        w.step(listOf(question()), 152.0)
        // the user pressed Esc on the PC: Claude stops; no "done" for a turn he ended himself.
        w.step(listOf(idle()), 160.0)
        assertEquals(emptyList<ClaudeAlert>(), w.step(listOf(idle()), 170.0))
    }

    @Test fun theFocusedChatIsNeverNotifiedAndTheTransitionIsUsedUp() {
        val w = ClaudeTurnWatch()
        w.step(listOf(working()), 101.0)
        w.step(listOf(idle()), 200.0, focused = "c1")
        assertEquals(emptyList<ClaudeAlert>(), w.step(listOf(idle()), 204.0, focused = "c1"))
        // the user left the chat afterwards: that old "done" doesn't fire late.
        assertEquals(emptyList<ClaudeAlert>(), w.step(listOf(idle()), 210.0, focused = null))
        // Another chat still notifies while c1 is focused.
        w.step(listOf(working("c2")), 300.0, focused = "c1")
        w.step(listOf(idle("c2")), 301.0, focused = "c1")
        assertEquals(listOf("c2"), w.step(listOf(idle("c2")), 305.0, focused = "c1").map { it.sessionId })
    }

    @Test fun firstSightIsOldNewsAndStartingThenIdleIsNotDone() {
        val w = ClaudeTurnWatch()
        w.step(listOf(idle(), question("c2")), 100.0)
        assertEquals(emptyList<ClaudeAlert>(), w.step(listOf(idle(), question("c2")), 110.0))
        val starting = chat("c3", CBoxState.Starting)
        w.step(listOf(starting), 120.0)
        w.step(listOf(chat("c3", CBoxState.Idle)), 125.0)
        assertEquals(emptyList<ClaudeAlert>(), w.step(listOf(chat("c3", CBoxState.Idle)), 130.0))
    }

    @Test fun withoutLiveTheWireStateDrivesItAndAnUnseenStartIsUntimed() {
        val w = ClaudeTurnWatch()
        // The watch began mid-turn: it can't say how long Claude worked.
        w.step(listOf(chat(state = CBoxState.Working)), 100.0)
        w.step(listOf(chat(state = CBoxState.Idle)), 160.0)
        assertEquals(listOf(ClaudeAlert.Done("c1", "fix grades", null)), w.step(listOf(chat(state = CBoxState.Idle)), 163.0))
        assertEquals("fix grades: done", ClaudeAlerts.titleOf(ClaudeAlert.Done("c1", "fix grades", null)))
        // A turn it saw start is timed from that moment.
        w.step(listOf(chat(state = CBoxState.Working)), 200.0)
        w.step(listOf(chat(state = CBoxState.Idle)), 245.0)
        assertEquals(45L, (w.step(listOf(chat(state = CBoxState.Idle)), 248.0).single() as ClaudeAlert.Done).workedSecs)
    }

    @Test fun pidFileLiveDoesNotOverrideTheState() {
        val w = ClaudeTurnWatch()
        val pid = CBoxLive(phase = CBoxLive.Phase.Idle, source = "pidfile")
        w.step(listOf(chat(state = CBoxState.Working, live = pid)), 100.0)
        assertTrue(w.busy)
    }

    @Test fun aStoppedOrRemovedChatDropsItsTurn() {
        val w = ClaudeTurnWatch()
        w.step(listOf(working()), 101.0)
        w.step(listOf(idle()), 200.0)
        // Ended within the hold: nothing.
        w.step(listOf(chat(state = CBoxState.Stopped)), 201.0)
        assertEquals(emptyList<ClaudeAlert>(), w.step(listOf(chat(state = CBoxState.Stopped)), 210.0))
        w.step(listOf(working("c2")), 300.0)
        w.step(emptyList(), 301.0)
        assertEquals(emptyList<ClaudeAlert>(), w.step(listOf(idle("c2")), 310.0))
    }

    @Test fun repeatsOfOneChatGoQuietForAMinute() {
        val a = ClaudeAlert.NeedsYou("q1", "t", "x")
        assertTrue(ClaudeAlerts.loud(a, 1000.0))
        assertFalse(ClaudeAlerts.loud(a, 1030.0))
        assertTrue(ClaudeAlerts.loud(a, 1061.0))
        assertTrue(ClaudeAlerts.loud(ClaudeAlert.NeedsYou("q2", "t", "x"), 1031.0))
    }
}
