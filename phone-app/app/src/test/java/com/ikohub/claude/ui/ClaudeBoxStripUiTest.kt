package com.ikohub.claude.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import com.ikohub.claude.CBoxEvent
import com.ikohub.claude.CBoxNode
import com.ikohub.claude.CBoxState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.8.2: the running-agents strip above the composer and the Agent tree key on the top row. */
class ClaudeBoxStripUiTest : CBoxUiTestBase() {
    private val t0 = wallNow()

    private fun stripRows() =
        rule.onAllNodesWithContentDescription("Agent: ", substring = true, useUnmergedTree = true).fetchSemanticsNodes().size
    private fun stripRow(type: String) = rule.onNodeWithContentDescription("Agent: $type", substring = true, useUnmergedTree = true)

    private fun launchWith(tree: List<CBoxNode>) {
        add(session("s1", "one", CBoxState.Working), user("u1", 1, "go"), assistant("a1", 2, "Spawning."))
        fake.trees["s1"] = tree
        launch()
    }

    @Test
    fun runningAgentsSitAboveTheComposerAndADoneOneLeavesAtOnce() {
        launchWith(listOf(
            CBoxNode("c1", null, type = "coder", label = "fix desk scaling", model = "opus", effort = "high", started = t0 - 134,
                tokens = 29_000, contextWindow = 1_000_000, turn = "a1"),
            CBoxNode("r1", null, type = "researcher", label = "read docs", model = "sonnet", effort = "medium", started = t0 - 20,
                tokens = 4_200, turn = "a1"),
            CBoxNode("old", null, type = "planner", state = CBoxNode.State.Done, started = t0 - 300, ended = t0 - 1, turn = "a1"),
        ))
        assertEquals("running only", 2, stripRows())
        val coder = stripRow("coder").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription].joinToString()
        assertTrue(coder, Regex("""Agent: coder {2}fix desk scaling · opus/h · 2m1\ds · 29k/1M""").matches(coder))
        assertTrue(stripRows() == 2 && rule.onAllNodesWithContentDescription("Agent: planner", substring = true,
            useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        // Strip sits right above the composer.
        val strip = stripRow("researcher").getBoundsInRoot()
        val field = composer().getBoundsInRoot()
        assertTrue("strip above the composer (${strip.bottom} <= ${field.top})", strip.bottom <= field.top)
        // c1 finishes: gone from the strip on that event, no 5 s linger.
        h.push(CBoxEvent.Tree("s1", fake.trees.getValue("s1").map {
            if (it.id == "c1") it.copy(state = CBoxNode.State.Done, ended = wallNow()) else it
        }, wallNow()), "e-1")
        idle()
        assertEquals(1, stripRows())
        stripRow("researcher").assertIsDisplayed()
        // Nothing running: no strip at all.
        h.push(CBoxEvent.Tree("s1", fake.trees.getValue("s1").map { it.copy(state = CBoxNode.State.Done, ended = wallNow()) }, wallNow()), "e-2")
        idle()
        assertEquals(0, stripRows())
        assertEquals(0, rule.onAllNodesWithContentDescription("Running agents").fetchSemanticsNodes().size)
    }

    @Test
    fun noAgentsNoStrip() {
        launchWith(emptyList())
        assertEquals(0, stripRows())
        assertEquals(0, rule.onAllNodesWithContentDescription("Running agents").fetchSemanticsNodes().size)
    }

    @Test
    fun manyAgentsCapAtThreeRowsAndMoreOpensTheTree() {
        launchWith((1..5).map { CBoxNode("w$it", null, type = "worker$it", started = t0 - 30 + it, turn = "a1") })
        assertEquals(3, stripRows())
        rule.onNodeWithContentDescription("2 more agents").performClick(); idle()
        text("Agents · 5 running").assertIsDisplayed()
    }

    @Test
    fun tappingARowOpensTheTreeOnThatAgent() {
        launchWith(listOf(
            CBoxNode("c1", null, type = "coder", started = t0 - 10, turn = "a1"),
            CBoxNode("r1", null, type = "researcher", started = t0 - 5, turn = "a1"),
        ))
        stripRow("researcher").performClick(); idle()
        text("Agents · 2 running").assertIsDisplayed()
        assertEquals(1, rule.onAllNodesWithContentDescription("researcher, running, ", substring = true, useUnmergedTree = true)
            .fetchSemanticsNodes().count { n ->
                n.config[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription].joinToString().endsWith(", selected")
            })
    }

    @Test
    fun agentTreeKeySitsOnTheTopRowWithTheRunningCount() {
        launchWith(listOf(CBoxNode("c1", null, type = "coder", started = t0 - 10, turn = "a1")))
        val key = rule.onNodeWithContentDescription("Agent tree · 1 agent").getBoundsInRoot()
        val chip = tab("one").getBoundsInRoot()
        assertTrue("key on the tab row", key.top < chip.bottom && key.bottom > chip.top)
        clickDesc("Agent tree · 1 agent")
        text("Agents · 1 running").assertIsDisplayed()
    }
}
