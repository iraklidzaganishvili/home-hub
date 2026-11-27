package com.ikohub.claude.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.ikohub.claude.CBoxNode
import com.ikohub.claude.CBoxOption
import com.ikohub.claude.CBoxPrompt
import com.ikohub.claude.CBoxRawScreenState
import com.ikohub.claude.CBoxSession
import com.ikohub.claude.CBoxSessionBody
import com.ikohub.claude.CBoxState
import com.ikohub.claude.CBoxTermTarget
import com.ikohub.claude.CBoxTreeSheet
import com.ikohub.claude.RawScreenLead
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The raw screen (only on the user's tap since 1.9.0) and the agents sheet (reference app CBoxTreeSheet), on their own. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class CBoxRawScreenUiTest {
    @get:Rule(order = 0) val register = RegisterComponentActivity()
    @get:Rule(order = 1) val rule = createComposeRule()

    private val raw = CBoxRawScreenState()
    private var session by mutableStateOf(CBoxSession("s1", state = CBoxState.Working))

    private fun body() = rule.setContent {
        CBoxSessionBody(session, raw, Modifier.fillMaxSize(),
            terminal = { target, m -> Text("TERM " + (target as CBoxTermTarget.Session).sessionId, m) }) { Text("CHAT") }
    }

    /** 1.9.0 (feedback: "every session should be openable on the phone. With the chat screen, not the terminal screen."). */
    @Test
    fun noWaitingStateEverOpensTheRawScreenByItself() {
        rule.mainClock.autoAdvance = false
        body()
        rule.mainClock.advanceTimeByFrame()
        val opts = listOf(CBoxOption("1", "Yes"))
        for (p in listOf(null, CBoxPrompt(CBoxPrompt.Kind.Unknown, lines = listOf("?")),
            CBoxPrompt(CBoxPrompt.Kind.Question), CBoxPrompt(CBoxPrompt.Kind.Permission, options = opts, clipped = true),
            CBoxPrompt(CBoxPrompt.Kind.Permission, options = opts))) {
            session = session.copy(state = CBoxState.Waiting, prompt = p)
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            rule.mainClock.advanceTimeByFrame()
            rule.mainClock.advanceTimeBy(10_000)
            rule.onNodeWithText("CHAT").assertExists()
            assertFalse("$p", raw.isRaw("s1"))
        }
    }

    @Test
    fun onlyIkosTapOpensItAndTheLeadGoesBack() {
        session = session.copy(state = CBoxState.Waiting, prompt = null)
        rule.setContent {
            androidx.compose.foundation.layout.Column {
                if (raw.isRaw(session.id)) RawScreenLead { raw.back(session) }
                else Text("OPEN", Modifier.clickable { raw.open(session) })
                CBoxSessionBody(session, raw, Modifier.fillMaxSize(),
                    terminal = { _, m -> Text("TERM", m) }) { Text("CHAT") }
            }
        }
        rule.onNodeWithText("CHAT").assertExists()
        rule.onNodeWithText("OPEN").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("TERM").assertExists()
        rule.onNodeWithText("Raw screen").assertIsDisplayed()
        rule.onNodeWithContentDescription("Back to chat").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("CHAT").assertExists()
        // Claude stops waiting while the user is on the raw screen he opened: it stays until he goes back.
        rule.onNodeWithText("OPEN").performClick()
        session = session.copy(state = CBoxState.Working)
        rule.waitForIdle()
        rule.onNodeWithText("TERM").assertExists()
    }

    @Test
    fun theAgentsSheetShowsTheWholeTreeWithItsLegend() {
        var done = 0
        val now = System.currentTimeMillis() / 1000.0
        rule.setContent {
            CBoxTreeSheet(listOf(CBoxNode("a", type = "coder", started = now - 5),
                CBoxNode("b", "a", ai = CBoxNode.AI.Codex, type = "codex", started = now - 2)), now, 0.0) { done++ }
        }
        rule.onNodeWithText("Agents · 2 running").assertIsDisplayed()
        for (t in listOf("Claude", "Codex", "agy", "done")) rule.onNodeWithText(t).assertExists()
        rule.onNodeWithText("Done").performClick()
        assertEquals(1, done)
    }

    @Test
    fun anEmptyAgentsSheetSaysSo() {
        rule.setContent { CBoxTreeSheet(emptyList(), 0.0, 0.0) {} }
        rule.onNodeWithText("Agents").assertIsDisplayed()
        rule.onNodeWithText("No agents in this chat yet").assertIsDisplayed()
        rule.onNodeWithText("Sub-agents and Codex jobs show up here while they run.").assertIsDisplayed()
    }
}
