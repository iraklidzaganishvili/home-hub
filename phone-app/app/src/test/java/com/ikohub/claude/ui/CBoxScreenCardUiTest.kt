package com.ikohub.claude.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.ikohub.claude.CBoxPrompt
import com.ikohub.claude.RAW_SCREEN_LINK
import com.ikohub.claude.SCREEN_REFRESH_MS
import com.ikohub.claude.ScreenCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Review P2s on the screen card: no polling while the app is in the background; an explicit Raw screen link. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class CBoxScreenCardUiTest {
    @get:Rule(order = 0) val register = RegisterComponentActivity()
    @get:Rule(order = 1) val rule = createComposeRule()

    private val prompt = CBoxPrompt(CBoxPrompt.Kind.Unknown, lines = listOf("?"))

    @Test
    fun theAutoRefreshRunsOnlyWhileTheAppIsInFront() {
        var refreshes = 0
        var active by mutableStateOf(true)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            ScreenCard(prompt, busy = false, error = null, onKey = {}, onChoose = {}, onRefresh = { refreshes++ }, active = active)
        }
        rule.mainClock.advanceTimeBy(SCREEN_REFRESH_MS * 2 + 100)
        assertTrue("refreshes while in front: $refreshes", refreshes >= 2)
        active = false
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeByFrame()
        val before = refreshes
        rule.mainClock.advanceTimeBy(SCREEN_REFRESH_MS * 5)
        assertEquals("no polling in the background", before, refreshes)
        active = true
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeBy(SCREEN_REFRESH_MS + 100)
        assertTrue("resumes in front", refreshes > before)
    }

    @Test
    fun rawScreenIsALinkOnlyWhenGivenAndOnlyATapOpensIt() {
        var opened = 0
        var phone by mutableStateOf(true)
        rule.setContent {
            ScreenCard(prompt, busy = false, error = null, onKey = {}, onChoose = {}, onRefresh = {},
                onTerminal = if (phone) ({ opened++ }) else null)
        }
        rule.waitForIdle()
        assertEquals("never opened by itself", 0, opened)
        rule.onNodeWithText(RAW_SCREEN_LINK).performClick()
        rule.waitForIdle()
        assertEquals(1, opened)
        phone = false // a computer chat has no raw screen
        rule.waitForIdle()
        assertEquals(0, rule.onAllNodesWithText(RAW_SCREEN_LINK).fetchSemanticsNodes().size)
    }
}
