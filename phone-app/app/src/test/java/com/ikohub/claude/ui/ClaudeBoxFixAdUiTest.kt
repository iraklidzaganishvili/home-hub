package com.ikohub.claude.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.ikohub.claude.CBoxEvent
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** r164-a review fixes: Settings in ⋯, "Shown on the PC", End keeps raw mode on refusal, New-sheet haptics, notices. */
class ClaudeBoxFixAdUiTest : CBoxUiTestBase() {

    private class Haptics : HapticFeedback {
        val done = mutableListOf<HapticFeedbackType>()
        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) { done += hapticFeedbackType }
    }

    @Test
    fun theMoreMenuHasSettings() {
        var settings = 0
        add(session("s1", "one"))
        rule.setContent { h.Content(onSettings = { settings++ }) }
        h.connect(); idle()
        clickDesc("More")
        text("History").assertIsDisplayed()
        click("Settings")
        assertEquals(1, settings)
        assertEquals("the menu closed", 0, count("Settings"))
    }

    @Test
    fun noSettingsItemWithoutASettingsCallback() {
        add(session("s1", "one"))
        launch()
        clickDesc("More")
        text("History").assertIsDisplayed()
        assertEquals(0, count("Settings"))
    }

    @Test
    fun showOnPcSaysShownOnThePc() {
        fake.viewer = true
        add(session("s1", "one"), assistant("a1", 1, "hi"))
        launch()
        rule.mainClock.autoAdvance = false
        rule.onNodeWithText("one").assertExists()
        clickDesc("Show on PC")
        repeat(5) { rule.mainClock.advanceTimeBy(50); idle() }
        assertTrue("show s1" in fake.calls)
        text("Shown on the PC").assertIsDisplayed()
    }

    @Test
    fun aRefusedEndKeepsTheRawScreen() {
        fake.pcEnds = true
        add(session("s1", "one"), assistant("a1", 1, "hi"))
        launch()
        sessionMenu("Raw screen")
        text("TERMINAL session:s1").assertExists()
        fake.failNext["end"] = httpError(500, "close_failed")
        sessionMenu("End chat")
        sendWaitingEnd()
        text("Couldn't stop Claude on the PC. Try again.").assertIsDisplayed()
        text("TERMINAL session:s1").assertExists()
    }

    @Test
    fun cancellingTheNewSheetWhileStartingGivesNoSuccessHaptic() {
        val haptics = Haptics()
        val gate = CompletableDeferred<Unit>()
        fake.createGate = gate
        rule.setContent { CompositionLocalProvider(LocalHapticFeedback provides haptics) { h.Content() } }
        h.connect(); idle()
        newTab()
        rule.onNodeWithText("Start Claude").performScrollTo().performClick(); idle()
        text("Starting Claude…").assertExists()
        assertEquals("no Cancel in the new sheet (swipe down closes it)", 0, count("Cancel"))
        rule.onAllNodes(hasText("New chat") and isHeading()).onFirst().performTouchInput { swipeDown(endY = bottom * 20) }; idle()
        assertEquals(0, count("Starting Claude…"))
        gate.complete(Unit); idle()
        assertTrue(fake.calls.any { it.startsWith("create") })
        assertEquals(0, haptics.done.count { it == HapticFeedbackType.Confirm })
    }

    @Test
    fun aStartThatSucceedsWithTheSheetOpenGivesTheSuccessHaptic() {
        val haptics = Haptics()
        rule.setContent { CompositionLocalProvider(LocalHapticFeedback provides haptics) { h.Content() } }
        h.connect(); idle()
        newTab()
        rule.onNodeWithText("Start Claude").performScrollTo().performClick(); idle()
        assertEquals(0, count("Start Claude"))
        assertEquals(1, haptics.done.count { it == HapticFeedbackType.Confirm })
    }

    /** P3-3: "Session ended" made just before the user leaves the tab doesn't show when he comes back. */
    @Test
    fun theSessionEndedToastDoesNotComeBackAfterLeavingTheTab() {
        var shown by mutableStateOf(true)
        add(session("s1", "one"), assistant("a1", 1, "hi"))
        add(session("s2", "two", created = 2.0), assistant("b1", 1, "yo"))
        rule.setContent { if (shown) h.Content() }
        h.connect(); idle()
        sessionMenu("End chat")
        rule.mainClock.autoAdvance = false
        rule.runOnIdle { h.model.undo.flush() }
        repeat(5) { rule.mainClock.advanceTimeBy(50); idle() }
        text("Session ended").assertIsDisplayed()
        rule.runOnUiThread { shown = false }
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        repeat(3) { rule.mainClock.advanceTimeByFrame(); idle() }
        assertEquals("gone with the screen", 0, count("Session ended"))
        assertEquals("leaving dropped it", null, h.model.ui.value.notice)
        shown = true
        rule.mainClock.autoAdvance = true
        h.connect(); idle()
        assertEquals(0, count("Session ended"))
    }

    /** 12-03: leaving the tab inside the undo window sends the waiting End then (never lost), and only once. */
    @Test
    fun leavingTheTabSendsTheWaitingEndOnce() {
        var shown by mutableStateOf(true)
        add(session("s1", "one"), assistant("a1", 1, "hi"))
        add(session("s2", "two", created = 2.0), assistant("b1", 1, "yo"))
        rule.setContent { if (shown) h.Content() }
        h.connect(); idle()
        sessionMenu("End chat")
        assertEquals("nothing sent inside the window", 0, fake.calls.count { "archived=true" in it })
        rule.runOnUiThread { shown = false }
        idle()
        assertEquals(1, fake.calls.count { "archived=true" in it })
        rule.runOnIdle { h.model.undo.flush(); h.model.undo.undo() }
        idle()
        assertEquals(1, fake.calls.count { "archived=true" in it })
    }
}
