package com.ikohub.claude

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** 1.9.0 follow-ups for computer sessions: running chats only, ended-on-PC, pc- write errors, slash, ordering. */
class CBoxComputerFollowUpTest {
    private fun pc(id: String, state: CBoxState = CBoxState.Idle, last: Double = 1.0, cwd: String = "C:\\Users\\User\\proj\\$id") =
        CBoxSession(id, title = id, cwd = cwd, created = 1.0, lastActive = last, state = state, source = CBoxSource.Computer)
    private fun phone(id: String, state: CBoxState = CBoxState.Idle, last: Double = 1.0) =
        CBoxSession(id, title = id, cwd = "C:\\x\\$id", created = 1.0, lastActive = last, state = state)
    private fun msg(id: String, seq: Int) = CBoxMessage(id, seq, CBoxMessage.Role.Assistant, "t$seq", status = CBoxMessage.Status.Done)

    // ---- 1. running now only ----

    @Test
    fun theComputerSectionListsOnlyLiveComputerSessions() {
        val (phones, computers) = cboxSplitSessions(listOf(phone("s1"), pc("pc-a"), pc("pc-b", CBoxState.Stopped),
            pc("pc-c", CBoxState.Archived), pc("pc-d", CBoxState.Working)))
        assertEquals(listOf("s1"), phones.map { it.id })
        assertEquals(setOf("pc-a", "pc-d"), computers.map { it.id }.toSet())
    }

    @Test
    fun aStoppedPhoneSessionStaysListed() {
        val (phones, _) = cboxSplitSessions(listOf(phone("s1", CBoxState.Stopped)))
        assertEquals(listOf("s1"), phones.map { it.id })
    }

    @Test
    fun computerSessionsNeverAppearInHistory() {
        val st = CBoxStore().apply(CBoxSessionList(listOf(phone("s1", CBoxState.Stopped), pc("pc-a", CBoxState.Stopped))), 0.0)
        assertEquals(listOf("s1"), st.history.map { it.id })
    }

    @Test
    fun anEndedComputerSessionLeavesTheTabsUnlessItIsTheOpenOne() {
        val st = CBoxStore().apply(CBoxSessionList(listOf(phone("s1"), pc("pc-a", CBoxState.Stopped))), 0.0)
        assertEquals(listOf("s1"), ClaudeBoxUi(store = st).tabs.map { (it as CBoxTab.Claude).sessionId })
        val open = ClaudeBoxUi(store = st, selected = CBoxTab.Claude("pc-a").key)
        assertEquals("pc-a", (open.current as CBoxTab.Claude).sessionId)
    }

    @Test
    fun aStoppedEventDropsAClosedComputerChatFromTheStore() {
        var st = CBoxStore().apply(CBoxSessionList(listOf(phone("s1"), pc("pc-a"))), 0.0)
        st = st.apply(CBoxStreamItem("1", CBoxEvent.Session(pc("pc-a", CBoxState.Stopped))), 0.0).store
        // Kept in the store until the next list (the open chat may be showing it), but out of every list view.
        assertFalse(st.tabs.any { it.id == "pc-a" && !it.isEndedComputer })
        st = st.apply(CBoxSessionList(listOf(phone("s1"))), 0.0)
        assertFalse("pc-a" in st.sessions)
    }

    // ---- 2. the open chat ended on the PC ----

    @Test
    fun theOpenComputerChatSurvivesLeavingTheListAsStopped() {
        var st = CBoxStore().apply(CBoxSessionList(listOf(phone("s1"), pc("pc-a", CBoxState.Working))), 0.0)
        st = st.apply(CBoxSnapshot(pc("pc-a", CBoxState.Working), listOf(msg("m1", 1), msg("m2", 2))), 0.0)
        val kept = st.apply(CBoxSessionList(listOf(phone("s1"))), 0.0, keep = "pc-a")
        assertEquals(CBoxState.Stopped, kept.sessions.getValue("pc-a").state)
        assertTrue(kept.sessions.getValue("pc-a").isEndedComputer)
        assertEquals(listOf("m1", "m2"), kept.messages("pc-a").map { it.id })
        assertTrue(kept.isLoaded("pc-a"))
        // keep never resurrects a phone session.
        val ph = st.apply(CBoxSessionList(listOf(pc("pc-a", CBoxState.Working))), 0.0, keep = "s1")
        assertFalse("s1" in ph.sessions)
    }

    @Test
    fun theModelKeepsTheOpenEndedComputerChatThenMovesOnWhenTheSessionsScreenOpens() = runBlocking {
        val fake = FakeSvc()
        fake.list = listOf(phone("s1", last = 5.0), pc("pc-a", CBoxState.Working))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val model = ClaudeBoxModel(fake, scope) { 100.0 }
            model.refresh()
            model.select(CBoxTab.Claude("pc-a").key)
            waitFor { model.ui.value.store.isLoaded("pc-a") }
            fake.list = listOf(phone("s1", last = 5.0))
            model.refresh()
            val ui = model.ui.value
            assertEquals("pc-a", (ui.current as CBoxTab.Claude).sessionId)
            assertTrue(ui.store.sessions.getValue("pc-a").isEndedComputer)
            model.sessionsOpened()
            val after = model.ui.value
            assertEquals("s1", (after.current as CBoxTab.Claude).sessionId)
            assertFalse("pc-a" in after.store.sessions)
        } finally { scope.cancel() }
    }

    @Test
    fun anEndedComputerChatCantSend() {
        val ui = ClaudeBoxUi()
        assertEquals(CHAT_ENDED_ON_PC, ui.sendBlock(pc("pc-a", CBoxState.Stopped)))
    }

    // ---- 3. pc- write errors ----

    @Test
    fun pcWriteErrorsReadNaturally() {
        assertEquals("Someone is typing on the PC — try again in a moment", cboxError(409, """{"error":"pc_draft"}"""))
        // Review P2: the 1.9.0 agent can send to PC chats; this code now only means its kill switch is off.
        assertEquals(PC_SEND_OFF, cboxError(409, """{"error":"computer_send_not_ready"}"""))
        // 1.9.0 PC-chat send refusals get plain words, never the raw code
        for (code in listOf("maybe_sent", "pc_busy", "tab_changed", "pane_gone", "box_unclear", "prompt_changed",
                "computer_idle", "not_waiting", "computer_read_only", "computer_not_supported", "bad_text")) {
            val text = cboxError(409, """{"error":"$code"}""")
            assertNotNull(code, text)
            assertFalse(code, text!!.contains("_"))
        }
        assertEquals("Message too long for a chat on the PC (10,000 characters max).", cboxError(413, """{"error":"too_large"}"""))
        assertEquals("Message too long (64 KiB max).", cboxError(413, null))
        assertFalse(PC_SEND_OFF.contains("update", ignoreCase = true))
    }

    /** Review P3: with nothing selected, a phone chat opens, not the long-running PC chat that happens to be the oldest tab. */
    @Test
    fun theDefaultChatIsAPhoneChat() {
        val list = CBoxSessionList(listOf(pc("pc-old").copy(created = 0.5), phone("s1"), phone("s2").copy(created = 2.0)))
        val ui = ClaudeBoxUi(store = CBoxStore().apply(list, 0.0))
        assertEquals("s1", ui.current?.sessionId)
        val onlyPc = ClaudeBoxUi(store = CBoxStore().apply(CBoxSessionList(listOf(pc("pc-old"))), 0.0))
        assertEquals("no phone chat: the PC chat", "pc-old", onlyPc.current?.sessionId)
    }

    @Test
    fun theComputerSendSwitchComesFromTheListAndBlocksOnlyPcChats() {
        val on = CBoxJson.sessionList("""{"sessions":[]}""")
        assertTrue("absent (older agent) = allowed", on.computerSend)
        val off = CBoxJson.sessionList("""{"sessions":[],"computer_send":false}""")
        assertFalse(off.computerSend)
        val ui = ClaudeBoxUi(store = CBoxStore().apply(off, 0.0))
        assertEquals(PC_SEND_OFF, ui.sendBlock(pc("pc-a", CBoxState.Idle)))
        assertNull("phone chats unaffected", ui.sendBlock(CBoxSession("s1", state = CBoxState.Idle)))
        assertNull(ClaudeBoxUi(store = CBoxStore().apply(on, 0.0)).sendBlock(pc("pc-a", CBoxState.Idle)))
    }

    // ---- 4. slash ----

    @Test
    fun aMissingCommandsRouteIsAnEmptyListNotAFailure() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val store = CBoxSlashStore({ _, _ -> throw CBoxHttpException(404, "not_found", "HTTP 404") }, {}, scope, { 0.0 })
            store.load("pc-a")
            waitFor { "pc-a" !in store.state.value.loading }
            assertFalse("pc-a" in store.state.value.failed)
            assertEquals(emptyList<CBoxSlashCommand>(), store.commands("pc-a"))
            // Review P3: a phone chat's 404 is a failure, never a cached empty list.
            store.load("s1")
            waitFor { "s1" !in store.state.value.loading }
            assertTrue("s1" in store.state.value.failed)
            assertFalse(store.state.value.cache.isFresh("s1", 0.0))
        } finally { scope.cancel() }
    }

    @Test
    fun theSlashPopupHidesForAComputerChatWithNoCommands() {
        assertFalse(cboxShowSlashPopup(pc("pc-a"), emptyList()))
        assertTrue(cboxShowSlashPopup(pc("pc-a"), listOf(CBoxSlashCommand("x", ""))))
        assertTrue(cboxShowSlashPopup(phone("s1"), emptyList()))
    }

    // ---- 5. ordering + folder ----

    /** 12-06 (the user): the order the chats were opened in, whatever they are doing or when they last spoke. */
    @Test
    fun chatsListInTheOrderTheyWereOpened() {
        val (phones, computers) = cboxSplitSessions(listOf(phone("s1", last = 9.0).copy(created = 3.0),
            phone("s2", CBoxState.Waiting, last = 1.0).copy(created = 2.0), phone("s3", CBoxState.Working).copy(created = 1.0),
            pc("pc-a", CBoxState.Waiting).copy(created = 5.0), pc("pc-b").copy(created = 4.0)))
        assertEquals(listOf("s3", "s2", "s1"), phones.map { it.id })
        assertEquals(listOf("pc-b", "pc-a"), computers.map { it.id })
    }

    /** 12-03: the open list holds its order; it must never hide or double a chat. */
    @Test
    fun theOpenListHoldsItsOrderButNeverHidesOrDoublesAChat() {
        // Just opened: the sorted order as it is.
        assertEquals(listOf("a", "b", "c"), cboxHeldOrder(null, listOf("a", "b", "c")))
        // Same chats, new sort (c started asking): the shown order stays.
        assertEquals(listOf("a", "b", "c"), cboxHeldOrder(listOf("a", "b", "c"), listOf("c", "a", "b")))
        // b ended (swiped): it drops out in place, the others don't move.
        assertEquals(listOf("a", "c"), cboxHeldOrder(listOf("a", "b", "c"), listOf("c", "a")))
        // A new chat (or one Undo brought back) re-sorts the list.
        assertEquals(listOf("c", "b", "a"), cboxHeldOrder(listOf("a", "c"), listOf("c", "b", "a")))
        // Swapped in one frame (one left, another came): still exactly the chats there are.
        assertEquals(listOf("d", "a"), cboxHeldOrder(listOf("a", "b"), listOf("d", "a")))
        // Everything gone, and a doubled held list: no ghosts, no doubles.
        assertEquals(emptyList<String>(), cboxHeldOrder(listOf("a", "b"), emptyList()))
        assertEquals(listOf("a", "b"), cboxHeldOrder(listOf("a", "a", "b"), listOf("b", "a")))
    }

    @Test
    fun computerRowsShowTheLastFolderName() {
        assertEquals("home-hub", sessionRowFolder(pc("pc-a", cwd = "C:\\Users\\User\\home-hub\\")))
        assertEquals("x", sessionRowFolder(pc("pc-a", cwd = "/home/user/x")))
        assertEquals("", sessionRowFolder(pc("pc-a", cwd = "")))
        assertEquals(sessionRowCwd("C:\\x\\s1"), sessionRowFolder(phone("s1")))
    }

    private suspend fun waitFor(cond: () -> Boolean) = withTimeout(5_000) { while (!cond()) delay(10) }

    private class FakeSvc : CBoxService by unsupported() {
        @Volatile var list: List<CBoxSession> = emptyList()
        override suspend fun sessions(archived: Boolean) = CBoxSessionList(list)
        override suspend fun session(id: String, before: Int?, limit: Int?) =
            CBoxSnapshot(list.firstOrNull { it.id == id } ?: throw CBoxHttpException(404, "not_found", "gone"), listOf(
                CBoxMessage("m1", 1, CBoxMessage.Role.Assistant, "hi", status = CBoxMessage.Status.Done)))
        override suspend fun viewerAvailable(): Boolean? = null
    }
}

/** A CBoxService whose every call throws (tests override what they use). */
private fun unsupported(): CBoxService = java.lang.reflect.Proxy.newProxyInstance(CBoxService::class.java.classLoader,
    arrayOf(CBoxService::class.java)) { _, m, _ -> throw UnsupportedOperationException(m.name) } as CBoxService
