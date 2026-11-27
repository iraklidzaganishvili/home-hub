package com.ikohub.claude

import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.6.4 K8: the "/" popup's rules, ported from reference app 0.10.1 the reference app's UI kit CBoxSlash.swift (incl. T6's fixes). */
class CBoxSlashTest {
    private val cmds = listOf(
        CBoxSlashCommand("model", "Set the AI model", menu = true),
        CBoxSlashCommand("compact", "Free up context", argumentHint = "<optional instructions>"),
        CBoxSlashCommand("clear", "Start a new session", argumentHint = "[name]"),
        CBoxSlashCommand("config", "Open settings", menu = true),
        CBoxSlashCommand("superpowers:brainstorming", "Explore ideas", source = "plugin-skill"),
        CBoxSlashCommand("code-review", "Review the current diff"),
        CBoxSlashCommand("deploy", "Ship the model to prod", source = "user"),
    )

    @Test
    fun queryOpensOnlyWhileACommandIsBeingTyped() {
        assertEquals("", CBoxSlash.query("/"))
        assertEquals("mo", CBoxSlash.query("/mo"))
        assertNull(CBoxSlash.query("/model sonnet"))
        assertNull(CBoxSlash.query("/model\n"))
        assertNull(CBoxSlash.query("//tmp"))
        assertNull(CBoxSlash.query("hi /mo"))
        assertNull(CBoxSlash.query(""))
    }

    @Test
    fun filterRanksPrefixThenWordThenContainsThenDescription() {
        assertEquals(cmds, CBoxSlash.filter(cmds, ""))
        assertEquals(listOf("compact", "config", "code-review"), CBoxSlash.filter(cmds, "co").map { it.name })
        assertEquals(listOf("superpowers:brainstorming"), CBoxSlash.filter(cmds, "brain").map { it.name })
        assertEquals(listOf("code-review"), CBoxSlash.filter(cmds, "REV").map { it.name })
        // Contains in the name before the description; 1-char queries skip descriptions.
        assertEquals(listOf("model", "deploy"), CBoxSlash.filter(cmds, "mod").map { it.name })
        assertEquals(listOf("model", "compact", "superpowers:brainstorming"), CBoxSlash.filter(cmds, "m").map { it.name })
        assertEquals(2, CBoxSlash.filter(cmds, "", limit = 2).size)
        assertTrue(CBoxSlash.filter(cmds, "zzz").isEmpty())
    }

    @Test
    fun tapSendsUnlessItNeedsAnArgumentAndInsertAlwaysInserts() {
        assertEquals(CBoxSlash.Action.Send("/model"), CBoxSlash.action(cmds[0]))
        assertEquals(CBoxSlash.Action.Insert("/compact "), CBoxSlash.action(cmds[1]))
        assertEquals(CBoxSlash.Action.Send("/clear"), CBoxSlash.action(cmds[2]), "[optional] still runs at once")
        assertEquals(CBoxSlash.Action.Insert("/model "), CBoxSlash.action(cmds[0], insert = true))
        assertEquals(listOf(null, "skill", "plugin", "project", "custom", "custom"),
            listOf("builtin", "skill", "plugin", "project", "user", "odd").map { CBoxSlashCommand("x", source = it).tag })
        assertEquals("/model, Set the AI model, opens a menu", CBoxSlash.speech(cmds[0]))
        assertEquals("/superpowers:brainstorming, Explore ideas, skill", CBoxSlash.speech(cmds[4]))
    }

    private fun assertEquals(expected: Any?, actual: Any?, message: String) = org.junit.Assert.assertEquals(message, expected, actual)

    @Test
    fun namesAndSentCommands() {
        assertTrue(CBoxSlash.isName("superpowers:brainstorming"))
        assertFalse(CBoxSlash.isName("1x"))
        assertFalse(CBoxSlash.isName("tmp/x"))
        assertFalse(CBoxSlash.isName("é"))
        assertFalse(CBoxSlash.isName("a".repeat(81)))
        assertEquals("model", CBoxSlash.commandName("  /model sonnet "))
        assertNull(CBoxSlash.commandName("/tmp/x broke"))
        assertNull(CBoxSlash.commandName("/model\nmore"))
        assertNull(CBoxSlash.commandName("/ model"))
        assertNull(CBoxSlash.commandName("model"))
    }

    @Test
    fun onlyAKnownMenuCommandArmsTheSheet() {
        assertTrue(CBoxSlash.armsMenu("/model", cmds))
        assertTrue(CBoxSlash.armsMenu("/Config theme=dark", cmds))
        // T6: paths, /compact, custom or unknown commands never arm it (an unrelated prompt can't become the sheet).
        assertFalse(CBoxSlash.armsMenu("/tmp/model broke", cmds))
        assertFalse(CBoxSlash.armsMenu("/compact", cmds))
        assertFalse(CBoxSlash.armsMenu("/deploy", cmds))
        assertFalse(CBoxSlash.armsMenu("/nope", cmds))
        assertFalse(CBoxSlash.armsMenu("/model", emptyList()))
        assertFalse(CBoxSlash.armsMenu("use /model", cmds))
    }

    @Test
    fun cacheKeepsStaleListsAndDropsTheOldestPast32() {
        var c = CBoxSlashCache(ttl = 120.0)
        assertNull(c.list("s"))
        assertFalse(c.isFresh("s", 0.0))
        c = c.put("s", cmds, now = 100.0)
        assertTrue(c.isFresh("s", 219.0))
        assertFalse(c.isFresh("s", 220.0))
        assertEquals(cmds, c.list("s"))
        for (i in 0 until 32) c = c.put("x$i", emptyList(), now = 200.0 + i)
        assertNull("the oldest went", c.list("s"))
        assertEquals(emptyList<CBoxSlashCommand>(), c.list("x31"))
    }

    private fun waiting(options: Int, state: CBoxState = CBoxState.Waiting) = CBoxSession("s1", state = state,
        prompt = CBoxPrompt(CBoxPrompt.Kind.Menu, "Select model", options = (1..options).map { CBoxOption("$it", "Option $it") }))

    @Test
    fun armWindowBrieflyAndWhatTheSheetShows() {
        var a = CBoxSlashMenuArm()
        assertFalse(a.isArmed("s1", 0.0))
        a = a.arm("s1", 10.0)
        assertTrue(a.isArmed("s1", 100.0))
        assertFalse(a.isArmed("s1", 100.1))
        a = a.armBriefly("s1", 200.0)
        assertTrue(a.isArmed("s1", 206.0))
        assertFalse(a.isArmed("s1", 206.1))
        assertTrue(a.armBriefly("s1", 0.0).shouldPresent(waiting(2), 1.0))
        assertFalse("option-less menus are the raw screen's", a.armBriefly("s1", 0.0).shouldPresent(waiting(0), 1.0))
        assertFalse(a.armBriefly("s1", 0.0).disarm("s1").shouldPresent(waiting(2), 1.0))
        assertFalse(CBoxSlashMenuArm.showsSheet(waiting(2, CBoxState.Working)))
        assertFalse(CBoxSlashMenuArm.showsSheet(CBoxSession("s1", state = CBoxState.Waiting)))
    }

    @Test
    fun cancelOnlyWhileThePromptIsOpenAndNoPickIsInFlight() {
        assertTrue(CBoxSlashMenuArm.canCancel(waiting(2), picking = false))
        assertTrue("an option-less prompt is still open", CBoxSlashMenuArm.canCancel(waiting(0), picking = false))
        assertFalse(CBoxSlashMenuArm.canCancel(waiting(2), picking = true))
        assertFalse(CBoxSlashMenuArm.canCancel(waiting(2, CBoxState.Working), picking = false))
        assertFalse(CBoxSlashMenuArm.canCancel(CBoxSession("s1", state = CBoxState.Waiting), picking = false))
        assertFalse(CBoxSlashMenuArm.canCancel(null, picking = false))
    }

    @Test
    fun wireListIsLenientAndDropsNamesTheSendPathWouldNotType() {
        val l = CBoxSlashList.parse("""{"commands": [
            {"name": "model", "description": "Set", "source": "builtin", "argument_hint": null, "menu": true},
            {"name": "add-dir", "argument_hint": "<path>"},
            {"name": "tmp/x"}, {"description": "no name"}, 7, {"name": 3},
            {"name": "camel", "argumentHint": "[x]"}
        ], "cwd": "C:\\Users\\User", "cached_at": 1700000000.5}""")
        assertEquals(listOf("model", "add-dir", "camel"), l.commands.map { it.name })
        assertTrue(l.commands[0].menu)
        assertTrue(l.commands[1].needsArgument)
        assertEquals("builtin", l.commands[1].source)
        assertEquals("[x]", l.commands[2].argumentHint)
        assertEquals("C:\\Users\\User", l.cwd)
        assertEquals(1700000000.5, l.cachedAt!!, 0.0)
        assertTrue(CBoxSlashList.parse("{}").commands.isEmpty())
    }

    @Test
    fun composerReasonFollowsTheReferenceAppGate() {
        val s = CBoxSession("s1")
        assertNull(composerReason(s, null))
        assertNull("a send in flight shows on the key", composerReason(s, "Sending…"))
        assertEquals("Continues in Discord", composerReason(s.copy(handedOff = true), "Continues in Discord"))
        assertEquals("Claude is starting…", composerReason(s.copy(state = CBoxState.Starting), null))
        assertEquals("Answer the prompt above first", composerReason(waiting(2), null))
        assertEquals("Claude is waiting — answer its card above", composerReason(s.copy(state = CBoxState.Waiting), null))
        assertEquals("Claude didn't stop. Retry close", composerReason(s.copy(state = CBoxState.Closing, closeError = "x"), null))
        assertEquals("Closing on the PC…", composerReason(s.copy(state = CBoxState.Closing), null))
        assertEquals("Archived — reopen it from History", composerReason(s.copy(state = CBoxState.Archived), null))
        assertNull("stopped: a message resumes it", composerReason(s.copy(state = CBoxState.Stopped), null))
        assertEquals("the model's own gate otherwise", "Answer Claude's question first",
            composerReason(waiting(2, CBoxState.Working), "Answer Claude's question first"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun storeLoadsOnceWhileFreshRetriesOnForceAndReportsCancelFailures() = runTest {
        var t = 0.0
        val calls = mutableListOf<String>()
        var fail = false
        val errors = mutableListOf<String>()
        val store = CBoxSlashStore({ id, fresh -> calls += "$id $fresh"; if (fail) throw IOException("down"); CBoxSlashList(cmds) },
            { id -> calls += "esc $id"; if (fail) throw IOException("down") }, CoroutineScope(coroutineContext + StandardTestDispatcher(testScheduler)), { t }) { errors += it }
        store.load("s1")
        testScheduler.advanceUntilIdle()
        assertEquals(cmds, store.commands("s1"))
        store.load("s1")
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("s1 false"), calls)
        t = 121.0
        fail = true
        store.load("s1")
        testScheduler.advanceUntilIdle()
        assertEquals("a stale list stays on screen", cmds, store.commands("s1"))
        assertTrue("s1" in store.state.value.failed)
        fail = false
        store.load("s1", force = true)
        testScheduler.advanceUntilIdle()
        assertEquals("s1 true", calls.last())
        assertFalse("s1" in store.state.value.failed)
        assertFalse("s1" in store.state.value.loading)
        assertTrue(store.cancelMenu("s1"))
        fail = true
        assertFalse(store.cancelMenu("s1"))
        assertEquals(listOf("Couldn't close the menu"), errors)
        store.arm("s1")
        assertTrue(store.shouldPresent(waiting(2)))
        store.disarm("s1")
        assertFalse(store.shouldPresent(waiting(2)))
    }
}
