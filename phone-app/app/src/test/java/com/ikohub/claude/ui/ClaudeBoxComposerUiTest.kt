package com.ikohub.claude.ui

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onLast
import com.ikohub.claude.CBoxEvent
import com.ikohub.claude.CBoxState
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.6.1: every way a phone or a hardware keyboard sends, and the ways it inserts a new line instead. */
@OptIn(ExperimentalTestApi::class)
class ClaudeBoxComposerUiTest : CBoxUiTestBase() {

    private fun sends() = fake.calls.filter { it.startsWith("send ") }

    private fun ready() {
        add(session("s1", "one"), assistant("a0", 1, "ready"))
        launch()
    }

    @Test
    fun theKeyboardsSendActionSends() {
        ready()
        type("run the tests")
        composer().performImeAction(); idle()
        assertEquals(listOf("send s1 run the tests"), sends())
        assertEquals("", composer().editValue())
    }

    @Test
    fun aKeyboardThatTypesANewlineInsteadOfSendSends() {
        // Samsung-style: Enter arrives as "\n" committed at the cursor, not as the Send action.
        ready()
        type("hello")
        type("\n")
        assertEquals(listOf("send s1 hello"), sends())
        assertEquals("", composer().editValue())
    }

    @Test
    fun aTypedNewlineInAnEmptyDraftIsDroppedNotInserted() {
        ready()
        type("\n") // empty draft: nothing to send, and no stray blank line either
        assertEquals("", composer().editValue())
        assertEquals(emptyList<String>(), sends())
    }

    @Test
    fun hardwareEnterSendsAndShiftEnterIsANewLine() {
        ready()
        type("first")
        composer().requestFocus()
        composer().performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.Enter) } }; idle()
        assertEquals(emptyList<String>(), sends())
        assertEquals("first\n", composer().editValue())
        type("second")
        composer().performKeyInput { pressKey(Key.Enter) }; idle()
        assertEquals(listOf("send s1 first\nsecond"), sends())
        assertEquals("", composer().editValue())
    }

    @Test
    fun longPressOnSendInsertsANewLineAndNeverSends() {
        ready()
        type("line one")
        sendKey().performTouchInput { longClick() }; idle()
        assertEquals(emptyList<String>(), sends())
        assertEquals("line one\n", composer().editValue())
        type("line two")
        sendKey().performClick(); idle()
        assertEquals(listOf("send s1 line one\nline two"), sends())
    }

    @Test
    fun anAutocorrectFiredByEnterStillSendsTheCorrectedText() {
        // The keyboard replaces "teh" with "the" and adds its "\n" in one edit: Send, with the correction, no "\n".
        ready()
        type("teh")
        composer().performTextReplacement("the\n"); idle()
        assertEquals(listOf("send s1 the"), sends())
        assertEquals("", composer().editValue())
    }

    @Test
    fun pastedTextWithNewLinesNeverSendsAndATrailingNewLineNeverGoesOut() {
        ready()
        type("a")
        type("x\ny\n") // a multi-line paste
        type("b\n") // a one-line paste ending in a new line
        assertEquals(emptyList<String>(), sends())
        assertEquals("ax\ny\nb\n", composer().editValue())
        sendKey().performClick(); idle()
        assertEquals(listOf("send s1 ax\ny\nb"), sends())
    }

    @Test
    fun aDictatedChunkWithANewLineInsideStaysANewLine() {
        ready()
        type("hello\nworld")
        assertEquals(emptyList<String>(), sends())
        assertEquals("hello\nworld", composer().editValue())
    }

    @Test
    fun anEnterInTheSameFrameAsTheFirstCharacterSends() {
        ready()
        composer().requestFocus(); idle() // edits go through the input session, as a keyboard's do
        val insert = composer().fetchSemanticsNode().config.getOrNull(SemanticsActions.InsertTextAtCursor)!!.action!!
        // Both edits before any recomposition, as when a keyboard batches a character and its Enter.
        rule.runOnUiThread { insert(AnnotatedString("h")); insert(AnnotatedString("\n")) }
        idle()
        assertEquals(listOf("send s1 h"), sends())
        assertEquals("", composer().editValue())
    }

    @Test
    fun enterWithASelectionSendsTheWholeDraft() {
        ready()
        type("hello world")
        composer().performTextInputSelection(TextRange(0, 5)); idle()
        type("\n")
        assertEquals(listOf("send s1 hello world"), sends())
        assertEquals("", composer().editValue())
    }

    @Test
    fun aRotationWithTheNewTabSheetOpenKeepsTheChoicesAndTheFirstMessage() {
        val names = listOf("alpha", "beta", "gamma", "delta", "eps", "zeta")
        fake.cwds = names.map { "C:\\work\\$it" }
        val tester = StateRestorationTester(rule)
        tester.setContent { h.Content() }
        h.connect(); idle()
        newTab()
        // Every folder the PC allows is a chip, in the PC's order (reference app: no "All N folders" fold).
        names.forEach { text("C:\\work\\$it").assertExists() }
        click("C:\\work\\zeta")
        click("Haiku")
        rule.onAllNodes(hasSetTextAction()).onLast().performTextInput("half a first message")
        tester.emulateSavedInstanceStateRestore(); idle()
        text("Start Claude").assertExists() // the sheet is still open
        assertEquals("the first message survives", 1, count("half a first message"))
        rule.onNodeWithText("Start Claude").performScrollTo().performClick(); idle()
        assertTrue(fake.calls.toString(), "create C:\\work\\zeta haiku  half a first message" /* effort left on Default: none sent */ in fake.calls)
    }

    @Test
    fun aFolderThatArrivesWhileTheSheetIsOpenIsShown() {
        val names = listOf("alpha", "beta", "gamma", "delta", "eps", "zeta")
        fake.cwds = names.map { "C:\\work\\$it" }
        launch()
        newTab()
        assertEquals(0, count("omega", substring = true))
        fake.cwds = fake.cwds + "C:\\work\\omega"
        h.connect(); idle() // a resync brings the new folder
        text("C:\\work\\omega").assertExists()
        names.forEach { text("C:\\work\\$it").assertExists() }
    }

    @Test
    fun theFolderModelAndEffortAreRememberedForTheNextTab() {
        fake.cwds = listOf("C:\\work\\alpha", "C:\\work\\beta")
        launch()
        newTab()
        click("C:\\work\\beta")
        click("Sonnet")
        click("Low")
        rule.onNodeWithText("Start Claude").performScrollTo().performClick(); idle()
        assertEquals("sheet closed", 0, count("New tab"))
        newTab()
        rule.onNodeWithText("Start Claude").performScrollTo().performClick(); idle()
        assertEquals(2, fake.calls.count { it == "create C:\\work\\beta sonnet low null" })
    }

    @Test
    fun theNewTabSheetStartsFreshEachTimeItOpens() {
        launch()
        newTab()
        rule.onAllNodes(hasSetTextAction()).onLast().performTextInput("first task")
        rule.onNodeWithText("Start Claude").performScrollTo().performClick(); idle()
        assertEquals("sheet closed", 0, count("New tab"))
        newTab()
        assertEquals("", rule.onAllNodes(hasSetTextAction()).onLast().editValue())
    }

    @Test
    fun endSessionWarnsThatQueuedMessagesAreDropped() {
        add(session("s1", "one", CBoxState.Working), assistant("a0", 1, "busy"))
        launch()
        val gate = CompletableDeferred<Unit>().also { fake.sendGate = it } // the PC hasn't answered: still queued
        type("after this, run lint")
        composer().performImeAction(); idle()
        sessionMenu("End session")
        text("1 queued message hasn't reached Claude yet; it will be dropped.").assertIsDisplayed()
        click("Cancel")
        gate.complete(Unit); idle()
    }
}
