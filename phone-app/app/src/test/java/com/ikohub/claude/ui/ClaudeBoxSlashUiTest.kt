package com.ikohub.claude.ui

import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import com.ikohub.claude.CBoxEvent
import com.ikohub.claude.CBoxOption
import com.ikohub.claude.CBoxPrompt
import com.ikohub.claude.CBoxState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.6.4 K8: the "/" command popup and the menu sheet, like reference app 0.10.1 (CBoxSlashPopup / CBoxSlashMenuSheet). */
class ClaudeBoxSlashUiTest : CBoxUiTestBase() {
    private fun menu(revision: Long, options: Int = 2) = CBoxPrompt(CBoxPrompt.Kind.Menu, "Select model",
        options = (1..options).map { CBoxOption("$it", listOf("Sonnet", "Opus", "Haiku")[it - 1], id = "o$it") }, revision = revision)

    private fun nodes(d: String) = rule.onAllNodes(hasContentDescription(d, substring = true), useUnmergedTree = true).fetchSemanticsNodes().size

    @Test
    fun typingSlashListsCommandsAndFiltersThem() {
        add(session("s1", "one"), user("u1", 1, "hi"))
        launch()
        assertEquals(0, nodes("Commands"))
        type("/")
        assertTrue(fake.calls.toString(), "commands s1 fresh=false" in fake.calls)
        text("/model").assertExists()
        text("/compact").assertExists()
        text("<optional custom summarization instructions>").assertExists()
        text("skill").assertExists() // the plugin-skill's tag
        type("brain")
        text("/superpowers:brainstorming").assertExists()
        assertEquals(0, count("/model"))
        type("x")
        text("No command matches /brainx").assertExists()
        // A space closes the popup: the rest is the command's argument.
        composer().performTextClearance(); idle()
        type("/model ")
        assertEquals(0, nodes("Commands"))
        assertEquals("cached: one fetch per session", 1, fake.calls.count { it.startsWith("commands") })
    }

    @Test
    fun aCommandThatNeedsAnArgumentGoesInTheFieldAndOthersRunAtOnce() {
        add(session("s1", "one"), user("u1", 1, "hi"))
        launch()
        type("/comp")
        click("/compact")
        assertEquals("/compact ", composer().editValue())
        assertTrue(fake.calls.none { it.startsWith("send") })
        composer().performTextClearance(); idle()
        type("/cont")
        click("/context")
        assertTrue(fake.calls.toString(), "send s1 /context" in fake.calls)
        assertEquals("", composer().editValue())
        // R3: a long-press always puts it in the field (the per-row ↖ key is gone).
        type("/mo")
        assertEquals(0, rule.onAllNodesWithContentDescription("Put /model in the message field").fetchSemanticsNodes().size)
        rule.onNodeWithText("/model").performTouchInput { longClick() }; idle()
        assertEquals("/model ", composer().editValue())
    }

    @Test
    fun aFailedListSaysATypedCommandStillSendsAndRetryForcesAFetch() {
        add(session("s1", "one"), user("u1", 1, "hi"))
        fake.slashCommands = null
        launch()
        type("/")
        text("Couldn't load commands. A typed one still sends.").assertExists()
        fake.slashCommands = listOf(com.ikohub.claude.CBoxSlashCommand("model", menu = true))
        click("Retry")
        assertTrue(fake.calls.toString(), "commands s1 fresh=true" in fake.calls)
        text("/model").assertExists()
    }

    @Test
    fun aSentMenuCommandOpensItsMenuAsASheetAndCancelSendsEsc() {
        add(session("s1", "one"), user("u1", 1, "hi"))
        launch()
        type("/mo")
        click("/model")
        assertTrue(fake.calls.toString(), "send s1 /model" in fake.calls)
        // The picker comes up on the PC: the sheet shows its options and Cancel (Esc).
        h.push(CBoxEvent.Session(fake.change("s1") { it.copy(state = CBoxState.Waiting, prompt = menu(7)) }), "e-1")
        idle()
        text("Cancel (Esc)").assertExists()
        rule.onNode(hasContentDescription("Cancel (Esc)", substring = true)).assertIsEnabled()
        click("Cancel (Esc)")
        assertTrue(fake.calls.toString(), "keys s1 [Escape]" in fake.calls)
        assertEquals("the sheet closed", 0, count("Cancel (Esc)"))
    }

    @Test
    fun sheetErrorsAndTheStaleNoteShowInsideTheSheet() {
        add(session("s1", "one"), user("u1", 1, "hi"))
        launch()
        type("/model")
        sendKey().performClick(); idle()
        h.push(CBoxEvent.Session(fake.change("s1") { it.copy(state = CBoxState.Waiting, prompt = menu(9)) }), "e-1")
        idle()
        // Cancel fails: said inside the sheet (the screen's error line is under the scrim), the sheet stays.
        fake.failNext["keys"] = java.io.IOException("offline")
        click("Cancel (Esc)")
        text("Cancel (Esc)").assertExists()
        assertEquals("the sheet's own line + the screen's line under the scrim", 2, count("Couldn't close the menu"))
        h.model.dismissError(); idle()
        assertEquals(0, count("Couldn't close the menu"))
        // A stale pick from the sheet: its card is reloaded and carries the reference app's note (chat card + sheet card).
        fake.failNext["choose"] = httpError(409, "stale_prompt")
        fake.onSnapshot = { id -> fake.change(id) { it.copy(prompt = menu(10)) } }
        rule.onAllNodes(androidx.compose.ui.test.hasText("Opus", substring = true)).let { it[it.fetchSemanticsNodes().size - 1] }
            .performClick(); idle()
        assertTrue(fake.calls.toString(), "choose s1 9 o2" in fake.calls)
        text("Cancel (Esc)").assertExists()
        assertEquals(2, count("Prompt changed — check it and pick again"))
    }

    @Test
    fun aPickInTheSheetChoosesAndTheSheetClosesWhenThePromptGoes() {
        add(session("s1", "one"), user("u1", 1, "hi"))
        launch()
        type("/model")
        sendKey().performClick(); idle()
        h.push(CBoxEvent.Session(fake.change("s1") { it.copy(state = CBoxState.Waiting, prompt = menu(9)) }), "e-1")
        idle()
        text("Cancel (Esc)").assertExists()
        // The card shows in the chat and in the sheet: pick from the sheet (the last one drawn).
        rule.onAllNodes(androidx.compose.ui.test.hasText("Opus", substring = true), useUnmergedTree = false).fetchSemanticsNodes()
            .let { assertTrue("Opus shown", it.isNotEmpty()) }
        rule.onAllNodes(androidx.compose.ui.test.hasText("Opus", substring = true)).let { it[it.fetchSemanticsNodes().size - 1] }
            .performClick(); idle()
        assertTrue(fake.calls.toString(), "choose s1 9 o2" in fake.calls)
        assertEquals("prompt gone → sheet closed", 0, count("Cancel (Esc)"))
    }

    @Test
    fun plainTextAnOptionLessMenuOrANonMenuCommandNeverOpenTheSheet() {
        add(session("s1", "one"), user("u1", 1, "hi"))
        launch()
        type("/tmp/x broke")
        sendKey().performClick(); idle()
        h.push(CBoxEvent.Session(fake.change("s1") { it.copy(state = CBoxState.Waiting, prompt = menu(3)) }), "e-1")
        idle()
        assertEquals(0, count("Cancel (Esc)"))
        h.push(CBoxEvent.Session(fake.change("s1") { it.copy(state = CBoxState.Idle, prompt = null) }), "e-2")
        idle()
        // A known menu command whose screen has no options: the raw screen's job, not the sheet's.
        type("/model")
        sendKey().performClick(); idle()
        h.push(CBoxEvent.Session(fake.change("s1") { it.copy(state = CBoxState.Waiting, prompt = menu(4, options = 0)) }), "e-3")
        idle()
        assertEquals(0, count("Cancel (Esc)"))
    }

    @Test
    fun theReasonSendIsOffShowsAboveTheField() {
        add(session("s1", "one", CBoxState.Waiting), user("u1", 1, "hi"))
        launch()
        text("Claude is waiting — answer its card above").assertExists()
        type("hello")
        sendKey().assertIsNotEnabled()
        // The popup still lists commands while Send is off (a typed one is refused by the same gate).
        composer().performTextClearance(); idle()
        type("/")
        text("/model").assertExists()
    }
}
