package com.ikohub.claude.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import com.ikohub.claude.CBoxEvent
import com.ikohub.claude.CBoxState
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Session button + sessions screen (1.9.0, was the tab strip), empty / offline / blocked states, ⋮ and long-press menus, End session, "Show on PC". */
class ClaudeBoxTabsUiTest : CBoxUiTestBase() {

    private fun longPress(t: String) = longPressTab(t)
    private fun desc(d: String) = rule.onNodeWithContentDescription(d, useUnmergedTree = true)

    @Test
    fun emptyPcShowsConnectingThenNoSessionsWithNew() {
        rule.setContent { h.Content() }
        desc("Connecting to the PC").assertIsDisplayed()
        h.connect()
        idle()
        text("No chats open").assertIsDisplayed()
        text("Start Claude in a folder on pc.").assertIsDisplayed()
        click("New chat") // the empty screen's button (reference app "New chat")
        rule.onNodeWithText("Start Claude").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun unreachablePcShowsWhyAndRetry() {
        fake.failNext["events"] = IOException("failed to connect to /100.64.0.20:8791")
        rule.setContent { h.Content() }
        idle()
        text("Can't reach the PC").assertIsDisplayed()
        // R1 1.5: what to check in words; the socket error behind Details.
        text("pc isn't answering", substring = true).assertIsDisplayed()
        click("Details")
        text("failed to connect", substring = true).assertIsDisplayed()
        click("Retry")
        h.connect()
        idle()
        text("No chats open").assertIsDisplayed()
    }

    @Test
    fun fiveParallelTabsSwitchAndKeepTheirOwnConversation() {
        for (i in 1..5) add(session("s$i", title = "tab$i", created = i.toDouble()), assistant("a$i", 1, "hello from $i"))
        launch()
        tab("tab1").assertIsDisplayed() // the top row's button names the open chat
        openSessions()
        for (i in 1..5) sessionRow("tab$i").performScrollTo().assertIsDisplayed()
        sessionRow("tab4").performScrollTo().performClick()
        idle()
        assertTrue("tapping a row closes the sessions screen", !listShown())
        tab("tab4").assertIsDisplayed()
        text("hello from 4").assertIsDisplayed()
        assertEquals(0, count("hello from 1"))
        assertTrue("selecting a tab loads its snapshot", fake.calls.any { it.startsWith("session s4") })
        selectTab("tab2")
        text("hello from 2").assertIsDisplayed()
        assertEquals(0, count("hello from 4"))
    }

    @Test
    fun endSessionFromTheTabMenuRemovesTheTabAndShowsItsNeighbour() {
        add(session("s1", "one"), assistant("a1", 1, "first chat"))
        add(session("s2", "two", created = 2.0), assistant("b1", 1, "second chat"))
        add(session("s3", "three", created = 3.0), assistant("c1", 1, "third chat"))
        launch()
        selectTab("two")
        text("second chat").assertIsDisplayed()
        longPress("two")
        click("End chat")
        // 12-03: no "End this chat?": the row goes at once behind "Chat ended · Undo"; the PC hears nothing yet.
        text(com.ikohub.claude.CHAT_ENDED).assertIsDisplayed()
        assertEquals(0, count("two"))
        assertTrue(fake.calls.none { it.startsWith("patch") || it.startsWith("end") })
        sendWaitingEnd()
        assertTrue("patch s2 title=null archived=true" in fake.calls)
        closeSessions()
        assertEquals(0, count("two"))
        text("first chat").assertIsDisplayed() // the tab on its left, not wherever the strip starts
    }

    /** 12-03: Undo inside the window brings the chat back, open as it was, and the PC never hears of it. */
    @Test
    fun undoBringsTheEndedChatBackAndSendsNothing() {
        add(session("s1", "one"), assistant("a1", 1, "first chat"))
        add(session("s2", "two", created = 2.0), assistant("b1", 1, "second chat"))
        launch()
        selectTab("two")
        sessionMenu("End chat")
        text("first chat").assertIsDisplayed()
        click("Undo")
        text("second chat").assertIsDisplayed()
        sendWaitingEnd()
        assertTrue(fake.calls.none { it.startsWith("patch") || it.startsWith("end") })
        assertEquals(0, count(com.ikohub.claude.CHAT_ENDED))
    }

    /** ⋮ End chat (12-03: no confirm), the undo window cut short, then a few frames for the end (well under 2 s). */
    private fun confirmEnd() {
        rule.runOnIdle { h.model.undo.flush() }
        repeat(5) { rule.mainClock.advanceTimeBy(50); idle() }
    }

    /** reference app CBoxRootView.endSession: the End route, the tab goes, then the "Session ended" toast; a tap dismisses it. */
    @Test
    fun endSessionCallsTheEndRouteAndShowsSessionEnded() {
        fake.pcEnds = true
        add(session("s1", "one"), assistant("a1", 1, "first chat"))
        add(session("s2", "two", created = 2.0), assistant("b1", 1, "second chat"))
        launch()
        selectTab("two")
        sessionMenu("End chat")
        rule.mainClock.autoAdvance = false // the toast's 2 s must not run out by itself
        confirmEnd()
        assertTrue("end s2" in fake.calls)
        assertEquals("the PC archived it: no extra archive", 0, fake.calls.count { it.startsWith("patch") })
        text("Session ended").assertIsDisplayed()
        assertEquals(0, count("two"))
        rule.onNodeWithText("Session ended").performClick(); rule.mainClock.advanceTimeBy(500); idle()
        assertEquals(0, count("Session ended"))
    }

    @Test
    fun theSessionEndedToastGoesAfterTwoSeconds() {
        add(session("s1", "one"), assistant("a1", 1, "hi"))
        launch()
        sessionMenu("End chat")
        rule.mainClock.autoAdvance = false
        confirmEnd()
        text("Session ended").assertIsDisplayed()
        rule.mainClock.advanceTimeBy(1_500); idle()
        text("Session ended").assertIsDisplayed()
        rule.mainClock.advanceTimeBy(2_500); rule.waitForIdle()
        assertEquals(0, count("Session ended"))
    }

    @Test
    fun aRefusedEndShowsTheErrorLineAndNoToast() {
        fake.pcEnds = true
        add(session("s1", "one"), assistant("a1", 1, "still here"))
        fake.failNext["end"] = httpError(500, "close_failed")
        launch()
        sessionMenu("End chat")
        sendWaitingEnd()
        text("Couldn't stop Claude on the PC. Try again.").assertIsDisplayed()
        text("still here").assertIsDisplayed()
        assertEquals(0, count("Session ended"))
    }

    @Test
    fun endChatOnTheOpenTabUndoesThenEndsAWorkingClaude() {
        add(session("s1", "one", CBoxState.Working), assistant("a1", 1, "busy"))
        launch()
        sessionMenu("End chat")
        // 12-03: the confirm sheet's "Claude is working right now" lives on in the undo bar.
        text("Ended while working").assertIsDisplayed()
        click("Undo")
        assertEquals("undo ends nothing", 0, fake.calls.count { it.startsWith("patch") })
        text("busy").assertIsDisplayed()
        sessionMenu("End chat")
        sendWaitingEnd()
        assertTrue("patch s1 title=null archived=true" in fake.calls)
        text("No chats open").assertIsDisplayed()
        clickDesc("More")
        click("History")
        text("one").assertIsDisplayed() // ended sessions can be reopened
        text("archived", substring = true).assertIsDisplayed()
    }

    @Test
    fun aRefusedEndBringsTheTabBackWithTheError() {
        add(session("s1", "one"), assistant("a1", 1, "still here"))
        fake.failNext["patch"] = httpError(409, "busy")
        launch()
        sessionMenu("End chat")
        sendWaitingEnd()
        text("still here").assertIsDisplayed()
        rule.onNodeWithText("one").assertIsDisplayed()
    }

    @Test
    fun closeErrorFromTheStreamOffersRetryClose() {
        add(session("s1", "one", CBoxState.Working), assistant("a1", 1, "busy"))
        launch()
        h.push(CBoxEvent.Session(fake.change("s1") { it.copy(state = CBoxState.Closing, closeError = "taskkill: access denied") }), "e-1")
        idle()
        // R1 1.5: one message + Try again; the PC's reason behind Details; no second line above the composer.
        text("Couldn't end Claude on the PC.").assertIsDisplayed()
        assertEquals(0, count("Claude didn't stop. Retry close"))
        click("Details")
        text("taskkill: access denied").assertIsDisplayed()
        sendKey().assertIsNotEnabled()
        click("Try again")
        assertTrue("close s1" in fake.calls)
        text("Stopping Claude on the PC…").assertIsDisplayed()
        sendKey().assertIsNotEnabled()
        text("Closing on the PC…").assertIsDisplayed() // composer reason (reference app: "Closing on the reference app…")
        assertEquals("the 202 clears the old error", 0, count("taskkill: access denied"))
    }

    @Test
    fun closeFailedReplyShowsTheErrorAndRetryClose() {
        add(session("s1", "one", CBoxState.Working), assistant("a1", 1, "busy"))
        launch()
        h.push(CBoxEvent.Session(fake.change("s1") { it.copy(state = CBoxState.Closing, closeError = "taskkill: access denied") }), "e-1")
        idle()
        fake.failNext["close"] = httpError(500, "close_failed")
        click("Try again")
        text("Try again").assertIsDisplayed()
        text("Couldn't end Claude on the PC.").assertExists()
        click("Try again")
        assertEquals(2, fake.calls.count { it == "close s1" })
        text("Stopping Claude on the PC…").assertIsDisplayed()
    }

    @Test
    fun registryBlockedBeforeTheFirstListShowsAnErrorWithRetryNeverNoSessions() {
        fake.listError = httpError(503, "registry_blocked")
        launch()
        text("Can't read the session list").assertIsDisplayed()
        assertEquals(0, count("No chats open"))
        fake.listError = null
        add(session("s1", "one"), assistant("a1", 1, "back again"))
        click("Retry")
        text("back again").assertIsDisplayed()
    }

    @Test
    fun registryBlockedAfterLoadKeepsTabsAndOffersRetry() {
        add(session("s1", "one"), assistant("a1", 1, "cached chat"))
        launch()
        fake.listError = httpError(503, "registry_blocked")
        h.push(CBoxEvent.Reset, "r-1") // forces a resync, which now 503s
        idle()
        text("The PC can't read its Claude session list right now.").assertIsDisplayed()
        rule.onNodeWithText("one").assertIsDisplayed()
        fake.listError = null
        click("retry")
        assertEquals(0, count("The PC can't read its Claude session list right now."))
        text("cached chat").assertIsDisplayed()
    }

    @Test
    fun newSheetHasNoConsoleEntry() {
        // Consoles live only in Machines → Terminal (reference app 0.10.2): the sheet goes straight to the Claude form.
        launch()
        newTab()
        text("Start Claude").assertExists()
        assertEquals(0, count("Console"))
        assertEquals(0, count(">_ ", substring = true))
        assertTrue(fake.calls.none { it.startsWith("open ") })
    }

    @Test
    fun showOnPcOnlyWhileTheViewerIsAvailable() {
        add(session("s1", "one", CBoxState.Idle), assistant("a1", 1, "hi"))
        fake.viewer = false
        launch()
        assertEquals(0, rule.onAllNodesWithContentDescription("Show on PC").fetchSemanticsNodes().size)
        longPress("one")
        text("Rename").assertIsDisplayed()
        assertEquals(0, count("Show on PC"))
        click("Rename") // leaves the menu through the rename dialog
        text("Rename tab").assertIsDisplayed()
        click("Cancel")
        fake.viewer = true
        h.push(CBoxEvent.Reset, "r-1")
        idle()
        rule.onNodeWithContentDescription("Show on PC").assertIsEnabled().performClick()
        idle()
        assertTrue("show s1" in fake.calls)
        fake.failNext["show"] = httpError(503, "viewer_unavailable")
        clickDesc("Show on PC")
        assertEquals("a refused show hides the key", 0, rule.onAllNodesWithContentDescription("Show on PC").fetchSemanticsNodes().size)
        text("Open on PC isn't available right now.").assertIsDisplayed()
    }

    @Test
    fun plusStaysOnAtTheLiveLimitAndTheSheetSaysWhy() {
        // reference app `canAdd: true`: + always opens the sheet; the sheet explains the limit and disables Start.
        for (i in 1..6) add(session("s$i", "t$i", CBoxState.Idle, i.toDouble()))
        launch()
        openSessions()
        rule.onNodeWithText("New chat").assertIsEnabled().performClick()
        idle()
        rule.onNodeWithText("6 Claude tabs are already running. Close one first.").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Start Claude").performScrollTo().assertIsNotEnabled()
    }

    /** 1.6.4 (reference app 0.10.2): consoles left the Claude box. A PC that still has consoles adds no tab; no Console entry. */
    @Test
    fun consolesAreNotInTheClaudeBox() {
        add(session("s1", "one"), assistant("a1", 1, "hi"))
        launch()
        assertEquals(0, count("pi", substring = true))
        assertEquals(0, count(">_", substring = true))
        assertTrue("no console list asked", fake.calls.none { it == "consoles" })
        longPress("one")
        assertEquals(0, count("Close console"))
    }

    /** 1.8.2 layout: one row = tabs + Agent tree + ⋮ (R1: Stop moved to the strip); ⋮ has the status words and History (no Settings here). */
    @Test
    fun oneTopRowWithTheStatusAndHistoryInTheMenu() {
        add(session("s1", "one", CBoxState.Working), assistant("a1", 1, "busy"))
        launch()
        val tab = rule.onNodeWithText("one").getBoundsInRoot()
        val menu = rule.onNodeWithContentDescription("More").getBoundsInRoot()
        assertTrue("⋮ on the tab row", menu.top < tab.bottom && menu.bottom > tab.top)
        desc("Stop").assertIsDisplayed()
        assertEquals("no header title any more", 0, count("History"))
        clickDesc("More")
        text("working").assertIsDisplayed()
        text("Agents").assertIsDisplayed() // 12-06: the Agents sheet is in ⋮ (and on the strip), not a top-row key
        text("History").assertIsDisplayed()
        assertEquals("reference app-only header items stay out", 0, count("Settings", substring = true))
    }

    @Test
    fun sessionMenuIsRawScreenRenameEndSession() {
        add(session("s1", "one"), assistant("a1", 1, "hi"))
        launch()
        clickDesc("More")
        listOf("Raw screen", "Rename", "End chat").forEach { text(it).assertIsDisplayed() }
        click("Raw screen")
        text("TERMINAL session:s1").assertIsDisplayed()
        desc("Back to chat").assertIsDisplayed()
        clickDesc("More")
        text("Back to chat").assertIsDisplayed()
        assertEquals("the menu offers Back to chat, not Raw screen", 0, count("Raw screen"))
        click("Back to chat")
        text("hi").assertIsDisplayed()
    }

    @Test
    fun interruptInTheControlsSendsOneEscape() {
        add(session("s1", "one", CBoxState.Working), assistant("a1", 1, "busy"))
        launch()
        clickDesc("Stop")
        assertEquals(1, fake.calls.count { it.startsWith("interrupt") })
    }

    @Test
    fun theLongPressMenuFollowsTheReferenceAppRules() {
        add(session("s1", "one", CBoxState.Stopped), assistant("a1", 1, "hi"))
        launch()
        val resumes = count("Resume") // the chat's stopped bar has one too
        longPress("one")
        listOf("Rename", "End chat").forEach { text(it).assertIsDisplayed() }
        assertEquals("the menu adds Resume", resumes + 1, count("Resume"))
        assertEquals("no raw screen for a stopped chat", 0, count("Raw screen"))
        assertEquals("no close for a stopped chat", 0, count("Close"))
    }
}
