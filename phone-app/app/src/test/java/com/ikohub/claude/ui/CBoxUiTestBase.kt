package com.ikohub.claude.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import com.ikohub.claude.CBOX_SESSION_BUTTON
import com.ikohub.claude.CBOX_SESSION_ROW
import com.ikohub.claude.NEW_CHAT
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performTextInput
import com.ikohub.claude.CBoxMessage
import com.ikohub.claude.CBoxSession
import com.ikohub.claude.CBoxState
import org.junit.After
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Real ClaudeBoxScreen on a Robolectric ComponentActivity, fed by [UiFakeService]. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
abstract class CBoxUiTestBase {
    @get:Rule(order = 0) val register = RegisterComponentActivity()
    @get:Rule(order = 1) val rule = createComposeRule()
    internal open val h = UiHarness()
    internal val fake get() = h.fake

    @After fun tearDownHarness() = h.close()

    internal fun session(id: String, title: String = id, state: CBoxState = CBoxState.Idle, created: Double = 1.0) =
        CBoxSession(id, title = title, cwd = "C:\\Users\\User\\$id", created = created, lastActive = created, state = state)

    internal fun user(id: String, seq: Int, text: String) =
        CBoxMessage(id, seq, CBoxMessage.Role.User, text, created = seq.toDouble(), delivery = CBoxMessage.Delivery.Delivered)

    internal fun assistant(id: String, seq: Int, text: String, status: CBoxMessage.Status = CBoxMessage.Status.Done) =
        CBoxMessage(id, seq, CBoxMessage.Role.Assistant, text, status = status, created = seq.toDouble())

    internal fun add(s: CBoxSession, vararg messages: CBoxMessage) {
        fake.sessions[s.id] = s
        fake.history[s.id] = messages.toList()
    }

    /** Screen up, stream connected, first sync done. */
    internal fun launch() {
        rule.setContent { h.Content() }
        h.connect()
        rule.waitForIdle()
    }

    internal fun idle() = rule.waitForIdle()
    internal fun text(t: String, substring: Boolean = false) = rule.onNodeWithText(t, substring = substring, useUnmergedTree = true)
    internal fun count(t: String, substring: Boolean = false) =
        rule.onAllNodesWithText(t, substring = substring, useUnmergedTree = true).fetchSemanticsNodes().size
    internal fun click(t: String, substring: Boolean = false) { rule.onNodeWithText(t, substring = substring).performClick(); idle() }
    /** Long-press a tab on its title side (the open tab's right end is its ✕ key). */
    /** 1.9.0: the top row's session button (current chat's dot + name + ▾) opens the full-screen sessions list. */
    internal fun openSessions() { if (!listShown()) rule.onNodeWithTag(CBOX_SESSION_BUTTON).performClick(); idle() }
    /** The list of chats is on screen (by itself while no chat is open). */
    internal fun listShown() = rule.onAllNodes(hasTestTag(com.ikohub.claude.CBOX_CHATS)).fetchSemanticsNodes().isNotEmpty()
    /** Back leaves the list for the open chat. */
    internal fun closeSessions() { androidx.test.espresso.Espresso.pressBack(); idle() }
    /** A row of the open sessions screen. */
    internal fun sessionRow(title: String) = rule.onNode(hasText(title) and hasTestTag(CBOX_SESSION_ROW))
    /** Opens chat [title] through the sessions screen (1.8 tapped its chip). */
    internal fun selectTab(title: String) { openSessions(); sessionRow(title).performScrollTo().performClick(); idle() }
    /** Long-press on [t]'s row in the sessions screen: Rename / Close / Resume / End session. */
    internal fun longPressTab(t: String) {
        openSessions()
        sessionRow(t).performScrollTo().performTouchInput { longClick(androidx.compose.ui.geometry.Offset(left + 24f, centerY)) }
        idle()
    }
    internal fun clickDesc(d: String) { rule.onNodeWithContentDescription(d).performClick(); idle() }
    /** The sessions screen's "+ New chat" (opens the New tab sheet). */
    internal fun newTab() { openSessions(); rule.onNodeWithText(NEW_CHAT).performClick(); idle() }
    /** ⋮ ("More", 1.8.1: one menu for the open tab and the screen) on the top row, then [item]. */
    internal fun sessionMenu(item: String) { clickDesc("More"); click(item) }
    /** 12-03: End waits behind "Chat ended · Undo"; this sends the waiting End now (as leaving the tab would). */
    internal fun sendWaitingEnd() { rule.runOnIdle { h.model.undo.flush() }; idle() }
    internal fun composer() = rule.onNode(hasSetTextAction())
    /** The top row's session button showing chat [title] (merged: state word = stateDescription, running count in its text). */
    internal fun tab(title: String) = rule.onNode(hasText(title) and hasTestTag(CBOX_SESSION_BUTTON))
    /** The state word: the session button says it to TalkBack, ⋮ shows it. */
    internal fun assertTabState(title: String, word: String) {
        tab(title).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, word))
    }
    internal fun type(t: String) { composer().performTextInput(t); idle() }
    internal fun sendKey() = rule.onNodeWithContentDescription("Send")
    internal fun SemanticsNodeInteraction.textValue(): String =
        fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
    internal fun SemanticsNodeInteraction.editValue(): String =
        fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()
}
