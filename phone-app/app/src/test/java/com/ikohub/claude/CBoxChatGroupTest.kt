package com.ikohub.claude

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The chats list's groups by prompt cache (12-22). */
class CBoxChatGroupTest {
    private val now = 1_000_000.0
    private fun chat(state: CBoxState = CBoxState.Idle, ago: Double = 0.0, source: CBoxSource = CBoxSource.Phone) =
        CBoxSession("c", state = state, created = 1.0, lastActive = now - ago, source = source)
    private fun read(expiresIn: Double, at: Double = now, ttl: Double = 3_600.0) =
        CBoxDiag(at = at, cacheTtl = ttl, cacheExpiresAt = now + expiresIn)

    @Test
    fun aChatThatJustAnsweredIsWarmAndALeftOneIsCold() {
        assertTrue(chatWarm(chat(ago = 60.0), read(3_500.0), now))
        assertFalse(chatWarm(chat(ago = 7_200.0), read(-3_600.0), now))
        assertEquals(ChatGroup.Warm, chatGroup(chat(), warm = true))
        assertEquals(ChatGroup.Cold, chatGroup(chat(), warm = false))
        assertEquals("a question comes first, whatever the cache", ChatGroup.Needs, chatGroup(chat(CBoxState.Waiting), warm = false))
    }

    @Test
    fun aWorkingChatIsWarmEvenWithAnOldReading() = assertTrue(chatWarm(chat(CBoxState.Working, ago = 9_000.0), read(-5_000.0), now))

    @Test
    fun aReadingOlderThanTheLastMessageDoesNotMakeItColdForAMoment() {
        assertTrue(chatWarm(chat(ago = 5.0), read(-100.0, at = now - 30), now))
        assertFalse("a newer reading decides", chatWarm(chat(ago = 5.0), read(-100.0, at = now), now))
        assertFalse("a 5 min cache", chatWarm(chat(ago = 400.0), read(-90.0, at = now - 500, ttl = 300.0), now))
    }

    @Test
    fun withoutAReadingTheLastMessageSays() {
        assertTrue(chatWarm(chat(ago = 3_000.0), null, now))
        assertFalse(chatWarm(chat(ago = 3_700.0), null, now))
    }

    @Test
    fun theModelIsTheStatusLinesAndOnlyAnIdlePhoneChatChangesIt() {
        val s = chat().copy(model = "opus")
        assertEquals("Opus 5.5", modelOf(s, CBoxDiag(model = "Opus 5.5")))
        assertEquals("opus", modelOf(s, CBoxDiag()))
        assertNull(modelChangeNote(s, null))
        assertEquals("You can change it when Claude is done", modelChangeNote(chat(CBoxState.Working), null))
        assertEquals("Change it on the PC with /model", modelChangeNote(chat(source = CBoxSource.Computer), null))
    }

    @Test
    fun theModelListSaysItIsForThisChatAndLosesItsPadding() {
        val p = CBoxPrompt(CBoxPrompt.Kind.Menu, "Select model", body = listOf("Select model", "Your pick is the default for new sessions."), sessionOnly = true)
        assertEquals(listOf(MODEL_THIS_CHAT), promptWellLines(p))
        assertEquals("Opus 5.5 ✔ · For complex work", optionLabel("Opus 5.5 ✔             For complex work"))
    }
}
