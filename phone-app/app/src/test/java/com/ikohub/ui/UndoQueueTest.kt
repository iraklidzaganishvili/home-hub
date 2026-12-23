package com.ikohub.ui

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The deferred End / Mark seen (12-03): a bug here ends a chat the user took back, ends one twice, or loses an alert ack.
 * Real coroutines on runBlocking's loop with a short window.
 */
class UndoQueueTest {
    private class Spy(val ok: Boolean = true, val throws: Boolean = false) {
        var calls = 0
        var restored = 0
        val restore = { restored++; Unit }
        val commit: suspend () -> Boolean = {
            calls++
            if (throws) error("PC refused")
            ok
        }
    }

    @Test
    fun undoMakesNoCallAndBringsTheRowBack() = runBlocking {
        val q = UndoQueue(this, windowMs = 40)
        val a = Spy()
        q.offer("Chat ended", a.restore, a.commit)
        q.undo()
        delay(120)
        q.flush() // leaving the screen after an undo sends nothing either
        yield()
        assertEquals(0, a.calls)
        assertEquals(1, a.restored)
        assertNull(q.pending)
    }

    @Test
    fun theWindowPassingMakesExactlyOneCall() = runBlocking {
        val q = UndoQueue(this, windowMs = 40)
        val a = Spy()
        q.offer("Chat ended", a.restore, a.commit)
        assertEquals("nothing is sent inside the window", 0, a.calls)
        delay(120)
        q.flush(); q.undo(); yield()
        assertEquals(1, a.calls)
        assertEquals("a late Undo can't bring back what was sent", 0, a.restored)
        assertNull(q.pending)
    }

    @Test
    fun leavingTheScreenSendsAtOnceAndTheTimerDoesNotSendAgain() = runBlocking {
        val q = UndoQueue(this, windowMs = 40)
        val a = Spy()
        q.offer("Marked seen", a.restore, a.commit)
        q.flush(); yield()
        assertEquals(1, a.calls)
        q.flush() // the bar's dispose and foreground=false can both fire
        delay(120)
        assertEquals(1, a.calls)
        assertEquals(0, a.restored)
    }

    @Test
    fun aFailedCallBringsTheRowBack() = runBlocking {
        val q = UndoQueue(this, windowMs = 40)
        val refused = Spy(ok = false)
        val threw = Spy(throws = true)
        q.offer("Marked seen", refused.restore, refused.commit)
        delay(120)
        q.offer("Marked seen", threw.restore, threw.commit)
        q.flush(); yield()
        assertEquals(1, refused.calls); assertEquals(1, refused.restored)
        assertEquals(1, threw.calls); assertEquals(1, threw.restored)
    }

    @Test
    fun aSecondActionSendsTheFirstAndUndoTakesBackOnlyTheSecond() = runBlocking {
        val q = UndoQueue(this, windowMs = 40)
        val first = Spy()
        val second = Spy()
        q.offer("Chat ended", first.restore, first.commit)
        q.offer("Chat ended", second.restore, second.commit)
        yield()
        assertEquals(1, first.calls)
        q.undo()
        delay(120)
        assertEquals(0, second.calls); assertEquals(1, second.restored)
        assertEquals(1, first.calls); assertEquals(0, first.restored)
    }
}
