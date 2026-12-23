package com.ikohub.claude.ui

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.ikohub.claude.CBoxAttach
import com.ikohub.claude.CBoxOption
import com.ikohub.claude.CBoxPrompt
import com.ikohub.claude.CBoxSession
import com.ikohub.claude.CBoxSource
import com.ikohub.claude.CBoxState
import com.ikohub.claude.READ_ONLY_CARD_NOTE
import com.ikohub.claude.chatEmptyDetail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.9.0: prompt cards in computer sessions. read_only = readable, nothing answerable; ok = like a phone chat, never raw. */
class ClaudeBoxComputerCardsUiTest : CBoxUiTestBase() {

    private fun pc(id: String, title: String, state: CBoxState, attach: CBoxAttach): CBoxSession =
        session(id, title, state).copy(source = CBoxSource.Computer, attach = attach)

    private fun permission(revision: Long) = CBoxPrompt(
        CBoxPrompt.Kind.Permission, "Bash command", body = listOf("rm -rf build/", "Do you want to proceed?"),
        options = listOf(CBoxOption("1", "Yes", id = "yes"), CBoxOption("2", "No", id = "no")), revision = revision)

    private fun choices() = fake.calls.filter { it.startsWith("choose") || it.startsWith("keys") }

    @Test
    fun aReadOnlyComputerCardCantBeAnsweredAndHasNoRawScreen() {
        add(pc("pc-a", "pc chat", CBoxState.Waiting, CBoxAttach.ReadOnly).copy(prompt = permission(4)), user("u1", 1, "go"))
        launch()
        text("Bash command").assertExists()
        text(READ_ONLY_CARD_NOTE).assertExists()
        rule.onNodeWithContentDescription("1, Yes").assertIsNotEnabled().performClick(); idle()
        assertEquals(0, count("Raw screen"))
        assertTrue(choices().toString(), choices().isEmpty())
        assertTrue(h.terminals.isEmpty())
    }

    @Test
    fun aReadOnlyComputerScreenCardHasNoWorkingKeys() {
        add(pc("pc-a", "pc chat", CBoxState.Waiting, CBoxAttach.ReadOnly).copy(prompt = CBoxPrompt(CBoxPrompt.Kind.Unknown,
            "Claude's screen needs a look", lines = listOf("row 1"), options = listOf(CBoxOption("1", "Yes", id = "yes")), clipped = true)),
            user("u1", 1, "go"))
        launch()
        text("Claude's screen needs a look").assertExists()
        text(READ_ONLY_CARD_NOTE).assertExists()
        rule.onNodeWithContentDescription("Key Enter").performScrollTo().assertIsNotEnabled().performClick(); idle()
        rule.onNodeWithContentDescription("Key 1").assertIsNotEnabled()
        rule.onNodeWithContentDescription("1, Yes").performScrollTo().assertIsNotEnabled().performClick(); idle()
        assertTrue(choices().toString(), choices().isEmpty())
        // Reading is still fine: Refresh reloads the snapshot.
        val snaps = fake.calls.count { it.startsWith("session pc-a") }
        rule.onNodeWithContentDescription("Refresh").performScrollTo().performClick(); idle()
        assertTrue(fake.calls.count { it.startsWith("session pc-a") } > snaps)
    }

    @Test
    fun anAttachedComputerCardAnswersLikeAPhoneChatButNeverOffersRaw() {
        add(pc("pc-a", "pc chat", CBoxState.Waiting, CBoxAttach.Ok).copy(prompt = permission(4)), user("u1", 1, "go"))
        launch()
        assertEquals(0, count(READ_ONLY_CARD_NOTE))
        assertEquals("no Raw screen button on the card", 0, count("Raw screen"))
        rule.onNodeWithContentDescription("1, Yes").assertIsEnabled().performClick(); idle()
        assertTrue(fake.calls.toString(), "choose pc-a 4 yes" in fake.calls)
        assertTrue(h.terminals.isEmpty())
    }

    @Test
    fun aPhoneCardStillOffersRawAndAComputerChatDoesntMentionIt() {
        add(session("s1", "one", CBoxState.Waiting).copy(prompt = permission(4)), user("u1", 1, "go"))
        launch()
        text("Terminal ›").assertExists()
        assertEquals(0, count(READ_ONLY_CARD_NOTE))
        val phone = session("s2", "two")
        // R1 1.5: no "⋮ → Raw screen" jargon in the empty chat, phone or PC.
        assertFalse(chatEmptyDetail(phone).contains("Raw screen"))
        assertFalse(chatEmptyDetail(phone.copy(source = CBoxSource.Computer)).contains("Raw screen"))
    }
}
