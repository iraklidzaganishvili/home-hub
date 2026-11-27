package com.ikohub.control

import android.view.KeyEvent
import com.ikohub.ModifierKey
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteKeyboardTest {
    private fun describe(events: List<String>) = events.map { raw ->
        val event = JSONObject(raw)
        when (event.getString("t")) {
            "text" -> "text:" + event.getString("s")
            "key" -> {
                val mods = event.optJSONArray("mods")
                val prefix = (0 until (mods?.length() ?: 0)).joinToString("") { mods!!.getString(it) + "+" }
                "key:$prefix" + event.getString("k")
            }
            else -> raw
        }
    }

    private class Recorder(var mods: Set<ModifierKey> = emptySet()) {
        val sent = ArrayList<String>()
        var used = 0
        val typing = RemoteTyping({ sent += it; true }, { mods }, { used++; mods = emptySet() })
    }

    @Test
    fun diffIsCodePointAwareForComposingReplacements() {
        assertEquals(KeyboardEdit(1, "🙃\n"), keyboardEdit("hi🙂", "hi🙃\n"))
        assertEquals(KeyboardEdit(0, ""), keyboardEdit("same", "same"))
        assertEquals(KeyboardEdit(3, ""), keyboardEdit("cat", ""))
    }

    @Test
    fun samsungStyleComposingTypesOnlyTheDifference() {
        val r = Recorder()
        // setComposingText("h"), ("he"), ("hel"), then autocorrect commits "Hello " over the composing word.
        r.typing.mirror("h", composing = true)
        r.typing.mirror("he", composing = true)
        r.typing.mirror("hel", composing = true)
        r.typing.mirror("Hello ", composing = false)
        assertEquals(listOf("text:h", "text:e", "text:l", "key:Back", "key:Back", "key:Back", "text:Hello "),
            describe(r.sent))
    }

    @Test
    fun backspaceAndNewlineAreKeys() {
        val r = Recorder()
        r.typing.mirror("ab", composing = false)
        r.typing.mirror("a", composing = false)
        val reset = r.typing.mirror("a\n", composing = false)
        assertTrue(reset)
        assertEquals(listOf("text:ab", "key:Back", "key:Enter"), describe(r.sent))
    }

    @Test
    fun emojiAndGeorgianGoAsUnicodeText() {
        val events = editEvents(KeyboardEdit(0, "გამარჯობა 🙂\tx"), emptySet())
        assertEquals(listOf("text:გამარჯობა 🙂", "key:Tab", "text:x"), describe(events))
    }

    @Test
    fun ctrlTurnsLettersIntoShortcutsAndIsOneShot() {
        val r = Recorder(setOf(ModifierKey.Ctrl))
        // A shortcut empties the buffer so the letter can't be re-diffed or autocorrected later.
        assertTrue(r.typing.mirror("c", composing = false))
        assertEquals(listOf("key:ctrl+c"), describe(r.sent))
        assertEquals(1, r.used)
        assertEquals("", r.typing.sent)
        r.typing.mirror("v", composing = false)
        assertEquals("text:v", describe(r.sent).last())
        assertEquals(listOf("key:ctrl+shift+a", "key:ctrl+Space", "text:é"),
            describe(editEvents(KeyboardEdit(0, "A é"), setOf(ModifierKey.Ctrl))))
    }

    @Test
    fun longTextIsChunkedUnderTheSocketLimit() {
        val events = editEvents(KeyboardEdit(0, "🙂".repeat(2500)), emptySet())
        assertEquals(3, events.size)
        assertTrue(events.all { it.toByteArray().size <= 8192 })
    }

    @Test
    fun bufferResetsAfterItGrowsLong() {
        val r = Recorder()
        assertFalse(r.typing.mirror("x".repeat(64), composing = false))
        assertTrue(r.typing.mirror("x".repeat(65), composing = false))
        assertFalse(r.typing.mirror("x".repeat(80), composing = true))
    }

    @Test
    fun keyCodesMapToAgentNames() {
        assertEquals("Back", remoteKeyName(KeyEvent.KEYCODE_DEL))
        assertEquals("Enter", remoteKeyName(KeyEvent.KEYCODE_ENTER))
        assertEquals("Left", remoteKeyName(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals("F12", remoteKeyName(KeyEvent.KEYCODE_F12))
        assertEquals("q", remoteKeyName(KeyEvent.KEYCODE_Q))
        assertEquals("7", remoteKeyName(KeyEvent.KEYCODE_7))
        assertNull(remoteKeyName(KeyEvent.KEYCODE_VOLUME_UP))
        assertEquals(setOf(ModifierKey.Ctrl, ModifierKey.Shift),
            metaModifiers(KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON))
    }

    @Test
    fun autocorrectBackspacesNeverCarryLatchedModifiers() {
        val r = Recorder()
        r.typing.mirror("teh", composing = true)
        r.mods = setOf(ModifierKey.Ctrl)
        r.typing.mirror("the", composing = false)
        assertEquals(listOf("text:teh", "key:Back", "key:Back", "key:ctrl+h", "key:ctrl+e"), describe(r.sent))
        // Only backspaces: the latched modifier is not used up.
        val b = Recorder()
        b.typing.mirror("ab", composing = false)
        b.mods = setOf(ModifierKey.Ctrl)
        assertFalse(b.typing.mirror("a", composing = false))
        assertEquals("key:Back", describe(b.sent).last())
        assertEquals(0, b.used)
    }

    @Test
    fun refusedSendKeepsOnlyWhatThePcReceived() {
        var accept = 2
        val sent = ArrayList<String>()
        val typing = RemoteTyping({ if (accept-- > 0) { sent += it; true } else false }, { emptySet() }, {})
        typing.mirror("ab", composing = false)
        typing.mirror("ab\ncd", composing = false) // the Enter goes through, "cd" is refused
        assertEquals("ab\n", typing.sent)
        accept = 10
        typing.mirror("ab\ncd", composing = false)
        assertEquals(listOf("text:ab", "key:Enter", "text:cd"), describe(sent))
        assertEquals("ab\ncd", typing.sent)
    }
}
