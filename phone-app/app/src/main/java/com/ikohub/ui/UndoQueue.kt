package com.ikohub.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How long "Chat ended · Undo" / "Marked seen · Undo" stays up before the real call is made. Milliseconds. */
const val UNDO_WINDOW_MS = 5_000L

/**
 * One action at a time that waits [windowMs] before it really runs, so Undo can take it back with nothing sent (the user
 * 12-03: ending a chat kills Claude on the PC, and an alert marked seen can't be un-marked, so no confirm dialog but
 * no call either until the window passes).
 *
 * The caller hides the row before [offer]. [undo] calls `restore` and makes no call. When the window passes, or on
 * [flush] (the screen or the app is being left, or a second action is offered), `commit` runs exactly once on [scope];
 * if it returns false or throws, `restore` brings the row back (the caller shows its own error). Main thread only.
 */
class UndoQueue(private val scope: CoroutineScope, private val windowMs: Long = UNDO_WINDOW_MS) {
    class Pending internal constructor(
        val message: String,
        internal val restore: () -> Unit,
        internal val commit: suspend () -> Boolean,
    ) {
        internal var settled = false
        internal var timer: Job? = null
    }

    /** What the undo bar shows; null = nothing waiting. */
    var pending: Pending? by mutableStateOf(null)
        private set

    fun offer(message: String, restore: () -> Unit, commit: suspend () -> Boolean) {
        flush()
        val p = Pending(message, restore, commit)
        pending = p
        p.timer = scope.launch { delay(windowMs); run(p) }
    }

    /** Takes the waiting action back: the row returns and no call is made. */
    fun undo() {
        val p = pending ?: return
        pending = null
        if (p.settled) return
        p.settled = true
        p.timer?.cancel()
        p.restore()
    }

    /** Runs the waiting action now instead of at the end of the window (the screen or the app is being left). */
    fun flush() {
        val p = pending ?: return
        p.timer?.cancel()
        run(p)
    }

    private fun run(p: Pending) {
        if (p.settled) return
        p.settled = true
        if (pending === p) pending = null
        scope.launch {
            val ok = try { p.commit() } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
            if (!ok) p.restore()
        }
    }
}
