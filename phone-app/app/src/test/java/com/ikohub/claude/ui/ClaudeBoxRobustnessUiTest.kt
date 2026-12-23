package com.ikohub.claude.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.ikohub.claude.CBoxEvent
import com.ikohub.claude.CBoxJson
import com.ikohub.claude.CBoxState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Recreation, accessibility basics, and payloads with null / missing fields. */
class ClaudeBoxRobustnessUiTest : CBoxUiTestBase() {

    private fun launchRestorable(): StateRestorationTester {
        val tester = StateRestorationTester(rule)
        tester.setContent { h.Content() }
        h.connect()
        idle()
        return tester
    }

    private fun twoTabs() {
        add(session("s1", "one"), assistant("a1", 1, "first chat"))
        add(session("s2", "two", created = 2.0), assistant("b1", 1, "second chat"))
    }

    @Test
    fun recreationKeepsTheSelectedTabTheDraftAndAnOpenAgentsSheet() {
        twoTabs()
        val tester = launchRestorable()
        selectTab("two")
        type("half typed")
        clickDesc("More")
        click("Agents")
        text("No agents in this chat yet").assertIsDisplayed()
        tester.emulateSavedInstanceStateRestore()
        idle()
        text("No agents in this chat yet").assertIsDisplayed()
        assertEquals("the sheet title", 1, count("Agents"))
    }

    @Test
    fun recreationKeepsTheSelectedTabAndTheDraft() {
        twoTabs()
        val tester = launchRestorable()
        selectTab("two")
        type("half typed")
        tester.emulateSavedInstanceStateRestore()
        idle()
        text("second chat").assertIsDisplayed()
        assertEquals("half typed", composer().editValue())
        assertTrue("the stream reconnects after recreation", fake.calls.count { it.startsWith("events") } >= 2)
    }

    @Test
    fun recreationKeepsTerminalMode() {
        twoTabs()
        val tester = launchRestorable()
        sessionMenu("Raw screen")
        text("TERMINAL session:s1").assertIsDisplayed()
        tester.emulateSavedInstanceStateRestore()
        idle()
        text("TERMINAL session:s1").assertIsDisplayed()
    }

    @Test
    fun terminalModeIsPerTabAndTargetsTheSession() {
        twoTabs()
        launch()
        sessionMenu("Raw screen")
        text("TERMINAL session:s1").assertIsDisplayed()
        assertEquals("the composer hides in terminal mode", 0, rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.SetText)).fetchSemanticsNodes().size)
        selectTab("two")
        text("second chat").assertIsDisplayed()
        selectTab("one")
        text("TERMINAL session:s1").assertIsDisplayed()
        clickDesc("Back to chat")
        text("first chat").assertIsDisplayed()
    }

    /** Clickable nodes whose only label is a symbol: TalkBack reads "plus", "midline horizontal ellipsis", … */
    private fun unlabeledSymbolButtons(): List<String> =
        rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick)).fetchSemanticsNodes().mapNotNull { n ->
            val label = n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty().trim()
            val desc = n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
            label.takeIf { desc.isEmpty() && it.isNotEmpty() && it.none(Char::isLetter) }
        }

    @Test
    fun textButtonsWithWordsNeedNoExtraLabel() {
        twoTabs()
        launch()
        // Words are fine as they are; the session button (1.9.0, was the tabs) is a Button; the ⋮ key is labelled.
        rule.onNodeWithContentDescription("More").assertExists()
        val tab = tab("one").fetchSemanticsNode()
        assertEquals(androidx.compose.ui.semantics.Role.Button, tab.config.getOrNull(SemanticsProperties.Role))
        val send = sendKey().fetchSemanticsNode()
        assertEquals(androidx.compose.ui.semantics.Role.Button, send.config.getOrNull(SemanticsProperties.Role))
    }

    @Test
    fun tabsTellTalkBackWhichIsSelectedAndTheirState() {
        twoTabs()
        launch()
        // 1.9.0: the session button says the open chat's state; the sessions screen's rows say which is open.
        assertEquals("idle", tab("one").fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))
        fun row(t: String) = sessionRow(t).fetchSemanticsNode().config
        openSessions()
        assertEquals(true, row("one").getOrNull(SemanticsProperties.Selected))
        assertEquals(false, row("two").getOrNull(SemanticsProperties.Selected))
        assertEquals("idle", row("one").getOrNull(SemanticsProperties.StateDescription))
        sessionRow("two").performClick(); idle()
        openSessions()
        assertEquals(true, row("two").getOrNull(SemanticsProperties.Selected))
        assertEquals(false, row("one").getOrNull(SemanticsProperties.Selected))
    }

    @Test
    fun symbolButtonsHaveContentDescriptions() {
        twoTabs()
        launch()
        assertEquals(emptyList<String>(), unlabeledSymbolButtons())
    }

    @Test
    fun nullAndMissingFieldsNeverCrashTheScreen() {
        val list = CBoxJson.sessionList("""{"sessions":[{"id":"s1"},
            {"id":"s2","title":null,"cwd":null,"state":"bogus","activity":null,
             "prompt":{"kind":null,"title":null,"options":[{},{"label":"orphan"},{"key":"1"}],"body":null,"revision":null}},
            {"title":"no id"},{"id":""},null,7],"cwds":null,"limits":null}""")
        list.sessions.forEach { fake.sessions[it.id] = it }
        val snap = CBoxJson.snapshot("""{"session":{"id":"s1","state":"working"},
            "messages":[{"id":"m1"},{"role":"user"},{"id":"m3","role":"user","text":null,"delivery":"weird","attachments":[{},{"id":"f"}]},
                        {"id":"m4","activity":[null,"📖 reading",3],"status":"streaming","error":""}],
            "tree":[{"id":"n1","turn":"m4","started":${wallNow() - 5}},{"id":"n2","parent":"n2","started":${wallNow() - 4}},{"parent":"n1"},{"id":"n3","parent":"ghost","type":null,"started":${wallNow() - 3}}]}""")
        fake.history["s1"] = snap.messages
        fake.trees["s1"] = snap.tree
        fake.history["s2"] = emptyList()
        launch()
        assertEquals(listOf("s1", "s2"), fake.sessions.keys.toList())
        // R1 1.1: the empty streaming reply shows its one readable tool line as a row (junk entries dropped).
        rule.onAllNodesWithContentDescription("Read", substring = true, useUnmergedTree = true).onFirst().assertExists()
        selectTab("Claude 2") // second session with no cwd/title
        // A prompt with junk options never draws a label-less option (no card here: the state isn't waiting).
        text("orphan").assertDoesNotExist()
        // Junk events are skipped by the decoder; decodable-but-sparse ones apply without crashing.
        listOfNotNull(
            CBoxJson.event("message", """{"sessionId":"s2","message":{"id":"x1"}}"""),
            CBoxJson.event("status", """{"sessionId":"s2","state":"waiting","prompt":null}"""),
            CBoxJson.event("tree", """{"sessionId":"s2","nodes":null}"""),
            CBoxJson.event("session", """{"session":{"id":"s9"}}"""),
            CBoxJson.event("status", """{"sessionId":"nope","state":"idle"}"""),
        ).forEachIndexed { i, e -> h.push(e, "j-$i") }
        idle()
        rule.onNode(isRoot()).assertExists()
    }

    @Test
    fun aRunningNodeWithoutStartedShowsNoAbsurdClock() {
        add(session("s1", "one", CBoxState.Working), assistant("a1", 1, "go"))
        fake.trees["s1"] = CBoxJson.snapshot("""{"session":{"id":"s1"},"tree":[{"id":"n1","type":"coder","state":"running","turn":"a1"}]}""").tree
        launch()
        val absurd = rule.onAllNodes(SemanticsMatcher("clock >= 1000h") { n ->
            Regex("""\d{4,}h""").containsMatchIn(n.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString().orEmpty())
        }, useUnmergedTree = true).fetchSemanticsNodes()
        val all = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription), useUnmergedTree = true)
            .fetchSemanticsNodes().map { it.config[SemanticsProperties.ContentDescription].joinToString() }
        assertTrue("tree row drawn: $all", all.any { it.startsWith("claude coder, running") })
        assertEquals(all.toString(), 0, absurd.size)
    }

    @Test
    fun aStatusForAnUnknownSessionRefetchesTheList() {
        add(session("s1", "one"), assistant("a1", 1, "hi"))
        launch()
        val lists = fake.calls.count { it.startsWith("sessions") }
        add(session("s7", "seven", created = 7.0))
        h.push(CBoxEvent.Status("s7", CBoxState.Working, null, null), "e-1")
        idle()
        assertTrue(fake.calls.count { it.startsWith("sessions") } > lists)
        openSessions()
        sessionRow("seven").performScrollTo().assertIsDisplayed()
    }
}
