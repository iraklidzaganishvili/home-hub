package com.ikohub.claude

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CBoxTreeTest {
    private fun n(id: String, parent: String? = null, started: Double = 0.0, state: CBoxNode.State = CBoxNode.State.Running,
                  ended: Double? = null, turn: String? = null, ai: CBoxNode.AI = CBoxNode.AI.Claude) =
        CBoxNode(id, parent, ai, started = started, state = state, ended = ended, turn = turn)

    private fun layout(nodes: List<CBoxNode>, max: Int = CBoxTreeLayout.INLINE_MAX) =
        CBoxTreeLayout.rows(nodes, max).map { it.prefix + it.id }

    @Test
    fun flattenGivesDepthAndConnectors() {
        val nodes = listOf(n("a", started = 1.0), n("b", "a", 2.0), n("c", "b", 3.0), n("d", "a", 4.0), n("e", "d", 5.0))
        assertEquals(listOf("a", "├ b", "│ └ c", "└ d", "  └ e"), layout(nodes))
        assertEquals(listOf(0, 1, 2, 1, 2), CBoxTreeLayout.rows(nodes).map { it.depth })
    }

    @Test
    fun codexNestsUnderItsLaunchingAgent() {
        val nodes = listOf(n("coder", started = 1.0), n("job-7", "coder", 2.0, ai = CBoxNode.AI.Codex), n("agy-1", "coder", 3.0, ai = CBoxNode.AI.Agy))
        assertEquals(listOf("coder", "├ job-7", "└ agy-1"), layout(nodes))
    }

    @Test
    fun moreRowAfterFourChildren() {
        val nodes = listOf(n("p")) + (1..6).map { n("k$it", "p", it.toDouble()) }
        val rows = CBoxTreeLayout.rows(nodes)
        assertEquals(listOf("p", "├ k1", "├ k2", "├ k3", "├ k4", "└ more:p"), rows.map { it.prefix + it.id })
        assertEquals(CBoxTreeLayout.Kind.More(2, "p"), rows.last().kind)
        assertNull(rows.last().node)
        assertEquals(7, CBoxTreeLayout.rows(nodes, Int.MAX_VALUE).size)
    }

    @Test
    fun moreRootsAndStableTieOrder() {
        val roots = listOf(n("e", started = 1.0), n("b", started = 1.0), n("a", started = 0.0), n("d", started = 1.0), n("c", started = 1.0))
        assertEquals(listOf("a", "b", "c", "d", "more:"), layout(roots))
    }

    @Test
    fun orphansBecomeRootsAndCyclesEnd() {
        assertEquals(listOf("x", "y"), layout(listOf(n("x", "missing", 1.0), n("y", "y", 2.0))))
        val cycle = listOf(n("a", "b"), n("b", "a"))
        assertEquals(listOf("a", "└ b"), layout(cycle))
    }

    @Test
    fun nodesForTurnIncludeDescendants() {
        val nodes = listOf(n("a", turn = "m1"), n("b", "a"), n("c", "b"), n("z", turn = "m2"), n("y", turn = null))
        assertEquals(listOf("a", "b", "c"), CBoxTreeLayout.nodes(nodes, "m1").map { it.id })
        assertEquals(listOf("y", "z"), CBoxTreeLayout.orphans(nodes, setOf("m1")).map { it.id }.sorted())
        assertTrue(CBoxTreeLayout.orphans(nodes, setOf("m1", "m2")).map { it.id } == listOf("y"))
    }

    @Test
    fun summaryCountsRunningOnly() {
        assertNull(CBoxTreeLayout.summary(listOf(n("a", state = CBoxNode.State.Done))))
        assertEquals("1 agent", CBoxTreeLayout.summary(listOf(n("a"), n("b", state = CBoxNode.State.Failed))))
        assertEquals("2 agents", CBoxTreeLayout.summary(listOf(n("a"), n("b", "a"))))
        // Tab chip and status line share one count: the tree once known (even with none running), else the PC's.
        assertEquals(0, CBoxTreeLayout.running(listOf(n("a", state = CBoxNode.State.Done)), fallbackRunning = 3))
        assertEquals(3, CBoxTreeLayout.running(null, fallbackRunning = 3))
        assertEquals(1, CBoxTreeLayout.running(listOf(n("a")), fallbackRunning = 0))
    }

    @Test
    fun parentAndChildBothAdvanceWithAFakeClock() {
        // The skin bug: the parent's clock froze when a child started. Here each ticks from its own start.
        val parent = n("p", started = 100.0)
        val child = n("c", "p", started = 130.0, ai = CBoxNode.AI.Codex)
        for ((now, p, c) in listOf(Triple(140.0, 40.0, 10.0), Triple(141.0, 41.0, 11.0), Triple(200.0, 100.0, 70.0))) {
            assertEquals(p, CBoxClock.elapsed(parent, now, 0.0), 0.0)
            assertEquals(c, CBoxClock.elapsed(child, now, 0.0), 0.0)
        }
        assertEquals(45.0, CBoxClock.elapsed(parent, 140.0, 5.0), 0.0) // server ahead by 5 s
        assertEquals(0.0, CBoxClock.elapsed(n("f", started = 500.0), 100.0, 0.0), 0.0)
    }

    @Test
    fun finishedNodeIsFrozen() {
        val done = n("d", started = 10.0, state = CBoxNode.State.Done, ended = 72.0)
        assertEquals(62.0, CBoxClock.elapsed(done, 1000.0, 0.0), 0.0)
        assertEquals(0.0, CBoxClock.elapsed(n("x", started = 10.0, state = CBoxNode.State.Stopped), 1000.0, 0.0), 0.0)
    }

    @Test
    fun formatMatchesClaudeCode() {
        assertEquals("0s", CBoxClock.format(-3.0))
        assertEquals("22s", CBoxClock.format(22.9))
        assertEquals("1m02s", CBoxClock.format(62.0))
        assertEquals("59m59s", CBoxClock.format(3599.0))
        assertEquals("1h05m", CBoxClock.format(3900.0))
    }

    @Test
    fun dotDimsAsSoonAsItFinishes() {
        val done = n("d", state = CBoxNode.State.Done, ended = 100.0)
        // 1.8.2: no 5 s bright linger.
        assertEquals(CBoxNodeStyle.Dot.Dim, CBoxNodeStyle.dot(done, 100.0, 0.0))
        assertEquals(CBoxNodeStyle.Dot.Accent, CBoxNodeStyle.dot(n("r"), 100.0, 0.0))
        assertEquals(CBoxNodeStyle.Dot.Codex, CBoxNodeStyle.dot(n("c", ai = CBoxNode.AI.Codex), 0.0, 0.0))
        assertEquals(CBoxNodeStyle.Dot.Agy, CBoxNodeStyle.dot(n("g", ai = CBoxNode.AI.Agy), 0.0, 0.0))
        assertEquals(CBoxNodeStyle.Dot.Failed, CBoxNodeStyle.dot(n("f", state = CBoxNode.State.Failed, ended = 0.0), 999.0, 0.0))
        assertEquals(CBoxNodeStyle.Dot.Dim, CBoxNodeStyle.dot(n("s", state = CBoxNode.State.Stopped, ended = 100.0), 100.0, 0.0))
        assertEquals("◌", CBoxNodeStyle.glyph(CBoxNodeStyle.Dot.Dim))
        assertEquals("●", CBoxNodeStyle.glyph(CBoxNodeStyle.Dot.Codex))
    }

    @Test
    fun detailLine() {
        val node = CBoxNode("a", type = "coder", label = "backend slice", model = "opus", effort = "medium", started = 1000.0, tokens = 48_200)
        assertEquals("backend slice · opus/m · 1m02s · 48k", CBoxNodeStyle.detail(node, 1062.0, 0.0))
        val bare = CBoxNode("b", state = CBoxNode.State.Done, started = 1000.0, ended = 1005.0, badge = "DONE")
        assertEquals("5s · DONE", CBoxNodeStyle.detail(bare, 1099.0, 0.0))
        // No `started` from the PC (decoded as 0): no clock at all (reference app), never "since 1970", running or finished.
        assertEquals("coder · 48k", CBoxNodeStyle.detail(node.copy(label = "coder", model = "", effort = "", started = 0.0), 1062.0, 0.0))
        assertEquals("DONE", CBoxNodeStyle.detail(bare.copy(started = 0.0), 1099.0, 0.0))
        // Finished without an end: a dash.
        assertEquals("—", CBoxNodeStyle.detail(bare.copy(ended = null, badge = null), 1099.0, 0.0))
        assertEquals("950", CBoxNodeStyle.tokens(950))
        assertEquals("1.2M", CBoxNodeStyle.tokens(1_250_000))
        assertEquals("h", CBoxNodeStyle.modelEffort(CBoxNode("x", effort = "High")))
        // reference app CBoxEffort.short: medium and max must not both read "m".
        assertEquals("opus/max", CBoxNodeStyle.modelEffort(CBoxNode("x", model = "opus", effort = "max")))
        assertEquals("xh", CBoxNodeStyle.modelEffort(CBoxNode("x", effort = "xhigh")))
        assertEquals("l", CBoxNodeStyle.modelEffort(CBoxNode("x", effort = "low")))
        assertEquals("ult", CBoxNodeStyle.modelEffort(CBoxNode("x", effort = "ultra")))
    }

    /** reference app CBoxTreeGroups: under the turn; the rest after the last message; finished older history hidden. */
    @Test
    fun inlineGroups() {
        val tree = listOf(
            CBoxNode("a", type = "coder", started = 1.0, turn = "m2"),
            CBoxNode("a1", parent = "a", started = 2.0),
            CBoxNode("old", state = CBoxNode.State.Done, started = 1.0, ended = 5.0, turn = "m0"),
            CBoxNode("oldkid", parent = "old", state = CBoxNode.State.Done, started = 1.0, ended = 5.0),
            CBoxNode("live", started = 1.0, turn = "m0"),
            CBoxNode("free", started = 1.0),
        )
        val all = CBoxTreeLayout.groups(tree, setOf("m1", "m2"))
        assertEquals(listOf("a", "a1"), all.byTurn.getValue("m2").map { it.id })
        assertEquals(setOf("m2"), all.byTurn.keys)
        assertEquals(listOf("old", "oldkid", "live", "free"), all.orphans.map { it.id })
        val paged = CBoxTreeLayout.groups(tree, setOf("m1", "m2"), olderHidden = true)
        assertEquals("finished older subtree stays in the sheet only", listOf("live", "free"), paged.orphans.map { it.id })
        assertEquals(CBoxTreeLayout.Groups(), CBoxTreeLayout.groups(emptyList(), setOf("m1")))
    }

    @Test
    fun summaryFallsBackToTheSessionCountOnlyWithoutATree() {
        assertEquals("2 agents", CBoxTreeLayout.summary(null, fallbackRunning = 2))
        assertEquals(null, CBoxTreeLayout.summary(emptyList(), fallbackRunning = 2))
        assertEquals("1 agent", CBoxTreeLayout.summary(listOf(CBoxNode("a")), fallbackRunning = 0))
    }
}
