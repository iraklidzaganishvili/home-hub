package com.ikohub.claude.ui

import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertIsDisplayed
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

/** The sub-agent tree: placement under its turn, nesting, and every running clock ticking from its own start. */
class ClaudeBoxTreeUiTest : CBoxUiTestBase() {
    private val t0 = wallNow()

    private fun tree() = listOf(
        CBoxNode("coder", null, type = "coder", label = "grades fix", model = "opus", effort = "medium", started = t0 - 62, turn = "a1"),
        CBoxNode("explore", "coder", type = "Explore", started = t0 - 10, turn = "a1"),
        CBoxNode("cx", "explore", ai = CBoxNode.AI.Codex, type = "codex", model = "gpt-6.2-sol", started = t0 - 5),
        CBoxNode("agy", "coder", ai = CBoxNode.AI.Agy, type = "agy", label = "sweep", started = t0 - 3),
        CBoxNode("plan", null, type = "planner", state = CBoxNode.State.Done, started = t0 - 300, ended = t0 - 240, turn = "a1", badge = "DONE"),
    )

    /** A row's spoken form (reference app): "claude coder, grades fix, running, 1m02s". */
    private fun row(type: String) = rule.onNodeWithContentDescription("$type, ", substring = true, useUnmergedTree = true)

    /** Elapsed seconds parsed from a row's description ("…, 1m02s, …"). */
    private fun clock(type: String): Long {
        val desc = row(type).fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription].joinToString()
        val m = Regex("""(?:(\d+)h(\d\d)m|(\d+)m(\d\d)s|(\d+)s)(?=,|$)""").find(desc) ?: error("no clock in '$desc'")
        val g = m.groupValues
        return when {
            g[1].isNotEmpty() -> g[1].toLong() * 3600 + g[2].toLong() * 60
            g[3].isNotEmpty() -> g[3].toLong() * 60 + g[4].toLong()
            else -> g[5].toLong()
        }
    }

    private fun launchWithTree() {
        add(session("s1", "one", CBoxState.Working), user("u1", 1, "fix the grades"), assistant("a1", 2, "On it — launching agents."))
        fake.trees["s1"] = tree()
        launch()
    }

    @Test
    fun treeSitsUnderTheTurnThatLaunchedItWithCodexAndAgyNested() {
        launchWithTree()
        val turn = text("On it — launching agents.").fetchSemanticsNode().boundsInRoot
        val top = row("coder").fetchSemanticsNode().boundsInRoot
        assertTrue("tree is inline under its turn (turn bottom ${turn.bottom} <= tree top ${top.top})", turn.bottom <= top.top + 1)
        tab("one").assert(hasText("4")) // the chip's running count (1.8.1: the status line folded into ⋮)
        // Layout: coder → (Explore → codex), agy; Codex nests under the agent that launched it.
        assertEquals("", row("coder").textValue().substringBefore("●"))
        assertEquals("├ ", row("Explore").textValue().substringBefore("●"))
        assertEquals("│ └ ", row("codex").textValue().substringBefore("●"))
        assertEquals("└ ", row("agy").textValue().substringBefore("●"))
        assertTrue(row("coder").textValue().contains("grades fix · opus/m · "))
        // Finished: folded to one dim Claude Code-style line (1.8.2).
        assertEquals("✓ planner  Done · 1m00s", row("planner").textValue())
    }

    @Test
    fun everyRunningClockTicksFromItsOwnStartParentsIncluded() {
        launchWithTree()
        val before = listOf("coder", "Explore", "codex", "agy").associateWith(::clock)
        val planBefore = clock("planner")
        assertTrue("$before", before.getValue("coder") in 62..64 && before.getValue("Explore") in 10..12)
        Thread.sleep(3_100) // the screen reads the wall clock; then let its 1 s tick loop run
        rule.mainClock.advanceTimeBy(3_000)
        idle()
        val after = listOf("coder", "Explore", "codex", "agy").associateWith(::clock)
        for ((type, b) in before) assertTrue("$type advanced: $b → ${after[type]}", after.getValue(type) - b in 2..5)
        // Each from its own start: offsets between nodes don't change, and the parent isn't stuck.
        val gapBefore = before.getValue("coder") - before.getValue("Explore")
        val gapAfter = after.getValue("coder") - after.getValue("Explore")
        assertTrue("parent and child keep their own starts ($gapBefore vs $gapAfter)", kotlin.math.abs(gapBefore - gapAfter) <= 1)
        assertEquals("a finished node keeps ended − started", planBefore, clock("planner"))
    }

    @Test
    fun treeEventReplacesTheTreeAndTheStatusLineCountsRunningAgents() {
        launchWithTree()
        tab("one").assert(hasText("4"))
        val done = tree().map { if (it.id == "cx") it.copy(state = CBoxNode.State.Done, ended = t0 - 1, badge = "DONE") else it }
        h.push(CBoxEvent.Tree("s1", done, wallNow()), "e-1")
        idle()
        tab("one").assert(hasText("3"))
        rule.onNodeWithContentDescription("Agent tree · 3 agents").assertIsDisplayed()
        assertTrue(row("codex").textValue().startsWith("│ └ ✓ codex  Done · "))
    }

    @Test
    fun manyChildrenCollapseIntoMoreAndTheSheetShowsAll() {
        add(session("s1", "one", CBoxState.Working), user("u1", 1, "go wide"), assistant("a1", 2, "Spawning."))
        fake.trees["s1"] = listOf(CBoxNode("root", null, type = "manager", started = t0 - 30, turn = "a1")) +
            (1..6).map { CBoxNode("w$it", "root", type = "worker$it", started = t0 - 20 + it) }
        launch()
        text("+2 more", substring = true).assertIsDisplayed()
        assertEquals(0, rule.onAllNodesWithContentDescription("worker6, ", substring = true, useUnmergedTree = true).fetchSemanticsNodes().size)
        click("+2 more", substring = true)
        text("Agents · 7 running").assertIsDisplayed()
        row("worker6").assertExists()
    }

    @Test
    fun rowsReadAsTheReferenceAppsSpokenLineAndAFinishedNodeDims() {
        launchWithTree()
        row("coder").assertExists()
        assertTrue(rule.onAllNodesWithContentDescription("claude coder, grades fix, running, 1m0", substring = true,
            useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue("finished: folded ✓ line", row("planner").textValue().startsWith("✓"))
        assertTrue("reference app rows have no fold toggles", rule.onAllNodesWithContentDescription("Collapse", substring = true,
            useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun anUnknownAgentStateShowsAQuestionMarkNotDone() {
        add(session("s1", "one", CBoxState.Working), assistant("a1", 1, "go"))
        fake.trees["s1"] = com.ikohub.claude.CBoxJson.snapshot(
            """{"session":{"id":"s1"},"tree":[{"id":"n1","type":"coder","state":"queued","started":${t0 - 30},"turn":"a1"}]}""").tree
        launch()
        val r = row("coder").textValue()
        assertTrue("neutral glyph expected: '$r'", r.startsWith("?") && "DONE" !in r && "—" in r)
    }

    @Test
    fun untitledTabsAreToldApartAndNamedByTheirFirstPrompt() {
        add(com.ikohub.claude.CBoxSession("s1", created = 1.0, lastActive = 1.0), user("u1", 1, "fix the grades table now"))
        add(com.ikohub.claude.CBoxSession("s2", created = 2.0, lastActive = 2.0))
        add(com.ikohub.claude.CBoxSession("s3", created = 3.0, lastActive = 3.0))
        launch()
        openSessions() // 1.9.0: the names show as the sessions screen's rows (same names as the top row's button)
        sessionRow("Claude 2").assertExists()
        sessionRow("Claude").assertExists()
        sessionRow("fix the grades table").assertExists()
    }

    @Test
    fun agentTreeKeyOpensTheSheetEvenWithNoAgents() {
        add(session("s1", "one"), assistant("a1", 1, "idle"))
        launch()
        clickDesc("Agent tree")
        text("No agents in this chat yet").assertIsDisplayed() // reference app CBoxTreeSheet empty state
        text("Sub-agents and Codex jobs show up here while they run.").assertIsDisplayed()
    }
}
