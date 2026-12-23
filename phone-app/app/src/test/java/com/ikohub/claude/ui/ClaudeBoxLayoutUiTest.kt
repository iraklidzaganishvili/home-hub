package com.ikohub.claude.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import com.ikohub.claude.CBoxEvent
import com.ikohub.claude.CBoxOption
import com.ikohub.claude.CBoxPrompt
import com.ikohub.claude.CBoxState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.6.3 K1: composer keys on one line, a clear working pill, "needs you" with a reason, compact tabs. */
class ClaudeBoxLayoutUiTest : CBoxUiTestBase() {
    private fun desc(d: String) = rule.onNodeWithContentDescription(d, useUnmergedTree = true)

    @Test
    fun attachMessageAndSendSitOnOneLine() {
        add(session("s1", "one", CBoxState.Working), user("u1", 1, "go"))
        launch()
        type("next") // while Claude works, Send joins Stop once there is something to send
        val attach = desc("Attach").getBoundsInRoot()
        val send = desc("Send").getBoundsInRoot()
        val field = composer().getBoundsInRoot()
        // reference app 0.10.1 composer: attach · field · send on one line, nothing else (Interrupt sits by ⋮).
        assertEquals(attach.top.value, send.top.value, 0.5f)
        assertTrue("field between attach and send", attach.right <= field.left && field.right <= send.left)
        assertTrue("field sits within the key row", field.top >= attach.top - 8.dp && field.bottom <= attach.bottom + 8.dp)
    }

    @Test
    fun stopAndSendTradePlaces() {
        add(session("s1", "one", CBoxState.Working), user("u1", 1, "hi"))
        launch()
        desc("Attach").assertIsDisplayed()
        desc("Stop").assertIsDisplayed()
        assertEquals("nothing to send", 0, rule.onAllNodes(androidx.compose.ui.test.hasContentDescription("Send")).fetchSemanticsNodes().size)
        h.push(CBoxEvent.Status("s1", CBoxState.Idle, null, null), "e-1")
        idle()
        desc("Send").assertIsDisplayed()
        assertEquals("nothing to stop", 0, rule.onAllNodes(androidx.compose.ui.test.hasContentDescription("Stop")).fetchSemanticsNodes().size)
    }

    /** On an empty focused draft Send puts the keyboard away: it must not turn into Stop under the user's thumb. */
    @Test
    fun sendStaysWhileTypingSoATapNeverStopsClaudeByAccident() {
        add(session("s1", "one", CBoxState.Working), user("u1", 1, "hi"))
        launch()
        composer().performClick(); idle()
        clickDesc("Send")
        composer().assertIsNotFocused()
        assertEquals(0, fake.calls.count { it.startsWith("interrupt") })
    }

    @Test
    fun workingShowsClaudesOwnSpinnerLine() {
        add(session("s1", "one", CBoxState.Working), user("u1", 1, "go"))
        launch()
        h.push(CBoxEvent.Status("s1", CBoxState.Working, "✻ Cogitating… (12s · ↓ 3.4k tokens)", null), "e-1")
        idle()
        assertTabState("one", "working") // 1.8.1: the chip's state (the status line folded into ⋮)
        // R1 1.2: the spinner is parsed into the pinned strip (glyph gone, time and tokens kept).
        text("Cogitating").assertIsDisplayed()
        text("12s", substring = true).assertIsDisplayed()
        text("↓ 3.4k").assertIsDisplayed()
    }

    @Test
    fun needsYouSaysWhatClaudeNeeds() {
        add(session("s1", "one", CBoxState.Working), user("u1", 1, "test it"))
        launch()
        val p = CBoxPrompt(CBoxPrompt.Kind.Permission, "Do you want to proceed?", revision = 3,
            options = listOf(CBoxOption("1", "Yes", id = "y"), CBoxOption("2", "No", id = "n")),
            body = listOf(" Bash command", "   npm test", "   Run the tests", " Do you want to proceed?"))
        h.push(CBoxEvent.Status("s1", CBoxState.Waiting, null, p), "e-1")
        idle()
        // The chip says "needs you" (1.8.1, was the status line); ⋮ shows the word; what Claude asks is on the card.
        assertTabState("one", "needs you")
        clickDesc("More")
        text("needs you").assertIsDisplayed()
    }

    @Test
    fun theSessionButtonIsCompactAndTheSessionsScreenScrolls() {
        for (i in 1..8) add(session("s$i", title = "session number $i with a long name", created = i.toDouble()))
        launch()
        val button = tab("session number 1 with a long name").getBoundsInRoot()
        // Two lines (name, folder); the name is clipped so the top row keeps its keys.
        assertTrue("compact button height: ${button.bottom - button.top}", button.bottom - button.top <= 60.dp)
        desc("More").assertIsDisplayed()
        openSessions()
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(androidx.compose.ui.test.hasText("session number 8 with a long name"))
        sessionRow("session number 8 with a long name").assertIsDisplayed()
        rule.onNodeWithText("New chat").assertIsDisplayed()
    }

    // ---- 1.8.1: one slim top row, and the keyboard can always be put away ----

    private fun transcript() = rule.onNode(hasScrollToIndexAction())

    /** Tabs, Show on PC and ⋮ share ONE row: the transcript starts right under it (1.8.0: ~190 dp). */
    @Test
    @org.robolectric.annotation.Config(qualifiers = "w360dp-h780dp") // 1.9.1: 48 dp keys; at 320 dp Show on PC goes into ⋮
    fun theTopAreaIsOneSlimRow() {
        fake.viewer = true
        add(session("s1", "one", CBoxState.Working), assistant("a1", 1, "busy"))
        launch()
        val top = transcript().getBoundsInRoot().top
        println("TOP-AREA-DP $top")
        assertTrue("top area height: $top", top <= 60.dp)
        val tab = rule.onNodeWithText("one").getBoundsInRoot()
        for (d in listOf("Show on PC", "More")) {
            val key = desc(d).assertIsDisplayed().getBoundsInRoot()
            assertTrue("$d sits on the tab row", key.top < tab.bottom && key.bottom > tab.top)
        }
    }

    @Test
    fun tappingTheTranscriptPutsTheKeyboardAway() {
        add(session("s1", "one"), assistant("a1", 1, "hi"))
        launch()
        composer().performClick(); idle()
        composer().assertIsFocused()
        transcript().performTouchInput { this.click(this.center) }; idle()
        composer().assertIsNotFocused()
    }

    @Test
    fun scrollingTheTranscriptPutsTheKeyboardAway() {
        add(session("s1", "one"), *(1..30).map { assistant("a$it", it, "line $it") }.toTypedArray())
        launch()
        composer().performClick(); idle()
        composer().assertIsFocused()
        transcript().performTouchInput { swipeDown() }; idle()
        composer().assertIsNotFocused()
    }

    @Test
    fun tappingTheTopRowPutsTheKeyboardAway() {
        add(session("s1", "one"), assistant("a1", 1, "hi"))
        launch()
        composer().performClick(); idle()
        composer().assertIsFocused()
        openSessions() // the session button is on the top row
        closeSessions()
        composer().assertIsNotFocused()
    }

    @Test
    fun theKeyboardsSendKeyOnAnEmptyDraftPutsItAway() {
        add(session("s1", "one"), assistant("a1", 1, "hi"))
        launch()
        composer().performClick(); idle()
        composer().assertIsFocused()
        composer().performImeAction(); idle()
        composer().assertIsNotFocused()
        assertTrue("nothing sent", fake.calls.none { it.startsWith("send") })
    }

    @Test
    fun theSendArrowOnAnEmptyDraftPutsTheKeyboardAway() {
        add(session("s1", "one"), assistant("a1", 1, "hi"))
        launch()
        composer().performClick(); idle()
        composer().assertIsFocused()
        sendKey().performClick(); idle()
        composer().assertIsNotFocused()
        assertTrue("nothing sent", fake.calls.none { it.startsWith("send") })
    }

    @Test
    fun theSendArrowWithTextStillSends() {
        add(session("s1", "one"), assistant("a1", 1, "hi"))
        launch()
        type("hello")
        sendKey().performClick(); idle()
        assertTrue("sent", fake.calls.any { it.startsWith("send s1 hello") })
        composer().assertIsFocused()
    }

    @Test
    fun theKeyboardsSendKeyWithTextStillSendsAndKeepsTyping() {
        add(session("s1", "one"), assistant("a1", 1, "hi"))
        launch()
        type("hello")
        composer().performImeAction(); idle()
        composer().assertIsFocused()
    }
}
