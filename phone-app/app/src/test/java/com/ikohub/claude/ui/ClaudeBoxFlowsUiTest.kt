package com.ikohub.claude.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import com.ikohub.claude.CBoxEvent
import com.ikohub.claude.CBoxNode
import com.ikohub.claude.CBoxOption
import com.ikohub.claude.CBoxPrompt
import com.ikohub.claude.CBoxState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Create / rename / history / interrupt, and the conversation's follow-the-bottom rules. */
class ClaudeBoxFlowsUiTest : CBoxUiTestBase() {

    @Test
    fun startClaudeFromTheSheetSelectsTheNewTab() {
        launch()
        newTab()
        // reference app layout: Folder chips, Model and Effort segments (defaults Opus / High), first message, Start Claude.
        listOf("Model", "Effort", "What should Claude do?", "Opus 5.6", "Opus 5.5", "Sonnet", "Haiku", "Low", "Med", "High", "Max")
            .forEach { text(it).assertExists() }
        assertEquals("no console entry", 0, count("Console"))
        click("Sonnet")
        click("Med")
        rule.onAllNodes(hasSetTextAction()).onLast().performTextInput("  hello there  ")
        rule.onNodeWithText("Start Claude").performScrollTo().performClick(); idle()
        assertTrue(fake.calls.toString(), "create C:\\Users\\User\\code sonnet medium hello there" in fake.calls)
        assertEquals("sheet closed", 0, count("Start Claude"))
        text("Starting Claude…").assertExists() // R1 1.2: the status strip
        text("hello there").assertIsDisplayed() // local echo of the first message
    }

    @Test
    fun aFailedStartKeepsTheSheetAndShowsWhy() {
        launch()
        fake.failNext["create"] = httpError(409, "too_many")
        newTab()
        rule.onNodeWithText("Start Claude").performScrollTo().performClick(); idle()
        rule.onNodeWithText("Start Claude").assertExists() // the sheet stays open
        assertTrue(count("Too many live Claude sessions. Close one first.") >= 1)
    }

    @Test
    fun renameFromTheTabMenu() {
        add(session("s1", "one"), assistant("a1", 1, "hi"))
        launch()
        longPressTab("one")
        click("Rename")
        text("Rename tab").assertIsDisplayed()
        val field = rule.onAllNodes(hasSetTextAction()).onLast()
        field.performTextClearance()
        field.performTextInput("  grades  ")
        click("Rename")
        assertTrue(fake.calls.toString(), "patch s1 title=grades archived=null" in fake.calls)
        rule.onNodeWithText("grades").assertIsDisplayed()
    }

    @Test
    fun historyRestoresAnArchivedSession() {
        add(session("s1", "one"), assistant("a1", 1, "hi"))
        add(session("old", "old chat", CBoxState.Archived, 0.5), assistant("o1", 1, "from before"))
        launch()
        assertEquals(0, count("old chat"))
        clickDesc("More")
        click("History")
        assertTrue("sessions archived=true" in fake.calls)
        text("old chat").assertIsDisplayed()
        text("archived", substring = true).assertIsDisplayed()
        click("old chat")
        assertTrue("patch old title=null archived=false" in fake.calls)
        rule.onNodeWithText("old chat").assertIsDisplayed()
        text("from before").assertIsDisplayed()
    }

    @Test
    fun escStopsAWorkingClaude() {
        add(session("s1", "one", CBoxState.Working), user("u1", 1, "go"))
        launch()
        assertTabState("one", "working") // 1.8.1: on the chip (the status line folded into the top row's ⋮)
        // R1 1.2: Stop sits in the status strip above the composer (no Stop inside the composer itself).
        assertEquals(0, rule.onAllNodes(androidx.compose.ui.test.hasContentDescription("Stop Claude's reply")).fetchSemanticsNodes().size)
        clickDesc("Stop")
        assertTrue("interrupt s1" in fake.calls)
    }

    @Test
    fun newMessagesFollowTheBottom() {
        add(session("s1", "one"), *Array(40) { i -> assistant("m$i", i, "msg-$i") })
        launch()
        text("msg-39").assertIsDisplayed()
        h.push(CBoxEvent.Message("s1", assistant("m40", 40, "fresh reply")), "e-1")
        idle()
        text("fresh reply").assertIsDisplayed()
    }

    @Test
    fun newMessagesDoNotYankAReaderWhoScrolledUp() {
        add(session("s1", "one"), *Array(40) { i -> assistant("m$i", i, "msg-$i") })
        launch()
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(2); idle()
        text("msg-2").assertIsDisplayed()
        h.push(CBoxEvent.Message("s1", assistant("m40", 40, "fresh reply")), "e-1")
        idle()
        text("msg-2").assertIsDisplayed()
        assertEquals(0, count("fresh reply"))
    }

    @Test
    fun aPromptArrivingAtTheBottomScrollsIntoView() {
        add(session("s1", "one", CBoxState.Working), *Array(40) { i -> assistant("m$i", i, "msg-$i") })
        launch()
        val p = CBoxPrompt(CBoxPrompt.Kind.Permission, "Allow web fetch?", options = listOf(CBoxOption("1", "Yes", id = "y")), revision = 9)
        h.push(CBoxEvent.Status("s1", CBoxState.Waiting, null, p), "e-1")
        idle()
        // Status line (first) and the card at the bottom of the conversation (last), both on screen.
        rule.onAllNodesWithText("Allow web fetch?", useUnmergedTree = true).onLast().assertIsDisplayed()
        assertTrue(count("Allow web fetch?") >= 1)
    }

    @Test
    fun aFinishedTurnFoldsToOneLineAtOnceAndATapUnfoldsIt() {
        val t0 = wallNow()
        add(session("s1", "one", CBoxState.Idle), user("u1", 1, "go"), assistant("a1", 2, "done"))
        fake.trees["s1"] = listOf(CBoxNode("n1", null, type = "coder", started = t0 - 30, turn = "a1"))
        launch()
        h.push(CBoxEvent.Tree("s1", listOf(CBoxNode("n1", null, type = "coder", state = CBoxNode.State.Done, started = t0 - 30,
            ended = wallNow(), turn = "a1", badge = "DONE")), wallNow()), "e-1")
        idle()
        // No 5 s linger: the whole block is one line right away (Claude Code `⎿ Done`).
        val block = rule.onNodeWithContentDescription("Agents: ✓ 1 agent done · ", substring = true, useUnmergedTree = true)
        assertTrue(block.textValue(), block.textValue().matches(Regex("✓ 1 agent done · \\d+s")))
        assertEquals(0, rule.onAllNodesWithContentDescription("claude coder, ", substring = true, useUnmergedTree = true)
            .fetchSemanticsNodes().size)
        block.performClick(); idle()
        val row = rule.onNodeWithContentDescription("claude coder, ", substring = true, useUnmergedTree = true).textValue()
        assertTrue("folded done line expected: '$row'", row.startsWith("✓ coder  Done · "))
    }
}
