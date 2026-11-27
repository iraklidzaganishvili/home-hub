package com.ikohub.claude.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import com.ikohub.claude.CANT_REACH_PC_TAB
import com.ikohub.claude.CBoxAttach
import com.ikohub.claude.CBoxSession
import com.ikohub.claude.CBoxSource
import com.ikohub.claude.CBoxState
import com.ikohub.claude.NO_COMPUTER_SESSIONS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.9.0 (feedback): one button with the current chat's name + state dot → full screen Phone sessions / Computer sessions + New chat. */
class ClaudeBoxSessionsUiTest : CBoxUiTestBase() {

    private fun pc(id: String, title: String, state: CBoxState = CBoxState.Idle, attach: CBoxAttach = CBoxAttach.Ok): CBoxSession =
        session(id, title, state, created = 2.0).copy(source = CBoxSource.Computer, attach = attach)

    private fun descCount(d: String) = rule.onAllNodesWithContentDescription(d).fetchSemanticsNodes().size

    @Test
    fun theButtonNamesTheOpenChatAndOpensTheSplitScreen() {
        add(session("s1", "one", CBoxState.Working), assistant("a1", 1, "phone chat"))
        add(pc("pc-a", "pc chat", CBoxState.Waiting), assistant("b1", 1, "computer chat"))
        launch()
        tab("one").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "working"))
        assertEquals("no chip strip any more: the other chat isn't on the top row", 0, count("pc chat"))
        openSessions()
        text("Phone sessions").assertIsDisplayed()
        text("Computer sessions").assertIsDisplayed()
        sessionRow("one").assertIsDisplayed()
        // dot · name · folder · age · needs you
        sessionRow("pc chat").assert(hasText("pc-a")).assert(hasText("needs you"))
        assertEquals("needs you", sessionRow("pc chat").fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))
        assertEquals(true, sessionRow("one").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Selected))
        // Phone above Computer.
        val phoneTop = rule.onNodeWithText("Phone sessions").fetchSemanticsNode().boundsInRoot.top
        val pcTop = rule.onNodeWithText("Computer sessions").fetchSemanticsNode().boundsInRoot.top
        assertTrue(phoneTop < pcTop)
        sessionRow("pc chat").performScrollTo().performClick(); idle()
        tab("pc chat").assertIsDisplayed()
        text("computer chat").assertIsDisplayed()
        assertTrue("selecting loads its snapshot", fake.calls.any { it.startsWith("session pc-a") })
    }

    @Test
    fun noComputerChatsSaysSo() {
        add(session("s1", "one"), assistant("a1", 1, "hi"))
        launch()
        openSessions()
        text(NO_COMPUTER_SESSIONS).assertIsDisplayed()
        clickDesc("Close")
        assertEquals("Close leaves the sessions screen", 0, count("Computer sessions"))
        text("hi").assertIsDisplayed()
    }

    @Test
    fun newChatOpensTheExistingSheet() {
        add(session("s1", "one"), assistant("a1", 1, "hi"))
        launch()
        newTab()
        assertEquals("the sessions screen made way for the sheet", 0, count("Phone sessions"))
        rule.onNodeWithText("Start Claude").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun longPressOnAPhoneRowRenamesOrEnds() {
        add(session("s1", "one"), assistant("a1", 1, "hi"))
        add(session("s2", "two", created = 2.0), assistant("b1", 1, "second"))
        launch()
        longPressTab("two")
        listOf("Rename", "End session").forEach { text(it).assertIsDisplayed() }
        click("Rename")
        text("Rename tab").assertIsDisplayed()
        assertEquals("the screen closed for the dialog", 0, count("Phone sessions"))
        click("Cancel")
        longPressTab("two")
        click("End session")
        text("End this session?").assertIsDisplayed()
    }

    @Test
    fun computerRowsHaveNoLongPressMenu() {
        add(session("s1", "one"), assistant("a1", 1, "hi"))
        add(pc("pc-a", "pc chat"), assistant("b1", 1, "computer chat"))
        launch()
        longPressTab("pc chat")
        assertEquals(0, count("Rename"))
        assertEquals(0, count("End session"))
    }

    @Test
    fun aComputerSessionHasNoEndRenameOrRawScreenButHasShowOnPc() {
        fake.viewer = true
        add(session("s1", "one"), assistant("a1", 1, "hi"))
        add(pc("pc-a", "pc chat"), assistant("b1", 1, "computer chat"))
        launch()
        rule.onNodeWithContentDescription("Show on PC").assertIsDisplayed() // the phone chat has it
        selectTab("pc chat")
        text("computer chat").assertIsDisplayed()
        // 1.9.4: a PC chat is a tab in the PC's mux too, so Show on PC brings it up.
        rule.onNodeWithContentDescription("Show on PC").assertIsDisplayed()
        clickDesc("More")
        text("History").assertIsDisplayed()
        listOf("Rename", "End session", "Raw screen").forEach { assertEquals(it, 0, count(it)) }
        // Sending and Interrupt stay: the composer is there while the PC tab is reachable.
        composer().assertExists()
    }

    @Test
    fun aReadOnlyComputerSessionTurnsTheComposerOff() {
        add(pc("pc-a", "pc chat", attach = CBoxAttach.ReadOnly), assistant("b1", 1, "computer chat"))
        launch()
        text("computer chat").assertIsDisplayed()
        assertTrue(count(CANT_REACH_PC_TAB) >= 1)
        assertEquals("no text field", 0, rule.onAllNodes(androidx.compose.ui.test.hasSetTextAction()).fetchSemanticsNodes().size)
        openSessions()
        sessionRow("pc chat").assert(hasText("read-only"))
    }

    /** Review P2: rows are keyed by id, so an open long-press menu stays on its chat when the list re-sorts live. */
    @Test
    fun anOpenRowMenuFollowsItsChatWhenTheListReSorts() {
        add(session("s1", "one"), assistant("a1", 1, "hi"))
        add(session("s2", "two", created = 2.0), assistant("b1", 1, "second"))
        launch()
        longPressTab("one") // "two" is newer, so "one" is the second row
        text("Rename").assertIsDisplayed()
        // "one" starts waiting and jumps to the top while its menu is open.
        h.push(com.ikohub.claude.CBoxEvent.Session(session("s1", "one", CBoxState.Waiting).copy(lastActive = 9.0)), "e-1")
        idle()
        click("Rename")
        assertEquals("the menu still belongs to \"one\"", "one",
            rule.onNodeWithContentDescription("Title").fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text)
    }

    /**
     * 1.9.1 (the user: "top buttons X doesnt work most of the time"): a real finger wobbles a pixel or two between down and
     * up. performClick sends no move, so the old tests passed; a tap with a move under the touch slop must still close.
     */
    @Test
    fun aWobblyTapOnTheCloseXStillLeavesTheSessionsScreen() {
        add(session("s1", "one"), assistant("a1", 1, "hi"))
        launch()
        openSessions()
        rule.onNodeWithContentDescription("Close").performTouchInput { down(center); moveBy(Offset(1.5f, 1f)); up() }
        idle()
        assertEquals("one wobbly tap on X leaves the sessions screen", 0, count("Computer sessions"))
        text("hi").assertIsDisplayed()
    }

    @Test
    fun aWobblyTapOnARowOpensThatChat() {
        add(session("s1", "one"), assistant("a1", 1, "phone chat"))
        add(session("s2", "two", created = 2.0), assistant("b1", 1, "second chat"))
        launch()
        openSessions()
        sessionRow("one").performScrollTo().performTouchInput { down(center); moveBy(Offset(-1f, 1.5f)); up() }
        idle()
        assertEquals(0, count("Computer sessions"))
        text("phone chat").assertIsDisplayed()
    }

    @Test
    fun theCloseXIsAtLeast48dpToTouch() {
        add(session("s1", "one"), assistant("a1", 1, "hi"))
        launch()
        openSessions()
        rule.onNodeWithContentDescription("Close").assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
    }

    /** The screen still covers the chat: a tap where the chat's ⋮ sits (under the screen) opens nothing. */
    @Test
    fun theSessionsScreenStillKeepsTouchesOffTheChatBelow() {
        add(session("s1", "one"), assistant("a1", 1, "hi"))
        launch()
        val more = rule.onNodeWithContentDescription("More").fetchSemanticsNode().boundsInRoot.center
        openSessions()
        rule.onRoot().performTouchInput { down(more); up() }
        idle()
        assertEquals("the chat's ⋮ menu stayed shut", 0, count("History"))
        text("Phone sessions").assertIsDisplayed()
    }
}
