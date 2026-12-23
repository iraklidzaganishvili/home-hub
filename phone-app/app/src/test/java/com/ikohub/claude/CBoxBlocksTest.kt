package com.ikohub.claude

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** R2: pc-agent's `blocks` wire (blocks-contract.md) decoded leniently, and the old wire falling back to R1. */
class CBoxBlocksTest {
    private val example = """
        { "id": "a1", "chatId": "c", "seq": 2, "role": "assistant", "status": "streaming",
          "text": "Running both.\n\nOne failed.",
          "activity": ["💻 Show status", "💻 cargo test", "📖 reading x.rs"],
          "blocks": [
            {"kind": "thinking", "secs": 8},
            {"kind": "text", "text": "Running both."},
            {"kind": "tool", "id": "toolu_A", "name": "PowerShell", "label": "PowerShell", "summary": "git status --short",
             "desc": "Show status", "status": "ok", "output_preview": [" M a.rs", "?? b.rs"], "output_lines": 2},
            {"kind": "tool", "id": "toolu_B", "name": "Bash", "label": "Bash", "summary": "cargo test", "status": "error",
             "error_line": "Exit code 101", "output_preview": ["Exit code 101", "error[E0308]: mismatched types", "  --> src/x.rs:3:5"],
             "output_lines": 5},
            {"kind": "hologram", "text": "from a newer agent"},
            {"kind": "text", "text": "One failed."},
            {"kind": "tool", "id": "toolu_C", "name": "Read", "label": "Read", "summary": "~\\p\\x.rs", "status": "running"}
          ],
          "model": "claude-opus-5-5", "error": null, "created": 1795255200.0 }
    """.trimIndent()

    private fun msg(raw: String) = CBoxJson.message(JSONObject(raw))!!

    @Test fun decodesTheContractExampleInOrderAndSkipsUnknownKinds() {
        val m = msg(example)
        assertEquals(listOf("thinking", "text", "tool", "tool", "text", "tool"), m.blocks.map {
            when (it) { is CBoxBlock.Thinking -> "thinking"; is CBoxBlock.Text -> "text"; is CBoxBlock.Tool -> "tool"; else -> "other" }
        })
        val b = m.blocks[3] as CBoxBlock.Tool
        assertEquals("toolu_B", b.id)
        assertEquals(CBoxBlock.ToolStatus.Error, b.status)
        assertEquals("Exit code 101", b.errorLine)
        assertEquals(3, b.preview.size)
        assertEquals(5, b.outputLines)
        assertEquals("Show status", (m.blocks[2] as CBoxBlock.Tool).desc)
        assertEquals(8, (m.blocks[0] as CBoxBlock.Thinking).secs)
        // The flat fields stay for Copy / Share and for the fallback.
        assertEquals(3, m.activity.size)
        assertNull(m.workedSecs)
    }

    @Test fun oldAgentHasNoBlocksSoTheTurnFallsBackToActivity() {
        val m = msg("""{"id":"a","role":"assistant","text":"hi","activity":["💻 ls"]}""")
        assertTrue(m.blocks.isEmpty())
        assertEquals(listOf("💻 ls"), m.activity)
        // A PC chat's nulls.
        val pc = msg("""{"id":"b","role":"assistant","text":null,"activity":null,"blocks":null,"worked_secs":null}""")
        assertTrue(pc.blocks.isEmpty() && pc.activity.isEmpty() && pc.text.isEmpty())
    }

    @Test fun missingFieldsDefaultAndBadRowsAreSkipped() {
        val m = msg("""{"id":"a","role":"assistant","worked_secs":135,"blocks":[
            {"kind":"tool"}, {"kind":"text"}, {"kind":"text","text":"  "}, 7, null, {"no":"kind"},
            {"kind":"tool","id":"t1","status":"queued","diff":{"hunks":[{"lines":[]}, {"old_start":3,"new_start":3,"lines":["-a","+b"]}]}},
            {"kind":"compacted","tokens":258823,"trigger":"auto"}, {"kind":"recap","text":"You wanted X."}, {"kind":"elided","tools":12},
            {"kind":"note","text":"⌘ /model sonnet"}, {"kind":"thinking"}]}""")
        assertEquals(135L, m.workedSecs)
        val tools = m.blocks.filterIsInstance<CBoxBlock.Tool>()
        assertEquals(2, tools.size)
        assertEquals("", tools[0].id)
        // An unknown status never reads as running.
        assertEquals(CBoxBlock.ToolStatus.Ok, tools[1].status)
        assertEquals(1, tools[1].diff!!.hunks.size)
        assertEquals(CBoxBlock.Compacted(258823, "auto"), m.blocks.first { it is CBoxBlock.Compacted })
        assertEquals(CBoxBlock.Elided(12), m.blocks.first { it is CBoxBlock.Elided })
        assertNull((m.blocks.last() as CBoxBlock.Thinking).secs)
    }

    @Test fun piecesKeepRunOrderAndGroupStepsBetweenTexts() {
        val m = msg(example)
        val p = CBoxBlocks.pieces(m.blocks, streaming = true, state = CBoxState.Working)
        assertEquals(listOf("Steps", "Text", "Steps", "Text", "Steps"), p.map { it::class.simpleName })
        val mid = (p[2] as TurnPiece.Steps).steps.map { (it as Step.Tool).row }
        assertEquals(listOf("PowerShell", "Bash"), mid.map { it.name })
        assertEquals(ToolRow.Status.Failed, mid[1].status)
        assertEquals(ToolRow.Kind.Command, mid[1].kind)
        val read = ((p[4] as TurnPiece.Steps).steps.single() as Step.Tool).row
        assertEquals(ToolRow.Status.Running, read.status)
        assertEquals(ToolRow.Kind.Path, read.kind)
        // Keys follow the first call of a run, so a re-sent message keeps each run's open / closed state.
        assertEquals("s:toolu_A", p[2].key)
    }

    @Test fun aRunningCallIsOnlyLiveWhileTheReplyStreamsAndTheChatWorks() {
        val r = CBoxBlock.ToolStatus.Running
        assertEquals(ToolRow.Status.Running, CBoxBlocks.status(r, true, CBoxState.Working))
        assertEquals(ToolRow.Status.Waiting, CBoxBlocks.status(r, true, CBoxState.Waiting))
        assertEquals(ToolRow.Status.Unknown, CBoxBlocks.status(r, true, null))
        assertEquals(ToolRow.Status.Stopped, CBoxBlocks.status(r, false, CBoxState.Working))
        assertEquals(ToolRow.Status.Stopped, CBoxBlocks.status(CBoxBlock.ToolStatus.Stopped, true, CBoxState.Working))
    }

    @Test fun aFoldedTurnSaysWhatFailed() {
        val m = msg(example).copy(status = CBoxMessage.Status.Done)
        val p = CBoxBlocks.pieces(m.blocks, streaming = false, state = CBoxState.Idle)
        assertEquals("3 steps · 1 failed · PowerShell · Bash · Read", CBoxBlocks.foldSummary(p))
        val onlyThought = CBoxBlocks.pieces(listOf(CBoxBlock.Thinking(8), CBoxBlock.Text("x")), false, null)
        assertEquals("Thought for 8s", CBoxBlocks.foldSummary(onlyThought))
    }

    @Test fun openByDefaultOnlyForErrorsAndARunningToolWithOutput() {
        assertTrue(CBoxToolRows.openByDefault(ToolRow("Bash", status = ToolRow.Status.Failed)))
        assertTrue(CBoxToolRows.openByDefault(ToolRow("Bash", status = ToolRow.Status.Running, preview = listOf("x"))))
        assertFalse(CBoxToolRows.openByDefault(ToolRow("Bash", status = ToolRow.Status.Running)))
        assertFalse(CBoxToolRows.openByDefault(ToolRow("Bash", preview = listOf("x"))))
    }

    @Test fun markersInWords() {
        assertEquals("Worked for 2m 15s", CBoxBlocks.workedText(135))
        assertEquals("Worked for 45s", CBoxBlocks.workedText(45))
        assertEquals("Worked for 1h 05m", CBoxBlocks.workedText(3900))
        assertEquals("Conversation compacted (259k tokens)", CBoxBlocks.compactedText(258823))
        assertEquals("Conversation compacted", CBoxBlocks.compactedText(null))
        val m = CBoxMessage("a", workedSecs = 125, model = "opus")
        assertEquals("Worked for 2m 05s · opus", messageMeta(m))
    }

    @Test fun diffLinesNumberLikeClaudeCode() {
        val rows = CBoxBlocks.numbered(listOf(CBoxHunk(76, 76, listOf("   }", "-  if (ok) {", "+  # flush", "+  if (dead) {", "   x")),
            CBoxHunk(120, 121, listOf("+y"))))
        assertEquals(listOf(76, 77, 77, 78, 79, null, 121), rows.map { it?.first })
    }

    @Test fun fullKeyOnlyWhenThereIsMore() {
        assertNull(fullKey(ToolRow("Bash", id = "t", preview = listOf("a", "b"), outputLines = 2)))
        assertEquals("Show full output · 40 lines", fullKey(ToolRow("Bash", id = "t", preview = listOf("a"), outputLines = 40)))
        assertNull(fullKey(ToolRow("Bash", id = "", outputLines = 40)))
        assertNull(fullKey(ToolRow("Bash", id = "t", status = ToolRow.Status.Running, outputLines = 40)))
        val d = CBoxDiff(1, 1, listOf(CBoxHunk(1, 1, listOf("-a", "+b"))))
        assertNull(fullKey(ToolRow("Edit", id = "t", diff = d)))
        assertEquals("Show full diff", fullKey(ToolRow("Edit", id = "t", diff = d.copy(truncated = true))))
    }

    @Test fun toolDetailRoute() {
        val d = CBoxJson.toolDetail("""{"id":"toolu_Q","name":"PowerShell","label":"PowerShell","summary":"Get-Date",
            "input":{"command":"Get-Date"},"status":"ok","output":"Monday","output_truncated":false,"output_lines":1,"images":0}""")
        assertEquals("Monday", d.output)
        assertEquals(1, d.outputLines)
        assertTrue(d.input.contains("Get-Date"))
        val url = CBoxHttp(com.ikohub.HubConfig("https://g.example", "https://pc.example", "t")).toolRequest("pc-1", "toolu_Q").url
        assertTrue(url.encodedPath, url.encodedPath.endsWith("/cbox/sessions/pc-1/tools/toolu_Q"))
        assertEquals("1", url.queryParameter("computer"))
    }

    @Test fun commandsBreakOnlyAtSpacesAndSlashes() {
        val s = CBoxToolRows.commandBreaks("cd android && ./gradlew --offline")
        val glue = s.filter { it == '⁠' }.length
        assertTrue(glue > 0)
        assertEquals("cd android && ./gradlew --offline", s.filterNot { it == '⁠' || it == '​' })
        // `./gradlew` stays one word; a real folder may end a line.
        assertTrue(s, s.contains(".⁠/⁠g"))
        assertTrue(CBoxToolRows.commandBreaks("ls android/app/src").contains("/​app"))
    }

    @Test fun aTokenTooLongForTheLinePartsBetweenNamesAShortOneStaysWhole() {
        val long = CBoxToolRows.commandBreaks("gradlew --tests 'com.ikohub.claude.CBoxWireTest'")
        assertTrue(long.contains(".​claude"))
        assertTrue(long.contains(".​CBoxWireTest"))
        assertEquals("gradlew --tests 'com.ikohub.claude.CBoxWireTest'", long.filterNot { it == '⁠' || it == '​' })
        assertFalse(CBoxToolRows.commandBreaks("echo 'v1.9.7 done'").contains('​' + "9"))
        assertFalse(CBoxToolRows.commandBreaks("git commit -m 'fix.grades'").contains(".​"))
    }

    @Test fun aQuestionDoesNotRepeatItsHeading() {
        val q = CBoxPrompt(CBoxPrompt.Kind.Question, "How should tool activity show?",
            lines = listOf("☐ Tool activity", "", "How should tool activity show?"),
            options = listOf(CBoxOption("1", "Inline")))
        assertTrue(promptWellLines(q).isEmpty())
    }
}
