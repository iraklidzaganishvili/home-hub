package com.ikohub.claude

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** Pure parts of the Claude box UX: unknown node state, distinct tab names, folded tree parents. */
class CBoxUxTest {
    private fun decoded(json: String) = CBoxJson.snapshot("""{"session":{"id":"s1"},"tree":[$json]}""").tree.single()

    @Test
    fun anUnknownOrMissingNodeStateIsNeutralNotDone() {
        val queued = decoded("""{"id":"n","type":"coder","state":"queued","started":100}""")
        assertEquals(CBoxNode.State.Unknown, queued.state)
        assertEquals(CBoxNode.State.Unknown, decoded("""{"id":"n","started":100}""").state)
        assertEquals(CBoxNode.State.Done, decoded("""{"id":"n","state":"done","started":100}""").state)
        assertEquals(CBoxNode.State.Running, decoded("""{"id":"n","state":"Running","started":100}""").state)
        assertFalse(queued.isRunning)
        assertEquals(CBoxNodeStyle.Dot.Unknown, CBoxNodeStyle.dot(queued, 200.0, 0.0))
        assertEquals("?", CBoxNodeStyle.glyph(CBoxNodeStyle.Dot.Unknown))
        // Not running, not ended: no clock (it must neither tick nor freeze at a fake duration).
        assertEquals("—", CBoxNodeStyle.detail(queued, 200.0, 0.0))
        assertEquals("unknown", CBoxNodeStyle.status(queued))
        assertNull(CBoxTreeLayout.summary(listOf(queued)))
        // An unknown state that did end still has an honest duration.
        assertEquals("5s", CBoxNodeStyle.detail(queued.copy(ended = 105.0), 200.0, 0.0))
    }

    @Test
    fun statusWordSkipsABadgeThatRepeatsTheState() {
        assertEquals("done", CBoxNodeStyle.status(CBoxNode("a", state = CBoxNode.State.Done, badge = "DONE")))
        assertEquals("failed · BLOCKED", CBoxNodeStyle.status(CBoxNode("a", state = CBoxNode.State.Failed, badge = "BLOCKED")))
        assertEquals("running", CBoxNodeStyle.status(CBoxNode("a", badge = "DONE")))
    }

    @Test
    fun untitledSessionsGetDistinctTabNames() {
        val s = listOf(CBoxSession("a"), CBoxSession("b"), CBoxSession("c"), CBoxSession("d", cwd = "/x/proj"),
            CBoxSession("e", cwd = "C:\\y\\proj"), CBoxSession("f", title = "named"))
        val prompts = mapOf("c" to "\n  fix the   grades table now please\nsecond line")
        assertEquals(mapOf("a" to "Claude", "b" to "Claude 2", "c" to "fix the grades table", "d" to "proj", "e" to "proj 2",
            "f" to "named"), tabTitles(s) { prompts[it] })
        // A blank prompt is no name.
        assertEquals("Claude", tabTitles(listOf(CBoxSession("a"))) { "   " }["a"])
    }

    @Test
    fun tabNumbersStayWithTheirSessionWhenATabCloses() {
        val numbers = HashMap<String, Pair<String, Int>>()
        val (a, b, c) = listOf(CBoxSession("a"), CBoxSession("b"), CBoxSession("c"))
        assertEquals(mapOf("a" to "Claude", "b" to "Claude 2", "c" to "Claude 3"), tabTitles(listOf(a, b, c), numbers) { null })
        // "Claude" closes: the others keep their names (no shift).
        assertEquals(mapOf("b" to "Claude 2", "c" to "Claude 3"), tabTitles(listOf(b, c), numbers) { null })
        // A new one takes the free number.
        assertEquals("Claude", tabTitles(listOf(b, c, CBoxSession("d")), numbers) { null }["d"])
        // A session whose name changes (its first prompt arrived) gets a number for the new name.
        assertEquals("fix it", tabTitles(listOf(b, c, CBoxSession("d")), numbers) { if (it == "c") "fix it" else null }["c"])
    }

    @Test
    fun aDraftOnThePcIsASteadyHold() {
        val m = CBoxMessage("m", 1, CBoxMessage.Role.User, "hi", delivery = CBoxMessage.Delivery.Pending, hold = "draft")
        assertEquals("Text is in Claude's input box on the PC — queued until it's empty", queueReason(m, CBoxSession("s")))
    }

    @Test
    fun promptWordsAreShort() {
        assertEquals("ერთი ორი სამი ოთხი", promptWords("ერთი ორი სამი ოთხი ხუთი"))
        assertEquals("supercalifragilisti…", promptWords("supercalifragilisticexpialidocious word"))
        assertNull(promptWords(" \n "))
    }

    @Test
    fun aFoldedParentHidesItsWholeSubtreeAndCountsIt() {
        val nodes = listOf(CBoxNode("root", started = 1.0), CBoxNode("a", "root", started = 2.0), CBoxNode("a1", "a", started = 3.0),
            CBoxNode("b", "root", started = 4.0), CBoxNode("lone", started = 5.0))
        val open = CBoxTreeLayout.rows(nodes)
        assertEquals(listOf("root", "a", "a1", "b", "lone"), open.map { it.id })
        assertEquals(listOf(true, true, false, false, false), open.map { it.hasChildren })
        val folded = CBoxTreeLayout.rows(nodes, collapsed = setOf("root"))
        assertEquals(listOf("root", "lone"), folded.map { it.id })
        assertEquals(true, folded[0].collapsed)
        assertEquals(3, folded[0].hidden)
        val inner = CBoxTreeLayout.rows(nodes, collapsed = setOf("a", "lone"))
        assertEquals(listOf("root", "a", "b", "lone"), inner.map { it.id })
        assertEquals(1, inner[1].hidden)
        // A leaf can't be folded; folded descendants are not re-shown as roots.
        assertFalse(inner[3].collapsed)
    }

    @Test
    fun aClosedTabHandsOverToItsLeftNeighbourElseItsRight() {
        val keys = listOf("c:a", "c:b", "t:c")
        assertEquals("c:a", ClaudeBoxUi.neighborKey(keys, "c:b"))
        assertEquals("c:b", ClaudeBoxUi.neighborKey(keys, "t:c"))
        assertEquals("c:b", ClaudeBoxUi.neighborKey(keys, "c:a"))
        assertEquals(null, ClaudeBoxUi.neighborKey(listOf("c:a"), "c:a"))
        assertEquals(null, ClaudeBoxUi.neighborKey(keys, "c:zzz"))
    }

    @Test
    fun aKeyboardsEnterIsSendEvenWhenItAutocorrects() {
        fun v(t: String, sel: TextRange = TextRange(t.length), composing: TextRange? = null) = TextFieldValue(t, sel, composing)
        // Plain Enter at the end or mid-text.
        assertEquals("hi", typedEnter(v("hi"), v("hi\n"))?.text)
        assertEquals("ab", typedEnter(v("ab", TextRange(1)), v("a\nb", TextRange(2)))?.text)
        // Autocorrect fired by Enter: "teh" -> "the\n" (with and without a composition); the correction is kept.
        assertEquals(v("the"), typedEnter(v("teh"), v("the\n")))
        assertEquals(v("so the"), typedEnter(v("so teh", composing = TextRange(3, 6)), v("so the\n")))
        assertEquals(v("the"), typedEnter(v("thee"), v("the\n")))
        assertEquals("the end", typedEnter(v("teh end", TextRange(3)), v("the\n end", TextRange(4)))?.text)
        // A suggestion completing the composing word: "hel" -> "hello\n".
        assertEquals("hello", typedEnter(v("hel", composing = TextRange(0, 3)), v("hello\n"))?.text)
        // Enter over a selection: the whole draft, untouched.
        assertEquals(v("hello world", TextRange(0, 5)), typedEnter(v("hello world", TextRange(0, 5)), v("\n world", TextRange(1))))
        // Never Send: paste (even a single line ending in a new line), multi-line text, edits away from the cursor.
        assertNull(typedEnter(v("a"), v("ab\n")))
        assertNull(typedEnter(v("a"), v("ax\ny\n")))
        assertNull(typedEnter(v("teh"), v("the\nx\n")))
        assertNull(typedEnter(v("a\nteh"), v("the\n")))
        assertNull(typedEnter(v("ab", TextRange(1)), v("a\nc", TextRange(2))))
        assertNull(typedEnter(v("hello world", TextRange(0, 5)), v("hi\n world", TextRange(3))))
        assertNull(typedEnter(v("hi"), v("hi\n", TextRange(2))))
        // Voice typing dictates a phrase as one composition: its "new line" stays a new line.
        assertNull(typedEnter(v("hello there", composing = TextRange(0, 11)), v("hello there\n")))
        assertNull(typedEnter(v("hello there", composing = TextRange(0, 11)), v("hello, there\n")))
        assertNull(typedEnter(v("x"), v("x\n\n")))
        assertNull(typedEnter(v("h"), v("\n")))
        // The clipboard chip while a word is underlined: "abc" composing, "foo bar\n" pasted after it.
        assertNull(typedEnter(v("abc", composing = TextRange(0, 3)), v("abcfoo bar\n")))
        assertNull(typedEnter(v("x abc", composing = TextRange(2, 5)), v("x abcfoo bar\n")))
        assertNull(typedEnter(v("abc", composing = TextRange(0, 3)), v("abc" + "x".repeat(17) + "\n")))
        assertEquals("international", typedEnter(v("inter", composing = TextRange(0, 5)), v("international\n"))?.text)
        // Enter ends the composition: the draft handed back (kept when sending is blocked) has none.
        assertEquals(v("hi"), typedEnter(v("hi", composing = TextRange(0, 2)), v("hi\n")))
        assertEquals(v("ab cd", TextRange(0, 2)), typedEnter(v("ab cd", TextRange(0, 2), TextRange(3, 5)), v("\n cd", TextRange(1))))
        assertNull(typedEnter(v("a bc"), v("a \n")))
    }
}
