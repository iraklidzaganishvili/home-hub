package com.ikohub.claude

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.8.2: the chat's per-turn tree folds finished agents like Claude Code's `⎿ Done`. */
class CBoxInlineTest {
    private val t0 = 1_000.0
    private val run = CBoxNode.State.Running
    private val done = CBoxNode.State.Done

    private fun n(id: String, state: CBoxNode.State = run, parent: String? = null, started: Double = t0, ended: Double? = null,
                  tokens: Int? = null, label: String = "", badge: String? = null) =
        CBoxNode(id, parent, type = id, label = label, state = state, started = started,
            ended = ended ?: if (state == run) null else started + 10, tokens = tokens, badge = badge)

    @Test
    fun blockFoldsOnlyWhenEveryAgentFinished() {
        assertFalse(CBoxInline.blockDone(emptyList()))
        assertFalse(CBoxInline.blockDone(listOf(n("a", done), n("b"))))
        assertTrue(CBoxInline.blockDone(listOf(n("a", done), n("b", CBoxNode.State.Failed), n("c", CBoxNode.State.Stopped))))
        // A state this phone can't read is not "finished": the block stays open.
        assertFalse(CBoxInline.blockDone(listOf(n("a", done), n("u", CBoxNode.State.Unknown))))
    }

    @Test
    fun aFinishedNodeFoldsOnlyWhenItsWholeSubtreeFinished() {
        val tree = listOf(n("p", done), n("k", run, parent = "p"), n("q", done), n("q1", done, parent = "q"), n("r"))
        assertEquals(setOf("q", "q1"), CBoxInline.foldable(tree))
        // Cycle-safe.
        assertEquals(setOf("x", "y"), CBoxInline.foldable(listOf(n("x", done, parent = "y"), n("y", done, parent = "x"))))
    }

    @Test
    fun doneLineReadsLikeClaudeCode() {
        val c = n("coder", done, started = t0, ended = t0 + 134, tokens = 29_000, label = "fix desk scaling")
        assertEquals("coder  fix desk scaling · Done · 2m14s · 29k", CBoxInline.doneLine(c, t0 + 999, 0.0))
        assertEquals("✓", CBoxInline.glyph(c))
        // The ledger's DONE repeats the word: dropped; PARTIAL is news: kept. Folded children counted.
        assertEquals("coder  fix desk scaling · Done · 2m14s · 29k", CBoxInline.doneLine(c.copy(badge = "DONE"), t0, 0.0))
        assertEquals("coder  fix desk scaling · Done · PARTIAL · 2m14s · 29k · +2",
            CBoxInline.doneLine(c.copy(badge = "PARTIAL"), t0, 0.0, hidden = 2))
        val f = n("gp", CBoxNode.State.Failed, started = t0, ended = t0 + 5)
        assertEquals("✗" to "gp  Failed · 5s", CBoxInline.glyph(f) to CBoxInline.doneLine(f, t0, 0.0))
        val s = n("gp", CBoxNode.State.Stopped).copy(ended = null)
        assertEquals("◼" to "gp  Stopped", CBoxInline.glyph(s) to CBoxInline.doneLine(s, t0, 0.0))
    }

    @Test
    fun blockLineCountsAndSpansFirstStartToLastEnd() {
        val a = n("a", done, started = t0, ended = t0 + 100)
        val b = n("b", done, started = t0 + 50, ended = t0 + 250)
        val c = n("c", done, started = t0 + 10, ended = t0 + 20)
        assertEquals("✓ 3 agents done · 4m10s", CBoxInline.blockLine(listOf(a, b, c)))
        assertEquals("✓ 1 agent done · 1m40s", CBoxInline.blockLine(listOf(a)))
        assertEquals("✗ 2 agents done · 1 failed · 4m10s", CBoxInline.blockLine(listOf(a, b.copy(state = CBoxNode.State.Failed))))
        assertNull(CBoxInline.span(listOf(a.copy(ended = null))))
        assertEquals("✓ 1 agent done", CBoxInline.blockLine(listOf(a.copy(started = 0.0))))
    }

    @Test
    fun foldedRowsHideTheirChildrenInTheLayout() {
        val tree = listOf(n("q", done), n("q1", done, parent = "q"), n("q2", done, parent = "q"), n("r"))
        val rows = CBoxTreeLayout.rows(tree, collapsed = CBoxInline.foldable(tree))
        assertEquals(listOf("q", "r"), rows.mapNotNull { it.node?.id })
        assertEquals(2, rows.first().hidden)
    }
}
