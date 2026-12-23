package com.ikohub.claude.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.ikohub.claude.CBoxEvent
import com.ikohub.claude.CBoxNode
import com.ikohub.claude.CBoxState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** R1 1.2: the status strip pinned above the composer (spinner, turn time, "N agents ›", Stop) and the tree key on the top row. */
class ClaudeBoxStripUiTest : CBoxUiTestBase() {
    private val t0 = wallNow()

    private fun stops() = rule.onAllNodesWithContentDescription("Stop").fetchSemanticsNodes().size

    private fun launchWith(tree: List<CBoxNode>, state: CBoxState = CBoxState.Working) {
        add(session("s1", "one", state), user("u1", 1, "go"), assistant("a1", 2, "Spawning."))
        fake.trees["s1"] = tree
        launch()
    }

    @Test
    fun theStripSitsAboveTheComposerAndCountsRunningAgentsOnly() {
        launchWith(listOf(
            CBoxNode("c1", null, type = "coder", label = "fix desk scaling", started = t0 - 134, turn = "a1"),
            CBoxNode("r1", null, type = "researcher", label = "read docs", started = t0 - 20, turn = "a1"),
            CBoxNode("old", null, type = "planner", state = CBoxNode.State.Done, started = t0 - 300, ended = t0 - 1, turn = "a1"),
        ))
        text("Working").assertIsDisplayed()
        text("2 agents ›", substring = true).assertIsDisplayed()
        val state = text("Working").getBoundsInRoot()
        val field = composer().getBoundsInRoot()
        assertTrue("state line above the message row (${state.bottom} <= ${field.top})", state.bottom <= field.top)
        // The key at the row's end is Stop while there is nothing to send; a draft brings Send beside it.
        assertEquals(0, rule.onAllNodesWithContentDescription("Send").fetchSemanticsNodes().size)
        type("also")
        rule.onNodeWithContentDescription("Send").assertIsDisplayed()
        rule.onNodeWithContentDescription("Stop").assertIsDisplayed()
        // c1 finishes: the count follows the tree event.
        h.push(CBoxEvent.Tree("s1", fake.trees.getValue("s1").map {
            if (it.id == "c1") it.copy(state = CBoxNode.State.Done, ended = wallNow()) else it
        }, wallNow()), "e-1")
        idle()
        text("1 agent ›", substring = true).assertIsDisplayed()
        // The count opens the tree sheet.
        rule.onNodeWithText("1 agent ›", substring = true).performClick(); idle()
        text("Agents · 1 running").assertIsDisplayed()
    }

    @Test
    fun theSpinnerIsParsedAndStopInterrupts() {
        launchWith(emptyList())
        h.push(CBoxEvent.Status("s1", CBoxState.Working, "✻ Running ./gradlew test… (1m 12s · ↓ 3.4k tokens · esc to interrupt)", null), "e-1")
        idle()
        text("Running ./gradlew test").assertIsDisplayed()
        text("1m 12s", substring = true).assertIsDisplayed()
        text("↓ 3.4k").assertIsDisplayed()
        assertEquals("no key hint on a phone", 0, count("esc to interrupt", substring = true))
        clickDesc("Stop")
        assertEquals(1, fake.calls.count { it.startsWith("interrupt") })
    }

    @Test
    fun anIdleChatHasNoStrip() {
        launchWith(emptyList(), CBoxState.Idle)
        assertEquals(0, stops())
        assertEquals(0, count("Working"))
    }

    @Test
    fun theStripOpensTheAgentsSheet() {
        // 12-06: the top row has no Agents key; the strip's "1 agent ›" opens the sheet.
        launchWith(listOf(CBoxNode("c1", null, type = "coder", started = t0 - 10, turn = "a1")))
        assertEquals(0, rule.onAllNodesWithContentDescription("Agent tree", substring = true).fetchSemanticsNodes().size)
        click("1 agent ›", substring = true)
        text("Agents · 1 running").assertIsDisplayed()
    }
}
