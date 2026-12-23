package com.ikohub.claude

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** R1 1.2: Claude Code's scraped spinner line → the strip's words; a bad split would show junk or nothing. */
class CBoxStatusStripTest {
    @Test
    fun spinnerLosesGlyphAndKeyHintsAndKeepsTimeAndTokens() {
        assertEquals(CBoxSpinner("Running ./gradlew :app:testDebugUnitTest", "1m 12s", "↓ 8.4k"),
            parseSpinner("✻ Running ./gradlew :app:testDebugUnitTest… (1m 12s · ↓ 8.4k tokens · esc to interrupt)"))
        assertEquals(CBoxSpinner("Thinking", "3s"), parseSpinner("✢ Thinking… (3s · esc to interrupt)"))
        assertEquals(CBoxSpinner("Cogitating", "12s", "↑ 1.2k", listOf("thinking")), parseSpinner("✶ Cogitating… (12s · ↑ 1.2k tokens · thinking)"))
        assertEquals(CBoxSpinner("Cogitating"), parseSpinner("* Cogitating… (esc to interrupt · ctrl+t to show todos)"))
        assertEquals(CBoxSpinner("Editing statusline.js (part 2)"), parseSpinner("✶ Editing statusline.js (part 2)…"))
        assertEquals(CBoxSpinner("Working", "1h 02m 3s"), parseSpinner("Working (1h 02m 3s)"))
    }

    @Test
    fun noSpinnerIsNull() {
        assertNull(parseSpinner(null))
        assertNull(parseSpinner(""))
        assertNull(parseSpinner("  ✻ "))
    }

    @Test
    fun stripWordsForEachState() {
        val s = CBoxSession("s", model = "opus", effort = "high", state = CBoxState.Working,
            activity = "✻ Running tests… (1m 12s · ↓ 3.4k tokens · esc to interrupt)")
        assertEquals(StripText("Running tests", "1m 12s", "Opus · high · 2 agents ›", "↓ 3.4k"), stripText(s, 99.0, 2, null))
        // A PC chat sends no spinner: "Working" and the phone's own turn clock.
        assertEquals(StripText("Working", "1m 39s", "Opus · high", null), stripText(s.copy(activity = null), 99.0, 0, null))
        assertEquals(StripText("Working", null, "", null), stripText(CBoxSession("p", state = CBoxState.Working), null, 0, null))
        assertEquals("Needs you", stripText(s.copy(state = CBoxState.Waiting), 5.0, 0, null).label)
        assertEquals(StripText("Starting Claude…", null, "Opus · high", null), stripText(s.copy(state = CBoxState.Starting), 5.0, 0, null))
        // The link is down: the spinner is old news.
        assertEquals(StripText("Last update 1m 5s ago · reconnecting", null, "Opus · high", null), stripText(s, 99.0, 0, 65.0))
        assertEquals("Connection lost · reconnecting", stripText(s, 99.0, 0, 0.0).label)
        assertEquals("Sonnet 4.5 · medium", modelEffortWords("claude-sonnet-4-5", "med"))
        assertEquals("Opus 5.6", modelEffortWords("claude-opus-5-6[1m]", ""))
        assertEquals("Opus 5.6", modelEffortWords("Opus 5.6", ""))
        assertEquals("a date is no version", "Opus 5", modelEffortWords("claude-opus-5-20260401", ""))
        assertEquals("Haiku 4.5", modelEffortWords("claude-haiku-4-5-20251001", ""))
        assertEquals("an alias has none", "Opus · high", modelEffortWords("opus", "high"))
    }
}
