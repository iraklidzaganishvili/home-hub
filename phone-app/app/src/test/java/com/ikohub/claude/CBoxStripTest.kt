package com.ikohub.claude

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.8.2: the bottom running-agents strip (the agents band) and the session chip's state dot. */
class CBoxStripTest {
    private val t0 = 1_763_859_000.0

    private fun node(id: String, state: CBoxNode.State = CBoxNode.State.Running, parent: String? = null, started: Double = t0,
                     tokens: Int? = null, window: Int? = null) =
        CBoxNode(id, parent, type = id, label = "task $id", model = "opus", effort = "high", state = state, started = started,
            ended = if (state == CBoxNode.State.Running) null else t0 + 1, tokens = tokens, contextWindow = window)

    @Test
    fun onlyRunningAgentsAndAFinishedOneLeavesAtOnce() {
        val tree = listOf(node("a"), node("b", CBoxNode.State.Done, started = t0 - 1), node("c", CBoxNode.State.Failed),
            node("d", CBoxNode.State.Stopped), node("e", CBoxNode.State.Unknown))
        val strip = CBoxStrip.of(tree)
        assertEquals(listOf("a"), strip.rows.map { it.second.id })
        // b ended 1 s ago: the tree would still draw it bright (5 s), the strip doesn't.
        assertTrue(CBoxClock.isBright(tree[1], t0 + 2, 0.0))
        assertEquals(0, strip.more)
    }

    @Test
    fun nothingRunningMeansNoStrip() {
        assertFalse(CBoxStrip.of(null).visible)
        assertFalse(CBoxStrip.of(emptyList()).visible)
        assertFalse(CBoxStrip.of(listOf(node("a", CBoxNode.State.Done))).visible)
        assertTrue(CBoxStrip.of(listOf(node("a"))).visible)
    }

    @Test
    fun capsAtThreeRowsThenMore() {
        val tree = (1..5).map { node("w$it", started = t0 + it) }
        val strip = CBoxStrip.of(tree)
        assertEquals(listOf("w1", "w2", "w3"), strip.rows.map { it.second.id })
        assertEquals(2, strip.more)
    }

    @Test
    fun aRunningChildNestsUnderItsRunningParentAndOutlivesAFinishedOne() {
        val strip = CBoxStrip.of(listOf(node("p"), node("k", parent = "p", started = t0 + 1)))
        assertEquals(listOf("" to "p", "└ " to "k"), strip.rows.map { it.first to it.second.id })
        val orphan = CBoxStrip.of(listOf(node("p", CBoxNode.State.Done), node("k", parent = "p", started = t0 + 1)))
        assertEquals(listOf("" to "k"), orphan.rows.map { it.first to it.second.id })
    }

    @Test
    fun contextShowsTheWindowOnlyWhenKnown() {
        assertEquals("29k/1M", CBoxStrip.context(29_000, 1_000_000))
        assertEquals("29k/200k", CBoxStrip.context(29_400, 200_000))
        assertEquals("29k", CBoxStrip.context(29_000, null))
        assertEquals("1.2M/2M", CBoxStrip.context(1_250_000, 2_000_000))
        assertNull(CBoxStrip.context(null, 1_000_000))
        assertNull(CBoxStrip.context(0, null))
    }

    @Test
    fun rowReadsLikeTheBandAndTheClockTicksFromStarted() {
        val n = node("coder", started = t0, tokens = 29_000, window = 1_000_000).copy(label = "fix desk scaling")
        assertEquals("coder  fix desk scaling · opus/h · 2m14s · 29k/1M", CBoxStrip.line(n, t0 + 134, 0.0))
        assertEquals("opus/h · 2m15s · 29k/1M", CBoxStrip.meta(n, t0 + 135, 0.0))
        // Server clock = phone + skew.
        assertEquals("opus/h · 45s · 29k/1M", CBoxStrip.meta(n, t0 + 40, 5.0))
        assertEquals("opus/h · 1h05m", CBoxStrip.meta(n.copy(tokens = null), t0 + 3900, 0.0))
        // No window → tokens only; no model/effort/label → just the type and clock.
        assertEquals("coder  fix desk scaling · opus/h · 10s · 29k", CBoxStrip.line(n.copy(contextWindow = null), t0 + 10, 0.0))
        assertEquals("agent  10s", CBoxStrip.line(CBoxNode("x", started = t0), t0 + 10, 0.0))
    }

    @Test
    fun wireReadsContextWindow() {
        val tree = CBoxJson.snapshot("""{"session":{"id":"s1"},"tree":[{"id":"n1","state":"running","started":$t0,
            "tokens":29000,"context_window":1000000},{"id":"n2","state":"running","started":$t0}]}""").tree
        assertEquals(1_000_000, tree[0].contextWindow)
        assertNull(tree[1].contextWindow)
    }

    // ---- chip state dot: real contrast in every state, selected and not (the user's palette, MainActivity HubColors) ----

    private val accent = Color(0xFFFFAD77)
    private val bg = Color(0xFF151210)
    private val dim = Color(0xFFD3BCAD)
    private val faint = Color(0xFF9D8473)

    private fun over(top: Color, alpha: Float, under: Color) =
        Color(top.red * alpha + under.red * (1 - alpha), top.green * alpha + under.green * (1 - alpha), top.blue * alpha + under.blue * (1 - alpha))

    private fun contrast(a: Color, b: Color): Double {
        val (hi, lo) = listOf(a.luminance() + 0.05, b.luminance() + 0.05).sortedDescending()
        return (hi / lo).toDouble()
    }

    @Test
    fun chipDotStandsOutInEveryState() {
        for (selected in listOf(true, false)) {
            val chip = if (selected) accent else over(accent, 0.16f, bg)
            for (state in CBoxState.entries) {
                val (fill, ring) = chipDot(state, selected, accent, bg, dim, faint)
                // The dot is seen either by its fill against the chip, or by the ring around it.
                val seen = maxOf(contrast(fill, chip), minOf(contrast(ring, chip), contrast(fill, ring)))
                assertTrue("$state selected=$selected: contrast $seen", seen >= 3.0)
                assertTrue("$state selected=$selected: the dot never reuses the chip accent", fill != accent)
            }
        }
        // Working, needs you and idle look different from each other.
        val fills = listOf(CBoxState.Working, CBoxState.Waiting, CBoxState.Idle).map { chipDot(it, false, accent, bg, dim, faint).first }
        assertEquals(3, fills.toSet().size)
    }
}
