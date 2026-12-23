package com.ikohub.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class VocabTest {
    @Test
    fun joinsLikeDictate() {
        // dictate's vocab_prompt: comments and blank lines dropped, trimmed, ", " between terms, "." at the end
        assertEquals("Claude, Claude Code, word list.", Vocab.join("# words\nClaude\n  Claude Code \n\nword list\n"))
        assertEquals("", Vocab.join("# only a comment\n\n"))
    }

    @Test
    fun fixesWholeWordsInAnyCase() {
        val rules = Vocab.parseFixes("# words\nclod => Claude\n\nsuper shift WSD => super shift WASD\nN8N => n8n\n")
        assertEquals("Claude runs, Claude. Press super shift WASD, n8n.", Vocab.applyFixes("clod runs, Clod. Press Super Shift WSD, N8N.", rules))
        assertEquals("clodhopper stays", Vocab.applyFixes("clodhopper stays", rules))
    }

    @Test
    fun shippedFixesParse() {
        val rules = Vocab.parseFixes(java.io.File("src/main/assets/whisper/fixes.txt").readText())
        assertEquals("Claude sessions, all docs updated", Vocab.applyFixes("clot sessions, all dogs updated", rules))
    }
}
