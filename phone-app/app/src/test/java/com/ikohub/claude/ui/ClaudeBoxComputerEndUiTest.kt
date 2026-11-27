package com.ikohub.claude.ui

import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performClick
import com.ikohub.claude.CBoxEvent
import com.ikohub.claude.CBoxSession
import com.ikohub.claude.CBoxSource
import com.ikohub.claude.CBoxState
import com.ikohub.claude.CHAT_ENDED_ON_PC
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.9.0 follow-ups: computer chats are running ones only; one that ends while open stays readable with a banner. */
class ClaudeBoxComputerEndUiTest : CBoxUiTestBase() {
    private fun pc(id: String, title: String, state: CBoxState = CBoxState.Idle): CBoxSession =
        session(id, title, state, created = 2.0).copy(source = CBoxSource.Computer)

    private fun textFields() = rule.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size

    @Test
    fun anOpenComputerChatThatEndsOnThePcStaysWithABannerThenTheButtonMovesOn() {
        add(session("s1", "one"), assistant("a1", 1, "phone chat"))
        add(pc("pc-a", "pc chat", CBoxState.Working), assistant("b1", 1, "computer chat"))
        launch()
        selectTab("pc chat")
        text("computer chat").assertExists()
        assertEquals(1, textFields())
        // The PC publishes one `stopped`, then the chat leaves the list.
        val gone = fake.change("pc-a") { it.copy(state = CBoxState.Stopped) }
        h.push(CBoxEvent.Session(gone), "e-1"); idle()
        fake.sessions.remove("pc-a")
        h.push(CBoxEvent.Reset, "r-1"); idle()
        tab("pc chat").assertExists()
        text("computer chat").assertExists()
        assertTrue(count(CHAT_ENDED_ON_PC) >= 1)
        assertEquals("composer off", 0, textFields())
        assertEquals("no Resume for a PC chat", 0, count("Resume"))
        assertEquals("not reloaded once gone", 1, fake.calls.count { it.startsWith("session pc-a") })
        // Next open of the sessions screen: not listed, and the button shows another live chat.
        openSessions()
        assertEquals(0, rule.onAllNodes(androidx.compose.ui.test.hasText("pc chat") and
            androidx.compose.ui.test.hasTestTag(com.ikohub.claude.CBOX_SESSION_ROW)).fetchSemanticsNodes().size)
        text(com.ikohub.claude.NO_COMPUTER_SESSIONS).assertExists()
        clickDesc("Close")
        tab("one").assertExists()
        text("phone chat").assertExists()
    }

    @Test
    fun anEndedComputerChatIsNeverListedNorInHistory() {
        add(session("s1", "one"), assistant("a1", 1, "phone chat"))
        add(pc("pc-a", "pc live"), assistant("b1", 1, "x"))
        add(pc("pc-b", "pc ended", CBoxState.Stopped), assistant("c1", 1, "y"))
        launch()
        openSessions()
        sessionRow("pc live").assertExists()
        assertEquals(0, count("pc ended"))
        clickDesc("Close")
        sessionMenu("History")
        assertEquals(0, count("pc ended"))
    }

    @Test
    fun aComputerChatWithoutCommandsShowsNoSlashPopup() {
        add(pc("pc-a", "pc chat"), assistant("b1", 1, "computer chat"))
        fake.failNext["commands pc-a"] = httpError(404, "not_found")
        launch()
        type("/")
        assertTrue(fake.calls.any { it.startsWith("commands pc-a") })
        assertEquals(0, count("Couldn't load commands", substring = true))
        assertEquals(0, count("No commands"))
        assertEquals(0, count("Loading commands", substring = true))
    }

    @Test
    fun aPcDraftRefusalSaysIkoIsTyping() {
        add(pc("pc-a", "pc chat"), assistant("b1", 1, "computer chat"))
        fake.failNext["send pc-a"] = httpError(409, "pc_draft")
        launch()
        type("hello")
        sendKey().performClick(); idle()
        assertTrue(count("Someone is typing on the PC", substring = true) >= 1)
    }
}
