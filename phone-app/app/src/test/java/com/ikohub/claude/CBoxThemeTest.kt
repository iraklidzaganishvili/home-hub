package com.ikohub.claude

import androidx.compose.material3.Typography
import androidx.compose.ui.text.font.FontFamily
import org.junit.Assert.assertEquals
import org.junit.Test

class CBoxThemeTest {
    @Test
    fun cwdFoldsTheHomeFolder() {
        assertEquals("~\\proj", shortCwd("C:\\Users\\User\\proj"))
        assertEquals("~", shortCwd("c:\\users\\User"))
        assertEquals("~/web-app", shortCwd("/home/user/web-app"))
        assertEquals("D:\\games", shortCwd("D:\\games"))
    }

    @Test
    fun statusLineReadsLikeClaudeCode() {
        val s = CBoxSession("a", cwd = "C:\\Users\\User\\proj", model = "opus", effort = "medium", state = CBoxState.Working)
        assertEquals("working 1m12s · opus/m · ~\\proj", statusLine(s, 72.0))
        assertEquals("needs you · ~\\proj", statusLine(s.copy(model = "", effort = "", state = CBoxState.Waiting), null))
        assertEquals("idle", statusLine(CBoxSession("b"), null))
    }

    @Test
    fun spinnerFramesAreClaudeCodes() {
        assertEquals(setOf("·", "✢", "✳", "✶", "✻", "✽"), SPINNER.toSet())
    }

    // ---- 1.6.4 shell: reference app CBoxRootView / CBoxTabStrip / CBoxChatView rules ----

    @Test
    fun stateWordsAndGlyphsAreTheReferenceAppOnes() {
        assertEquals(listOf("starting", "idle", "working", "needs you", "closing…", "stopped", "archived"),
            listOf(CBoxState.Starting, CBoxState.Idle, CBoxState.Working, CBoxState.Waiting, CBoxState.Closing, CBoxState.Stopped,
                CBoxState.Archived).map(::stateWord))
        assertEquals(listOf("●", "●", "◌", "!", "◼", "■", "■"),
            listOf(CBoxState.Starting, CBoxState.Working, CBoxState.Idle, CBoxState.Waiting, CBoxState.Closing, CBoxState.Stopped,
                CBoxState.Archived).map(::stateGlyph))
    }

    @Test
    fun effortShortensLikeTheReferenceApp() {
        assertEquals(listOf("l", "m", "m", "h", "xh", "max", "ult", ""),
            listOf("low", "medium", "med", "high", "xhigh", "max", "ultra", "").map(::effortShort))
        assertEquals("opus/max", modelEffort("opus", "max"))
        assertEquals("opus", modelEffort("opus", ""))
        assertEquals("h", modelEffort("", "high"))
        assertEquals("sonnet/xh · ~\\proj", statusDetail(CBoxSession("a", model = "sonnet", effort = "xhigh", cwd = "C:\\Users\\User\\proj")))
    }

    @Test
    fun onlyAPcChatThePcCanCloseOffersEnd() {
        val pc = CBoxSession("pc-a", source = CBoxSource.Computer)
        assertEquals(listOf(true, false, true, false), listOf(CBoxSession("a"), pc, pc.copy(canEnd = true),
            pc.copy(canEnd = true, state = CBoxState.Stopped)).map(::cboxCanEnd))
    }

    @Test
    fun endSessionSaysWhatItDoesLikeTheTuf() {
        assertEquals("Stops Claude in ~\\proj and closes its tab on the PC. The chat stays in History.",
            endSessionMessage("C:\\Users\\User\\proj"))
        assertEquals("No chats open", NO_TABS_TITLE)
        assertEquals("Start Claude in a folder on pc.", NO_TABS_DETAIL)
    }

    @Test
    fun agentsKeyCountsRunningAgentsAndFallsBackToThePcCount() {
        // reference app CBoxTreeLayout.summary(trees[id], fallbackRunning:): the PC's count until the tree is known.
        assertEquals(null, CBoxTreeLayout.summary(null, 0))
        assertEquals("1 agent", CBoxTreeLayout.summary(null, 1))
        assertEquals("3 agents", CBoxTreeLayout.summary(null, 3))
        assertEquals("a known empty tree wins over the PC's count", null, CBoxTreeLayout.summary(emptyList(), 3))
    }

    @Test
    fun tabMenuRulesFollowCBoxMenu() {
        val live = listOf(CBoxState.Starting, CBoxState.Idle, CBoxState.Working, CBoxState.Waiting, CBoxState.Closing)
        live.forEach { assertEquals("close while $it", true, cboxCanClose(CBoxSession("a", state = it))) }
        listOf(CBoxState.Stopped, CBoxState.Archived).forEach { assertEquals(false, cboxCanClose(CBoxSession("a", state = it))) }
        assertEquals(true, cboxCanResume(CBoxSession("a", state = CBoxState.Stopped)))
        assertEquals(false, cboxCanResume(CBoxSession("a", state = CBoxState.Stopped, handedOff = true)))
        assertEquals(false, cboxCanResume(CBoxSession("a", state = CBoxState.Idle)))
    }

    @Test
    fun headClipKeepsTheEndOfAFolder() {
        assertEquals("short", headClip("short", 10))
        assertEquals("…\\android", headClip("opus/m · ~\\home-hub\\android", 9))
    }

    @Test
    fun textUsesTheAppFaceAndCodeStaysMonospace() {
        // the user: the Claude box uses the app's font; only column-aligned text (code, the agent tree) is monospace.
        val app = Typography().bodyLarge.fontFamily
        for (style in listOf(Term.body, Term.small, Term.tiny, Term.strong, Term.title)) assertEquals(app, style.fontFamily)
        for (style in listOf(Term.code, Term.codeSmall, Term.codeTiny)) assertEquals(FontFamily.Monospace, style.fontFamily)
        assertEquals(Term.small.fontSize, Term.codeSmall.fontSize)
        assertEquals(Term.small.lineHeight, Term.codeSmall.lineHeight)
    }
}
