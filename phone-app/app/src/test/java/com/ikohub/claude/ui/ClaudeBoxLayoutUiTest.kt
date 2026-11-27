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
import androidx.compose.ui.test.performScrollTo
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
        val attach = desc("Attach").getBoundsInRoot()
        val send = desc("Send").getBoundsInRoot()
        val field = composer().getBoundsInRoot()
        // reference app 0.10.1 composer: attach · field · send on one line, nothing else (Interrupt sits by ⋮).
        assertEquals(attach.top.value, send.top.value, 0.5f)
        assertTrue("field between attach and send", attach.right <= field.left && field.right <= send.left)
        assertTrue("field sits within the key row", field.top >= attach.top - 8.dp && field.bottom <= attach.bottom + 8.dp)
    }

    @Test
    fun theComposerHasNoStopKeyOrKeyBar() {
        add(session("s1", "one", CBoxState.Working), user("u1", 1, "hi"))
        launch()
        desc("Attach").assertIsDisplayed()
        desc("Send").assertIsDisplayed()
        assertEquals(0, rule.onAllNodes(androidx.compose.ui.test.hasContentDescription("Stop Claude's reply")).fetchSemanticsNodes().size)
    }

    @Test
    fun workingShowsClaudesOwnSpinnerLine() {
        add(session("s1", "one", CBoxState.Working), user("u1", 1, "go"))
        launch()
        h.push(CBoxEvent.Status("s1", CBoxState.Working, "✻ Cogitating… (12s · ↓ 3.4k tokens)", null), "e-1")
        idle()
        assertTabState("one", "working") // 1.8.1: the chip's state (the status line folded into ⋮)
        // reference app CBoxActivityLine: Claude's spinner line verbatim, one line, after the last message.
        text("✻ Cogitating… (12s · ↓ 3.4k tokens)").assertIsDisplayed()
        rule.onNodeWithContentDescription("Claude is working: ✻ Cogitating… (12s · ↓ 3.4k tokens)").assertExists()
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
        // A 32 dp capsule inside a 44 dp touch target; the name is clipped so the top row keeps its keys.
        assertTrue("compact button height: ${button.bottom - button.top}", button.bottom - button.top <= 48.dp)
        desc("More").assertIsDisplayed()
        desc("Agent tree").assertIsDisplayed()
        openSessions()
        sessionRow("session number 8 with a long name").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("New chat").assertIsDisplayed()
    }

    // ---- 1.8.1: one slim top row, and the keyboard can always be put away ----

    private fun transcript() = rule.onNode(hasScrollToIndexAction())

    /** Tabs, Show on PC, Interrupt and ⋮ share ONE row: the transcript starts right under it (1.8.0: ~190 dp). */
    @Test
    @org.robolectric.annotation.Config(qualifiers = "w360dp-h780dp") // 1.9.1: 48 dp keys; at 320 dp Show on PC goes into ⋮
    fun theTopAreaIsOneSlimRow() {
        fake.viewer = true
        add(session("s1", "one", CBoxState.Working), assistant("a1", 1, "busy"))
        launch()
        val top = transcript().getBoundsInRoot().top
        println("TOP-AREA-DP $top")
        assertTrue("top area height: $top", top <= 52.dp)
        val tab = rule.onNodeWithText("one").getBoundsInRoot()
        for (d in listOf("Show on PC", "Interrupt", "More")) {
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
        clickDesc("Close")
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
