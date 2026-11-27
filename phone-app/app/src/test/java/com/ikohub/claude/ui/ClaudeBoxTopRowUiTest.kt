package com.ikohub.claude.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.ikohub.claude.CBoxState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** 1.9.1 (Codex P2): with 48 dp keys the chat's name must not vanish on a 360 dp phone with a big font. */
class ClaudeBoxTopRowUiTest : CBoxUiTestBase() {
    private fun desc(d: String) = rule.onNodeWithContentDescription(d, useUnmergedTree = true)
    private fun descCount(d: String) = rule.onAllNodes(androidx.compose.ui.test.hasContentDescription(d), useUnmergedTree = true)
        .fetchSemanticsNodes().size

    @Test
    @Config(qualifiers = "w360dp-h780dp")
    fun theTitleStaysReadableAt360dpRawWorkingOfflineAndBigFont() {
        fake.viewer = true
        add(session("s1", "fix grades", CBoxState.Working), assistant("a1", 1, "busy"))
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 1.3f)) {
                Box(Modifier.width(360.dp)) { h.Content() }
            }
        }
        h.connect()
        idle()
        sessionMenu("Raw screen")
        // The stream drops: the offline chip shows on the row too.
        fake.stream.trySend(null)
        idle()
        text("offline").assertIsDisplayed()
        desc("Interrupt").assertIsDisplayed()
        desc("More").assertIsDisplayed()
        val title = text("fix grades").assertIsDisplayed().getBoundsInRoot()
        val w = title.right - title.left
        assertTrue("title width $w", w >= 40.dp)
        // Show on PC moved into ⋮ rather than squeeze the name; it still works from there.
        assertEquals(0, descCount("Show on PC"))
        // Back to chat and the tree went into ⋮ as well (Interrupt and ⋮ stay on the row).
        assertEquals(0, descCount("Back to chat"))
        clickDesc("More")
        text("Back to chat").assertIsDisplayed()
        text("Agent tree", substring = true).assertIsDisplayed()
        click("Show on PC")
        assertTrue(fake.calls.toString(), fake.calls.any { it.contains("show") })
    }

    @Test
    @Config(qualifiers = "w600dp-h900dp")
    fun aRoomyRowKeepsEveryKey() {
        fake.viewer = true
        add(session("s1", "one", CBoxState.Working), assistant("a1", 1, "busy"))
        rule.setContent { Box(Modifier.width(600.dp)) { h.Content() } }
        h.connect()
        idle()
        for (d in listOf("Show on PC", "Interrupt", "More")) desc(d).assertIsDisplayed()
        assertEquals(1, rule.onAllNodes(androidx.compose.ui.test.hasContentDescription("Agent tree", substring = true), useUnmergedTree = true)
            .fetchSemanticsNodes().size)
    }
}
