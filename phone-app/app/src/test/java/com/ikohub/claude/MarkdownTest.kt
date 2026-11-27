package com.ikohub.claude

import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownTest {
    @Test
    fun blocks() {
        val md = """
            ## Plan
            First line
            continues here.

            - one
              wrapped
            - two
              1. nested
            ---
            > quoted
            > more
        """.trimIndent()
        assertEquals(listOf(
            MdBlock.Heading(2, "Plan"),
            MdBlock.Paragraph("First line continues here."),
            MdBlock.Item("one wrapped", null, 0),
            MdBlock.Item("two", null, 0),
            MdBlock.Item("nested", "1.", 1),
            MdBlock.Rule,
            MdBlock.Quote("quoted more"),
        ), Markdown.parse(md))
    }

    @Test
    fun codeFenceKeepsItsTextVerbatim() {
        val md = "Run:\n```kotlin\nval x = 1\n\n  # not a heading\n```\nDone"
        assertEquals(listOf(MdBlock.Paragraph("Run:"), MdBlock.Code("kotlin", "val x = 1\n\n  # not a heading"),
            MdBlock.Paragraph("Done")), Markdown.parse(md))
        // Unclosed fence runs to the end instead of losing text.
        assertEquals(listOf(MdBlock.Code("", "a\nb")), Markdown.parse("```\na\nb"))
    }

    @Test
    fun tablesPadShortRowsAndUnescapePipes() {
        val md = "| File | Lines |\n|---|:--:|\n| a.kt | 10 |\n| b\\|c |\n\nafter"
        assertEquals(listOf(MdBlock.Table(listOf("File", "Lines"), listOf(listOf("a.kt", "10"), listOf("b|c", "")),
            listOf(MdAlign.None, MdAlign.Center)),
            MdBlock.Paragraph("after")), Markdown.parse(md))
    }

    @Test
    fun pipesWithoutASeparatorAreJustText() {
        assertEquals(listOf(MdBlock.Paragraph("a | b")), Markdown.parse("a | b"))
    }

    @Test
    fun inlineSpans() {
        assertEquals(listOf(MdSpan("Run "), MdSpan("cargo test", code = true), MdSpan(" "), MdSpan("now", bold = true),
            MdSpan(" or "), MdSpan("later", italic = true), MdSpan(": "), MdSpan("docs", link = "https://x.y")),
            Markdown.inline("Run `cargo test` **now** or *later*: [docs](https://x.y)"))
        assertEquals(listOf(MdSpan("snake_case_name and 2 * 3 * 4")), Markdown.inline("snake_case_name and 2 * 3 * 4"))
        assertEquals(listOf(MdSpan("**open")), Markdown.inline("**open"))
        assertEquals(listOf(MdSpan("a", bold = true), MdSpan("b", bold = true, code = true)), Markdown.inline("**a`b`**"))
    }
}
