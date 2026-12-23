package com.ikohub.claude.ui

import com.ikohub.claude.CBoxEvent
import com.ikohub.claude.CBoxMessage
import com.ikohub.claude.CBoxState
import com.ikohub.claude.TurnCounts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** While a reply streams only that reply recomposes: neither a chunk nor the 1 s clock may touch the turns above it. */
class ClaudeBoxStreamCountUiTest : CBoxUiTestBase() {
    @Test
    fun onlyTheStreamingReplyRecomposes() {
        val old = (1..4).flatMap { listOf(user("u$it", it * 2, "question $it"), assistant("a$it", it * 2 + 1, "answer $it")) }
        add(session("s1", "one", CBoxState.Working), *old.toTypedArray(), user("u9", 20, "go"),
            assistant("live", 21, "word").copy(status = CBoxMessage.Status.Streaming))
        launch()
        TurnCounts.on = true
        TurnCounts.seen.clear()
        try {
            repeat(20) { i ->
                h.push(CBoxEvent.Message("s1", assistant("live", 21, "word " + "more ".repeat(i + 1)).copy(status = CBoxMessage.Status.Streaming)), "e-$i")
                idle()
            }
            val chunks = TurnCounts.seen.toMap()
            TurnCounts.seen.clear()
            rule.mainClock.advanceTimeBy(5_000); idle()
            val ticks = TurnCounts.seen.toMap()
            println("RECOMPOSE 20 chunks: $chunks; 5 s of clock: $ticks")
            assertEquals("turns above the streaming one", emptyMap<String, Int>(), chunks.filterKeys { it != "live" })
            assertTrue("the streaming reply follows its chunks", (chunks["live"] ?: 0) in 1..40)
            assertEquals("the clock recomposes no turn", emptyMap<String, Int>(), ticks)
        } finally { TurnCounts.on = false }
    }
}
