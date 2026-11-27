package com.ikohub.claude

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerEnterTest {
    private fun v(t: String, sel: TextRange = TextRange(t.length), composing: TextRange? = null) = TextFieldValue(t, sel, composing)

    /** Feeds [steps] through one reader like the composer does; returns the reader and the last result. */
    private fun run(vararg steps: TextFieldValue): Pair<EnterReader, TextFieldValue?> {
        val reader = EnterReader()
        var last: TextFieldValue? = null
        for (i in 1 until steps.size) last = reader.read(steps[i - 1], steps[i])
        return reader to last
    }

    @Test
    fun voiceTypingsNewLineAfterAPhraseStaysANewLine() {
        // Gboard voice typing: partial results as a growing composition, committed, then "new line" types a lone "\n".
        val (reader, enter) = run(v(""), v("hello", composing = TextRange(0, 5)), v("hello there", composing = TextRange(0, 11)),
            v("hello there"), v("hello there\n"))
        assertTrue(reader.dictating)
        assertNull(enter)
        // And a following phrase, with its leading space, then another "new line".
        val (_, again) = run(v(""), v("hi you", composing = TextRange(0, 6)), v("hi you"), v("hi you\n"),
            v("hi you\nok then", composing = TextRange(7, 14)), v("hi you\nok then"), v("hi you\nok then "),
            v("hi you\nok then \n"))
        assertNull(again)
    }

    @Test
    fun theNewLineAtTheEndOfAPhraseCompositionStaysANewLine() {
        assertNull(run(v("a"), v("a hello there", composing = TextRange(2, 13)), v("a hello there\n")).second)
    }

    @Test
    fun aKeyboardsEnterStillSends() {
        // Typed word by word (one-word compositions), then the keyboard's "\n": Send, without the "\n".
        val (reader, enter) = run(v(""), v("h", composing = TextRange(0, 1)), v("hi", composing = TextRange(0, 2)), v("hi "),
            v("hi y", composing = TextRange(3, 4)), v("hi yo", composing = TextRange(3, 5)), v("hi yo\n"))
        assertFalse(reader.dictating)
        assertEquals("hi yo", enter?.text)
    }

    @Test
    fun typingAfterDictatingMakesEnterSendAgain() {
        // Dictated, then a letter typed by hand: back to typing, so the keyboard's Enter sends.
        val (reader, enter) = run(v(""), v("hello there", composing = TextRange(0, 11)), v("hello there"),
            v("hello theres"), v("hello theres\n"))
        assertFalse(reader.dictating)
        assertEquals("hello theres", enter?.text)
        // A backspace by hand does the same.
        assertEquals("hello ther", run(v(""), v("hello there", composing = TextRange(0, 11)), v("hello there"),
            v("hello ther"), v("hello ther\n")).second?.text)
    }

    @Test
    fun sendingStartsTheNextDraftAsTyping() {
        val reader = EnterReader()
        reader.read(v(""), v("hello there", composing = TextRange(0, 11)))
        assertTrue(reader.dictating)
        reader.reset()
        assertEquals("ok", reader.read(v("ok"), v("ok\n"))?.text)
    }

    @Test
    fun pastingSeveralWordsIsNotDictation() {
        // A paste has no composition: Enter after it still sends.
        assertEquals("one two three", run(v(""), v("one two three"), v("one two three\n")).second?.text)
    }

    /** The composer's keyboard path as ClaudeBoxScreen wires it: composerEdit, send() resets the reader. */
    private class Composer {
        val reader = EnterReader()
        var value = TextFieldValue("")
        val sent = mutableListOf<String>()
        fun edit(next: TextFieldValue) = when (val e = composerEdit(reader, value, next)) {
            is ComposerEdit.Text -> value = e.value
            is ComposerEdit.Send -> { value = e.value; send() }
        }
        fun send() {
            val t = value.text.trimEnd()
            if (t.isEmpty()) return
            sent += t; reader.reset(); value = TextFieldValue("")
        }
        /** K1's long-press on send: a new line at the cursor, not through the keyboard's text. */
        fun longPressNewline() {
            val sel = value.selection
            value = TextFieldValue(value.text.replaceRange(sel.min, sel.max, "\n"), TextRange(sel.min + 1))
        }
    }

    @Test
    fun composerVoiceNewLineInsertsANewLineAndNeverSends() {
        val c = Composer()
        c.edit(v("buy milk", composing = TextRange(0, 8)))
        c.edit(v("buy milk"))
        c.edit(v("buy milk\n"))
        assertEquals("buy milk\n", c.value.text)
        c.edit(v("buy milk\nand eggs", composing = TextRange(9, 17)))
        c.edit(v("buy milk\nand eggs"))
        c.edit(v("buy milk\nand eggs\n"))
        assertEquals(emptyList<String>(), c.sent)
        assertEquals("buy milk\nand eggs\n", c.value.text)
    }

    @Test
    fun composerTypingByHandOrSendingGoesBackToEnterSends() {
        val c = Composer()
        c.edit(v("hello there", composing = TextRange(0, 11)))
        c.edit(v("hello there"))
        c.edit(v("hello theres")) // a key typed by hand
        c.edit(v("hello theres\n"))
        assertEquals(listOf("hello theres"), c.sent)
        // Dictated again, sent with the Send key: the next draft starts as typing, so its Enter sends.
        c.edit(v("one more thing", composing = TextRange(0, 14)))
        c.edit(v("one more thing"))
        c.send()
        c.edit(v("ok"))
        c.edit(v("ok\n"))
        assertEquals(listOf("hello theres", "one more thing", "ok"), c.sent)
    }

    @Test
    fun composerLongPressNewlineStaysANewLineEitherWay() {
        val c = Composer()
        c.edit(v("a"))
        c.longPressNewline()
        assertEquals("a\n", c.value.text)
        assertEquals(emptyList<String>(), c.sent)
        // Typing on after it, a keyboard Enter still sends.
        c.edit(v("a\nb"))
        c.edit(v("a\nb\n"))
        assertEquals(listOf("a\nb"), c.sent)
        // While dictating, a long-press newline does not end dictation.
        c.edit(v("hi you", composing = TextRange(0, 6)))
        c.edit(v("hi you"))
        c.longPressNewline()
        c.edit(v("hi you\nthen this", composing = TextRange(7, 16)))
        c.edit(v("hi you\nthen this"))
        c.edit(v("hi you\nthen this\n"))
        assertEquals(listOf("a\nb"), c.sent)
    }

    @Test
    fun clearingTheDraftByHandEndsDictation() {
        val reader = EnterReader()
        reader.read(v(""), v("hello there", composing = TextRange(0, 11)))
        reader.read(v("hello there", composing = TextRange(0, 11)), v("hello there"))
        assertTrue(reader.dictating)
        reader.read(v("hello there"), v("")) // select-all + delete
        assertFalse(reader.dictating)
        assertEquals("ok", run(v(""), v("hello there", composing = TextRange(0, 11)), v("hello there"), v(""), v("ok"),
            v("ok\n")).second?.text)
    }

    @Test
    fun dictatedPunctuationKeepsDictating() {
        // "hello there" + "period" (a lone "." commit) + "new line": still dictation, so the "\n" is a new line.
        val (reader, enter) = run(v(""), v("hello there", composing = TextRange(0, 11)), v("hello there"), v("hello there."),
            v("hello there.\n"))
        assertTrue(reader.dictating)
        assertNull(enter)
        assertNull(run(v(""), v("is it on", composing = TextRange(0, 8)), v("is it on"), v("is it on?"), v("is it on?\n")).second)
        // A digit typed by hand ends it, like a letter.
        assertEquals("hello there3", run(v(""), v("hello there", composing = TextRange(0, 11)), v("hello there"),
            v("hello there3"), v("hello there3\n")).second?.text)
    }

    @Test
    fun dictationIsAppendedToTheDraft() {
        assertEquals("fix it", dictationAppend("", " fix it "))
        assertEquals("please fix it", dictationAppend("please", "fix it"))
        assertEquals("please\nfix it", dictationAppend("please\n", "fix it"))
        assertEquals("please ", dictationAppend("please ", "   "))
    }
}
