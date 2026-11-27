package com.ikohub.claude

import java.io.IOException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.9.2 review P3s (fixed in vc 21): a stale shared laptop list call vs `keepCreated`, the `laptopFound` refetch
 * signal lost while nobody collects the events (app in the background), and that signal marking the link Live.
 */
class CBoxMachinesP3Test {
    /** A fake agent: lists after [delayMs] (virtual) or fails with [error]; its event stream never connects. */
    private class Agent(val name: String) : CBoxService by p3Unsupported() {
        @Volatile var list: List<CBoxSession> = emptyList()
        @Volatile var error: Exception? = null
        @Volatile var delayMs = 0L
        @Volatile var listCalls = 0

        override suspend fun sessions(archived: Boolean): CBoxSessionList {
            listCalls++
            val snapshot = list
            if (delayMs > 0) delay(delayMs)
            error?.let { throw it }
            return CBoxSessionList(snapshot, cwds = listOf("$name-cwd"), liveLimit = 6)
        }
        override suspend fun create(cwd: String, model: String?, effort: String?, text: String?, clientId: String?): CBoxReply =
            CBoxReply(CBoxSession("$name-new", source = CBoxSource.Phone))
        override suspend fun viewerAvailable(): Boolean? = false
        override fun events(after: String?): Flow<CBoxStreamItem> = flow { awaitCancellation() }
    }

    private val pc = Agent("pc")
    private val laptop = Agent("laptop")
    private fun s(id: String) = CBoxSession(id, source = CBoxSource.Phone)

    private fun TestScope.router() = CBoxRouter(mapOf(CBoxMachine.Pc to pc, CBoxMachine.Laptop to laptop),
        CBoxMachinePrefs.Memory(), background = backgroundScope)

    // ---- P3 1: a stale shared laptop call can't drop a kept-created chat ----

    @Test fun aListCallStartedBeforeACreateDoesNotOverwriteTheCreatedRow() = runTest {
        pc.list = listOf(s("p1"))
        laptop.list = listOf(s("l1"))
        laptop.delayMs = 2_000
        val r = router()
        r.sessions(false) // laptop unused: its call goes on in the background (answers at 2 s, without the new chat)
        advanceTimeBy(100)
        r.pick(CBoxMachine.Laptop)
        val made = r.create("~", null, null, null, null).session.id
        advanceTimeBy(2_000)
        runCurrent()
        laptop.delayMs = 0
        laptop.error = IOException("laptop off")
        assertEquals("the created chat survives the stale call and the failed list", listOf("p1", "l1", made),
            r.sessions(false).sessions.map { it.id })
    }

    @Test fun aRefreshSharingAStaleCallStillShowsTheCreatedChat() = runTest {
        pc.list = listOf(s("p1"))
        laptop.list = listOf(s("l1"))
        laptop.delayMs = 2_000
        val r = router()
        r.sessions(false)
        advanceTimeBy(1_500)
        r.pick(CBoxMachine.Laptop)
        val made = r.create("~", null, null, null, null).session.id
        assertEquals("the shared call answers within the grace, but started before the create",
            listOf("p1", "l1", made), r.sessions(false).sessions.map { it.id })
        assertEquals(1, laptop.listCalls)
    }

    @Test fun aListStartedAfterTheCreateIsAuthoritative() = runTest {
        pc.list = listOf(s("p1"))
        val r = router()
        r.pick(CBoxMachine.Laptop)
        val made = r.create("~", null, null, null, null).session.id
        laptop.list = listOf(s(made))
        assertEquals(listOf("p1", made), r.sessions(false).sessions.map { it.id })
        laptop.list = listOf(s("l9"))
        assertEquals("gone on laptop (deleted there): not resurrected", listOf("p1", "l9"),
            r.sessions(false).sessions.map { it.id })
        laptop.error = IOException("laptop off")
        assertEquals(listOf("p1", "l9"), r.sessions(false).sessions.map { it.id })
    }

    // ---- P3 2: laptopFound replays to the next events collector ----

    @Test fun chatsFoundWhileNobodyCollectsTheEventsStillTriggerARefetch() = runTest {
        pc.list = listOf(s("p1"))
        laptop.list = listOf(s("l1"))
        laptop.delayMs = 2_000
        val r = router()
        r.sessions(false)
        advanceTimeBy(2_001)
        runCurrent()
        assertTrue(r.laptopInUse)
        val items = mutableListOf<CBoxStreamItem>()
        backgroundScope.launch { r.events(null).collect { items += it } } // the app came back to the foreground
        runCurrent()
        assertEquals("one refetch signal, replayed once", 1, items.count { it.event == null })
        backgroundScope.launch { r.events(null).collect { items += it } }
        runCurrent()
        assertEquals("consumed: a second collector gets nothing", 1, items.count { it.event == null })
    }

    // ---- P3 3: the refetch signal is not a connect ----

    @Test fun aBackgroundRefetchDoesNotMarkTheLinkLive() = runTest {
        pc.list = listOf(s("p1"))
        laptop.list = listOf(s("l1"))
        laptop.delayMs = 2_000
        val r = router()
        val m = ClaudeBoxModel(r, backgroundScope) { 0.0 }
        m.start() // the PC's stream never connects in this test
        m.refresh()
        assertEquals(listOf("p1"), m.ui.value.store.sessions.keys.sorted())
        advanceTimeBy(2_001)
        runCurrent()
        assertNotEquals("only the PC's own connect makes the link Live", Link.Live, m.ui.value.link)
        advanceTimeBy(CBoxRouter.LAPTOP_GRACE_MS + 1) // the refetch waits up to the grace on laptop (slow here)
        runCurrent()
        assertNotEquals(Link.Live, m.ui.value.link)
        assertTrue("but the found chats were refetched", "l1" in m.ui.value.store.sessions.keys)
        m.stop()
    }
}

private fun p3Unsupported(): CBoxService = java.lang.reflect.Proxy.newProxyInstance(CBoxService::class.java.classLoader,
    arrayOf(CBoxService::class.java)) { _, m, _ -> throw UnsupportedOperationException(m.name) } as CBoxService
