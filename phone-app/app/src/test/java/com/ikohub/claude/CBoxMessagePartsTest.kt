package com.ikohub.claude

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** 1.9.2: separate messages inside one reply are drawn as separate blocks a small gap apart. */
class CBoxMessagePartsTest {
    private fun reply(text: String, parts: List<String> = emptyList()) =
        CBoxMessage("a1", 1, CBoxMessage.Role.Assistant, text, parts = parts)

    @Test
    fun twoSeparateMessagesBecomeTwoBlocks() {
        val m = reply("First.\n\nSecond.", listOf("First.", "Second."))
        assertEquals(listOf("First.", "Second."), messageParts(m))
    }

    @Test
    fun paragraphsOfOneMessageStayOneBlock() {
        // No parts (older agent / one transcript entry): a blank line is just a paragraph break.
        assertEquals(listOf("Para one.\n\nPara two."), messageParts(reply("Para one.\n\nPara two.")))
        // One entry with paragraphs: one block too.
        assertEquals(listOf("Para one.\n\nPara two."), messageParts(reply("Para one.\n\nPara two.", listOf("Para one.\n\nPara two."))))
    }

    @Test
    fun aMessageWithParagraphsKeepsThemInsideItsBlock() {
        val m = reply("A1\n\nA2\n\nB", listOf("A1\n\nA2", "B"))
        assertEquals(listOf("A1\n\nA2", "B"), messageParts(m))
    }

    @Test
    fun staleOrMismatchedPartsFallBackToTheText() {
        // The text grew (streamed) past what parts covers: never drop text.
        assertEquals(listOf("A\n\nB\n\nC"), messageParts(reply("A\n\nB\n\nC", listOf("A", "B"))))
        // Directive-cleaned text differs from the raw parts: never show text the PC removed.
        assertEquals(listOf("A\n\nB"), messageParts(reply("A\n\nB", listOf("A", "B\n[send: x.png]"))))
    }

    @Test
    fun blankPartsAreDroppedAndOneLeftIsOneBlock() {
        assertEquals(listOf("A\n\n"), messageParts(reply("A\n\n", listOf("A", ""))))
        assertEquals(listOf("A", "B"), messageParts(reply("A\n\n \n\nB", listOf("A", " ", "B"))))
    }

    @Test
    fun userMessagesAreNeverSplit() {
        val m = CBoxMessage("u1", 1, CBoxMessage.Role.User, "x\n\ny", parts = listOf("x", "y"))
        assertEquals(listOf("x\n\ny"), messageParts(m))
    }

    @Test
    fun partsComeFromTheWireAndAreOptional() {
        val with = CBoxJson.message(JSONObject("""{"id":"a1","role":"assistant","text":"A\n\nB","parts":["A","B"]}"""))!!
        assertEquals(listOf("A", "B"), with.parts)
        val without = CBoxJson.message(JSONObject("""{"id":"a1","role":"assistant","text":"A\n\nB"}"""))!!
        assertEquals(emptyList<String>(), without.parts)
        val bad = CBoxJson.message(JSONObject("""{"id":"a1","role":"assistant","text":"A","parts":"nope"}"""))!!
        assertEquals(listOf("A"), messageParts(bad))
    }

    @Test
    fun theGapIsSmall() {
        // 6 dp (MarkdownText's own block gap) + 8 dp: visible, well under the 18 dp between rows and the round boundary.
        assertEquals(14f, CBOX_PART_GAP.value)
    }
}
