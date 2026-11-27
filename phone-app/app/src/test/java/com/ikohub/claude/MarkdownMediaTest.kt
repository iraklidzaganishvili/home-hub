package com.ikohub.claude

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tables (reference app ClaudeMarkdown rules and limits), visual fences (contract §2), image syntax and openable links. */
class MarkdownMediaTest {
    private fun table(header: String, divider: String, rows: List<String>) =
        (listOf(header, divider) + rows).joinToString("\n")

    @Test
    fun tableAlignmentFromTheDivider() {
        val md = table("| a | b | c | d |", "|:--|:-:|--:|---|", listOf("| 1 | 2 | 3 | 4 |"))
        assertEquals(listOf(MdBlock.Table(listOf("a", "b", "c", "d"), listOf(listOf("1", "2", "3", "4")),
            listOf(MdAlign.Left, MdAlign.Center, MdAlign.Right, MdAlign.None))), Markdown.parse(md))
    }

    @Test
    fun singleDashDividerAndNoOuterPipes() {
        val md = "a | b\n- | :-\n1 | 2"
        assertEquals(listOf(MdBlock.Table(listOf("a", "b"), listOf(listOf("1", "2")), listOf(MdAlign.None, MdAlign.Left))),
            Markdown.parse(md))
    }

    @Test
    fun wideRowsPadHeaderAndAlignment() {
        val md = table("| a | b |", "|---|---|", listOf("| 1 | 2 | 3 |"))
        assertEquals(listOf(MdBlock.Table(listOf("a", "b", ""), listOf(listOf("1", "2", "3")),
            listOf(MdAlign.None, MdAlign.None, MdAlign.None))), Markdown.parse(md))
    }

    @Test
    fun notATable() {
        // One column, header/divider count mismatch, junk in the divider.
        assertTrue(Markdown.parse("| a |\n|---|\n| 1 |").none { it is MdBlock.Table })
        assertTrue(Markdown.parse("| a | b |\n|---|---|---|\n| 1 | 2 |").none { it is MdBlock.Table })
        assertTrue(Markdown.parse("| a | b |\n|---|-x-|\n| 1 | 2 |").none { it is MdBlock.Table })
    }

    @Test
    fun tableEndsAtAListOrHeadingLine() {
        val blocks = Markdown.parse("| a | b |\n|---|---|\n| 1 | 2 |\n- item | x")
        assertEquals(MdBlock.Table(listOf("a", "b"), listOf(listOf("1", "2")), listOf(MdAlign.None, MdAlign.None)), blocks[0])
        assertEquals(MdBlock.Item("item | x", null, 0), blocks[1])
    }

    @Test
    fun tableLimitsFallBackToCodeWithANote() {
        val rows200 = table("| n | v |", "|---|---|", (1..200).map { "| $it | x |" })
        assertTrue(Markdown.parse(rows200).single() is MdBlock.Table)
        val rows201 = table("| n | v |", "|---|---|", (1..201).map { "| $it | x |" })
        val code = Markdown.parse(rows201).single() as MdBlock.Code
        assertEquals("A table can contain up to 200 data rows.", code.note)
        assertEquals(rows201, code.text)

        val cols12 = table((1..12).joinToString(" | ", "| ", " |"), List(12) { "---" }.joinToString("|", "|", "|"), emptyList())
        assertTrue(Markdown.parse(cols12).single() is MdBlock.Table)
        val cols13 = table("| a | b |", "|---|---|", listOf((1..13).joinToString(" | ", "| ", " |")))
        assertEquals("A table can contain up to 12 columns.", (Markdown.parse(cols13).single() as MdBlock.Code).note)

        val cellOk = table("| a | b |", "|---|---|", listOf("| ${"x".repeat(2048)} | y |"))
        assertTrue(Markdown.parse(cellOk).single() is MdBlock.Table)
        // 2 KB counts UTF-8 bytes: 1025 two-byte letters are over.
        val cellBig = table("| a | b |", "|---|---|", listOf("| ${"é".repeat(1025)} | y |"))
        assertEquals("A table cell can contain up to 2 KB of text.", (Markdown.parse(cellBig).single() as MdBlock.Code).note)
    }

    @Test
    fun fenceInfo() {
        assertEquals(Markdown.FenceInfo("chart", null, true), Markdown.fenceInfo("chart"))
        assertEquals(Markdown.FenceInfo("chart", 300, true), Markdown.fenceInfo(" chart  height=300 "))
        assertEquals(Markdown.FenceInfo("html", 640, true), Markdown.fenceInfo("html height=9999999999999"))
        assertEquals(Markdown.FenceInfo("html", 120, true), Markdown.fenceInfo("html height=12"))
        assertEquals(Markdown.FenceInfo("html", 120, true), Markdown.fenceInfo("html height=-5"))
        assertEquals(Markdown.FenceInfo("mermaid", 200, true), Markdown.fenceInfo("mermaid\theight=+200"))
        assertEquals(Markdown.FenceInfo("chart", null, false), Markdown.fenceInfo("chart height=abc"))
        assertEquals(Markdown.FenceInfo("chart", null, false), Markdown.fenceInfo("chart height="))
        assertEquals(Markdown.FenceInfo("chart", null, false), Markdown.fenceInfo("chart tall"))
        assertEquals(Markdown.FenceInfo("chart", null, false), Markdown.fenceInfo("chart height=300 extra"))
        assertEquals(Markdown.FenceInfo("", null, true), Markdown.fenceInfo(""))
        assertNull(Markdown.height("width=3"))
        assertEquals(240, Markdown.defaultHeight("chart"))
        assertEquals(320, Markdown.defaultHeight("html"))
        assertEquals(320, Markdown.defaultHeight("mermaid"))
    }

    @Test
    fun closedVisualFencesGoToVizFence() {
        val json = "{\"type\":\"bar\"}"
        assertEquals(listOf(MdBlock.Paragraph("Look:"), MdBlock.Visual("chart", 300, json), MdBlock.Paragraph("done")),
            Markdown.parse("Look:\n```chart height=300\n$json\n```\ndone"))
        assertEquals(listOf(MdBlock.Visual("mermaid", null, "graph TD\n  A-->B")), Markdown.parse("```Mermaid\ngraph TD\n  A-->B\n```"))
        assertEquals(listOf(MdBlock.Visual("html", null, "<b>x</b>")), Markdown.parse("~~~html\n<b>x</b>\n~~~"))
        // A longer opening fence needs a closing one at least as long.
        assertEquals(listOf(MdBlock.Visual("html", null, "```\ninner\n```")), Markdown.parse("````html\n```\ninner\n```\n````"))
    }

    @Test
    fun streamingVisualFenceIsAPlaceholderNotRawJson() {
        val md = "Here:\n```chart\n{\"type\":\"li"
        assertEquals(listOf(MdBlock.Paragraph("Here:"), MdBlock.VisualPending("chart", 240)), Markdown.parse(md, final = false))
        assertEquals(listOf(MdBlock.VisualPending("html", 500)), Markdown.parse("```html height=500\n<div>", final = false))
        // Once the reply is final an open fence shows its source with a note.
        val done = Markdown.parse(md, final = true).last() as MdBlock.Code
        assertEquals("The visual fence is still open.", done.note)
        assertEquals("{\"type\":\"li", done.text)
    }

    @Test
    fun invalidVisualFencesFallBackToCode() {
        assertEquals(listOf(MdBlock.Code("chart", "{}", "Use a language followed by an optional height=N.")),
            Markdown.parse("```chart big\n{}\n```"))
        assertEquals(listOf(MdBlock.Code("html", "  ", "The visual source is empty.")), Markdown.parse("```html\n  \n```"))
        val huge = "x".repeat(256 * 1024 + 1)
        assertEquals("Visual source can be up to 256 KB.", (Markdown.parse("```html\n$huge\n```").single() as MdBlock.Code).note)
    }

    @Test
    fun otherFencesStayCode() {
        assertEquals(listOf(MdBlock.Code("json", "{}")), Markdown.parse("```json\n{}\n```"))
        assertEquals(listOf(MdBlock.Code("python", "x = 1")), Markdown.parse("```python title=a.py\nx = 1\n```"))
        assertEquals(listOf(MdBlock.Code("json", "{\"a\"")), Markdown.parse("```json\n{\"a\"", final = false))
    }

    @Test
    fun markdownImagesAreLinksNeverLoaded() {
        assertEquals(listOf(MdSpan("see "), MdSpan("a cat", link = "https://x.y/cat.png"), MdSpan(" ok")),
            Markdown.inline("see ![a cat](https://x.y/cat.png) ok"))
        assertEquals(listOf(MdSpan("https://x.y/c.png", link = "https://x.y/c.png")), Markdown.inline("![](https://x.y/c.png)"))
        assertEquals(listOf(MdSpan("wow!")), Markdown.inline("wow!"))
    }

    @Test
    fun onlyHttpLinksOpen() {
        assertTrue(Markdown.openable("https://youtu.be/dQw4w9WgXcQ?t=5"))
        assertTrue(Markdown.openable("http://pc:8080/x"))
        assertFalse(Markdown.openable("intent://scan/#Intent;scheme=zxing;end"))
        assertFalse(Markdown.openable("javascript:alert(1)"))
        assertFalse(Markdown.openable("file:///sdcard/a.png"))
        assertFalse(Markdown.openable("content://com.ikohub.cboxfiles/x"))
        assertFalse(Markdown.openable("not a url"))
        assertFalse(Markdown.openable("https:///nohost"))
    }
}
