package com.ikohub.claude

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.9.0: the raw screen opens ONLY on the user's tap (⋮ → Raw screen). Every waiting state is a chat card: an answerable
 * prompt gets the option card, anything else (no prompt, `unknown`, clipped) gets the screen card.
 */
class CBoxRawScreenTest {
    private val opts = listOf(CBoxOption("1", "Yes"), CBoxOption("2", "No"))
    private fun waiting(prompt: CBoxPrompt?) = CBoxSession("s", state = CBoxState.Waiting, prompt = prompt)

    @Test
    fun theScreenCardIsForEveryWaitThatTheOptionCardCantAnswer() {
        assertTrue(screenCardNeeded(waiting(null)))
        assertTrue(screenCardNeeded(waiting(CBoxPrompt(CBoxPrompt.Kind.Unknown))))
        assertTrue(screenCardNeeded(waiting(CBoxPrompt(CBoxPrompt.Kind.Question))))
        assertTrue(screenCardNeeded(waiting(CBoxPrompt(CBoxPrompt.Kind.Permission, options = opts, clipped = true))))
        assertFalse(screenCardNeeded(waiting(CBoxPrompt(CBoxPrompt.Kind.Permission, options = opts))))
        assertFalse(screenCardNeeded(CBoxSession("s", state = CBoxState.Working)))
        assertFalse(screenCardNeeded(CBoxSession("s", state = CBoxState.Idle, prompt = CBoxPrompt(CBoxPrompt.Kind.Unknown))))
    }

    @Test
    fun theSnapshotIsTheLastTwentyLinesOrTheWholeClippedBody() {
        val lines = (1..30).map { "line $it" }
        assertEquals((11..30).map { "line $it" }, screenCardLines(CBoxPrompt(lines = lines)))
        assertEquals("no lines but a body: its tail", (11..30).map { "line $it" }, screenCardLines(CBoxPrompt(body = lines)))
        val body = (1..300).map { "b$it" }
        assertEquals("clipped: the whole body, scrollable", body,
            screenCardLines(CBoxPrompt(body = body, lines = lines, clipped = true, options = opts)))
        val full = (1..900).map { "f$it" }
        assertEquals("clipped with full_body (1.9.0 agent): all of it", full,
            screenCardLines(CBoxPrompt(body = body, lines = lines, clipped = true, fullBody = full, options = opts)))
        assertEquals("full_body only counts when clipped", (11..30).map { "line $it" },
            screenCardLines(CBoxPrompt(lines = lines, fullBody = full)))
        assertEquals("clipped without a body: every line", lines, screenCardLines(CBoxPrompt(lines = lines, clipped = true)))
        assertEquals(emptyList<String>(), screenCardLines(null))
    }

    @Test
    fun aRefusedPickOrKeyIsACardLineNotARawScreen() {
        assertTrue(screenCardError("screen_unclear")!!.isNotBlank())
        assertTrue(screenCardError("prompt_clipped")!!.isNotBlank())
        assertTrue(screenCardError("prompt_open")!!.isNotBlank())
        assertNull(screenCardError("stale_prompt"))
        assertNull(screenCardError("bad_key"))
        // Review P2 (dead end vs a 1.8.2 agent): a phone chat's line points at the card's explicit Raw screen link;
        // a PC chat has no raw screen, so its line never mentions one.
        for (code in listOf("screen_unclear", "prompt_clipped", "prompt_open")) {
            assertTrue(code, screenCardError(code)!!.contains(RAW_SCREEN_LINK))
            assertFalse(code, screenCardError(code, computer = true)!!.contains("raw screen", ignoreCase = true))
        }
    }

    @Test
    fun theQuickKeysAreAllOnTheKeysAllowlist() {
        val names = SCREEN_KEYS.map { it.second } + (1..9).map(Int::toString)
        assertTrue(names.toString(), names.all { it in CBOX_KEYS })
        assertEquals(listOf("Enter", "Escape", "Up", "Down"), SCREEN_KEYS.map { it.second })
    }

    @Test
    fun rawStateChangesOnlyOnAnExplicitChoice() {
        val st = CBoxRawScreenState()
        assertFalse(st.isRaw("a"))
        st.open(CBoxSession("a", state = CBoxState.Waiting))
        assertTrue(st.isRaw("a"))
        st.back(CBoxSession("a", state = CBoxState.Waiting))
        assertFalse(st.isRaw("a"))
        st.open(CBoxSession("a", state = CBoxState.Working))
        st.open(CBoxSession("b", state = CBoxState.Working))
        st.retain(setOf("b"))
        assertFalse(st.isRaw("a"))
        assertTrue(st.isRaw("b"))
        st.forget("b")
        assertFalse(st.isRaw("b"))
    }

    @Test
    fun stateSurvivesTheSaverAndOldAutoTagsAreDropped() {
        val st = CBoxRawScreenState()
        st.open(CBoxSession("b"))
        val saved = with(CBoxRawScreenState.Saver) { androidx.compose.runtime.saveable.SaverScope { true }.save(st) }!!
        val back = CBoxRawScreenState.Saver.restore(saved)!!
        assertEquals(setOf("b"), back.raw)
        // A 1.8.2 bundle with auto-open memory ("a:"/"d:") restores only what the user opened themselves.
        val old = CBoxRawScreenState.Saver.restore(arrayListOf("a:x", "d:y", "r:z"))!!
        assertEquals(setOf("z"), old.raw)
    }
}
