package com.ikohub.claude

import org.junit.Assert.assertEquals
import org.junit.Test

/** R1 1.1: pc-agent's activity strings (transcript.rs `tool_activity`) → tool rows; a wrong split would mis-draw silently. */
class CBoxToolRowsTest {
    private fun p(line: String) = CBoxToolRows.parse(line).let { Triple(it.name, it.arg, it.kind) }

    @Test
    fun pcAgentLinesBecomeNameAndArgument() {
        assertEquals(Triple("Bash", "./gradlew :app:testDebugUnitTest", ToolRow.Kind.Command), p("💻 ./gradlew :app:testDebugUnitTest"))
        assertEquals(Triple("Read", "CBoxViews.kt", ToolRow.Kind.Path), p("📖 reading CBoxViews.kt"))
        assertEquals(Triple("Edit", "CBoxViews.kt", ToolRow.Kind.Path), p("✏️ editing CBoxViews.kt"))
        assertEquals(Triple("Write", "CBoxToolRows.kt", ToolRow.Kind.Path), p("✏️ writing CBoxToolRows.kt"))
        assertEquals("Search" to "`m\\.activity`", p("🔎 searching `m\\.activity`").let { it.first to it.second })
        assertEquals("Web" to "developer.android.com/compose", p("🌐 opening developer.android.com/compose").let { it.first to it.second })
        assertEquals("Web" to "compose text overflow", p("🌐 searching the web: compose text overflow").let { it.first to it.second })
        assertEquals("Agent" to "find where activity is dropped", p("🤖 agent: find where activity is dropped").let { it.first to it.second })
        assertEquals("Library" to "read projects/home-hub.md", p("📚 reading doc projects/home-hub.md").let { it.first to it.second })
        assertEquals("Library" to "search", p("📚 searching docs").let { it.first to it.second })
    }

    @Test
    fun ikosRealToolsGetNamesNotEmoji() {
        assertEquals("Library" to "edit_doc", p("🔌 plugin_context_context: edit_doc").let { it.first to it.second })
        assertEquals("Browser" to "navigate", p("🔌 playwright-chrome: browser_navigate").let { it.first to it.second })
        assertEquals("Browser" to "take screenshot", p("🔌 plugin_playwright_playwright: browser_take_screenshot").let { it.first to it.second })
        assertEquals("MCP" to "context7 · query-docs", p("🔌 plugin_context7_context7: query-docs").let { it.first to it.second })
        assertEquals(Triple("PowerShell", "", ToolRow.Kind.Command), p("⚙️ PowerShell"))
        assertEquals("Skill" to "", p("⚙️ Skill").let { it.first to it.second })
        assertEquals(Triple("/model", "opus", ToolRow.Kind.Command), p("⌘ /model opus"))
        assertEquals("/compact" to "", p("⌘ /compact").let { it.first to it.second })
    }

    @Test
    fun oddInputNeverLosesItsWords() {
        assertEquals("Tool" to "", p("   ").let { it.first to it.second })
        assertEquals("Tool" to "something new", p("something new").let { it.first to it.second })
        assertEquals("Bash" to "git fetch origin", p("\$ git fetch origin").let { it.first to it.second })
        assertEquals("Bash" to "npm test", p("Bash(npm test)").let { it.first to it.second })
        // The variation selector after ✏ / ⚙ may be missing.
        assertEquals("Edit" to "a.kt", p("✏ editing a.kt").let { it.first to it.second })
        assertEquals("TodoWrite" to "", p("⚙ TodoWrite").let { it.first to it.second })
    }

    @Test
    fun onlyTheLastRowOfALiveReplyRuns() {
        val lines = listOf("📖 reading a.kt", "", "💻 ./gradlew test")
        val live = CBoxToolRows.rows(lines, streaming = true, state = CBoxState.Working)
        assertEquals(listOf(ToolRow.Status.Done, ToolRow.Status.Running), live.map { it.status })
        assertEquals(ToolRow.Status.Waiting, CBoxToolRows.rows(lines, true, CBoxState.Waiting).last().status)
        assertEquals(listOf(ToolRow.Status.Done, ToolRow.Status.Done), CBoxToolRows.rows(lines, false, CBoxState.Working).map { it.status })
        assertEquals(emptyList<ToolRow>(), CBoxToolRows.rows(emptyList(), true, null))
        assertEquals(ToolRow.Status.Unknown, CBoxToolRows.rows(lines, true, null).last().status)
    }

    @Test
    fun summaryCountsTheMostUsedNames() {
        val rows = listOf("💻 a", "✏️ editing x", "💻 b", "📖 reading y", "✏️ editing z", "💻 c", "📖 reading w").map(CBoxToolRows::parse)
        assertEquals("7 steps · 3 Bash · 2 Edit · 2 Read", CBoxToolRows.summary(rows))
        assertEquals("1 step · Read", CBoxToolRows.summary(rows.takeLast(1)))
        val many = listOf("💻 a", "📖 reading b", "🔎 searching c", "🤖 agent: d", "⚙️ Skill").map(CBoxToolRows::parse)
        assertEquals("5 steps · Bash · Read · Search · Agent · …", CBoxToolRows.summary(many))
    }
}
