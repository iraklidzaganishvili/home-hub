package com.ikohub.claude

import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * afix (review of 1.9.2 "Run on"): the PC list never waits on laptop beyond a short grace, on virtual time with
 * the real 8 s laptop timeout; plus the P3s (created chats survive a failed laptop list, LRU routes, Show on PC
 * on the PC, Start gated on the picked machine's reach).
 */
class CBoxMachinesLatencyTest {
    /** A fake agent: answers after [delayMs] (virtual), hangs with [hang], fails with [error]. */
    private class Agent(val name: String) : CBoxService by latencyUnsupported() {
        @Volatile var list: List<CBoxSession> = emptyList()
        @Volatile var error: Exception? = null
        @Volatile var hang = false
        @Volatile var delayMs = 0L
        @Volatile var listCalls = 0

        override suspend fun sessions(archived: Boolean): CBoxSessionList {
            listCalls++
            if (delayMs > 0) delay(delayMs)
            if (hang) awaitCancellation()
            error?.let { throw it }
            return CBoxSessionList(list, cwds = listOf("$name-cwd"), liveLimit = 6)
        }
        override suspend fun create(cwd: String, model: String?, effort: String?, text: String?, clientId: String?): CBoxReply =
            CBoxReply(CBoxSession("$name-new"))
    }

    private val pc = Agent("pc")
    private val laptop = Agent("laptop")
    private fun s(id: String) = CBoxSession(id, source = CBoxSource.Phone)

    /** The production timeouts (8 s laptop, 1 s grace); background work on the test's virtual clock. */
    private fun TestScope.router(prefs: CBoxMachinePrefs = CBoxMachinePrefs.Memory(), bg: CoroutineScope = backgroundScope,
                                 health: suspend (CBoxMachine) -> CBoxHealth = { throw IOException("down") }) =
        CBoxRouter(mapOf(CBoxMachine.Pc to pc, CBoxMachine.Laptop to laptop), prefs, health, background = bg)

    // ---- P1: the PC list never waits on laptop ----

    @Test fun anUnusedLaptopThatHangsTheFullTimeoutNeverDelaysThePcList() = runTest {
        pc.delayMs = 300
        pc.list = listOf(s("p1"))
        laptop.hang = true
        val r = router()
        val t0 = currentTime
        val list = r.sessions(false)
        assertEquals("the PC's answer time, not laptop's 8 s", 300L, currentTime - t0)
        assertEquals(listOf("p1"), list.sessions.map { it.id })
        assertTrue("reach is still unknown while the background call runs", r.reach.value[CBoxMachine.Laptop] !is CBoxReach.Down)
        advanceTimeBy(CBoxRouter.LAPTOP_TIMEOUT_MS + 1)
        runCurrent()
        assertTrue("the background call sets laptop's reach for the picker", r.reach.value[CBoxMachine.Laptop] is CBoxReach.Down)
    }

    @Test fun anUnusedLaptopIsRefreshedInTheBackgroundAndItsChatsShowNextTime() = runTest {
        pc.list = listOf(s("p1"))
        laptop.delayMs = 2_000
        laptop.list = listOf(s("l1"))
        val r = router()
        assertEquals(listOf("p1"), r.sessions(false).sessions.map { it.id })
        assertEquals(0L, currentTime)
        advanceTimeBy(2_001)
        runCurrent()
        assertTrue(r.reach.value[CBoxMachine.Laptop] is CBoxReach.Up)
        assertEquals(listOf("laptop-cwd"), r.laptopList.value?.cwds)
        assertTrue("found chats put laptop in use", r.laptopInUse)
        laptop.delayMs = 0
        assertEquals(listOf("p1", "l1"), r.sessions(false).sessions.map { it.id })
    }

    @Test fun repeatedRefreshesShareOneHangingLaptopCall() = runTest {
        laptop.hang = true
        val r = router()
        r.sessions(false); r.sessions(false); r.sessions(false)
        runCurrent()
        assertEquals(1, laptop.listCalls)
    }

    @Test fun aLaptopInUseThatHangsCostsThePcListAtMostTheGrace() = runTest {
        pc.delayMs = 300
        pc.list = listOf(s("p1"))
        val r = router()
        r.pick(CBoxMachine.Laptop)
        val made = r.create("~", null, null, null, null).session.id
        laptop.hang = true
        val t0 = currentTime
        val list = r.sessions(false)
        assertEquals(300L + CBoxRouter.LAPTOP_GRACE_MS, currentTime - t0)
        assertTrue(CBoxRouter.LAPTOP_GRACE_MS <= 1_000L)
        assertEquals("the created chat stays (last rows)", listOf("p1", made), list.sessions.map { it.id })
        assertEquals("its rows are marked offline", listOf(CBoxMachine.Laptop), r.offline())
    }

    @Test fun aLaptopInUseThatAnswersWithinTheGraceIsMerged() = runTest {
        pc.delayMs = 300
        pc.list = listOf(s("p1"))
        val r = router()
        r.pick(CBoxMachine.Laptop)
        r.create("~", null, null, null, null)
        laptop.list = listOf(s("laptop-new"), s("l2"))
        laptop.delayMs = 800
        val t0 = currentTime
        val list = r.sessions(false)
        assertEquals(800L, currentTime - t0)
        assertEquals(listOf("p1", "laptop-new", "l2"), list.sessions.map { it.id })
        assertEquals(emptyList<CBoxMachine>(), r.offline())
    }

    // ---- P3: a chat created before laptop's list ever loaded survives a failed list ----

    @Test fun aLaptopChatCreatedBeforeItsListLoadedSurvivesAFailedList() = runTest {
        laptop.error = IOException("laptop off")
        pc.list = listOf(s("p1"))
        val r = router()
        r.pick(CBoxMachine.Laptop)
        val made = r.create("~", null, null, null, null).session.id
        assertEquals(listOf("p1", made), r.sessions(false).sessions.map { it.id })
    }

    @Test fun aLaptopChatCreatedAfterItsListLoadedSurvivesAFailedList() = runTest {
        laptop.list = listOf(s("l1"))
        val r = router()
        r.pick(CBoxMachine.Laptop)
        r.create("~", null, null, null, null)
        r.sessions(false)
        laptop.list = listOf(s("l1"))
        r.create("~", null, null, null, null)
        laptop.error = IOException("laptop off")
        assertEquals(listOf("l1", "laptop-new"), r.sessions(false).sessions.map { it.id })
    }

    // ---- P3: routes are LRU ----

    @Test fun anActiveOldLaptopChatIsNotDroppedFromTheCappedRouteMap() = runTest {
        val prefs = CBoxMachinePrefs.Memory()
        prefs.setRoutes((listOf("old") + (1 until CBoxRouter.MAX_ROUTES).map { "x$it" }).associateWith { "laptop" })
        laptop.list = listOf(s("old"))
        val r = router(prefs)
        r.sessions(false)
        r.pick(CBoxMachine.Laptop)
        r.create("~", null, null, null, null)
        assertEquals("the listed (used) chat moved to the newest end", CBoxMachine.Laptop, r.machineOf("old"))
        assertEquals("the least recently used one fell back to the PC", CBoxMachine.Pc, r.machineOf("x1"))
        assertEquals(CBoxRouter.MAX_ROUTES, prefs.routes().size)
        assertEquals("x2", prefs.routes().keys.first())
    }

    // ---- P3: PC chats keep their PC-only actions whatever pc's features say ----

    @Test fun pcChatsKeepShowOnPcAndTheRawScreenWithoutTheComputerFeature() = runTest {
        val r = router(health = { m ->
            if (m == CBoxMachine.Pc) CBoxHealth(true, "pc", listOf("cbox", "files")) else CBoxHealth(false, "laptop", listOf("cbox"))
        })
        r.checkReach()
        assertTrue(cboxCanShowOnPc(r, "p1"))
        assertTrue(cboxHasRawScreen(r, "p1"))
        r.pick(CBoxMachine.Laptop)
        val lap = r.create("~", null, null, null, null).session.id
        assertFalse(cboxCanShowOnPc(r, lap))
        assertFalse(cboxHasRawScreen(r, lap))
    }

    // ---- P3: Start follows the picked machine's reach ----

    @Test fun aDownSavedPickFallsBackToAReachablePcAndSaysWhy() = runTest {
        val prefs = CBoxMachinePrefs.Memory().apply { setPicked("laptop") }
        var laptopUp = false
        val r = router(prefs, health = { m ->
            if (m == CBoxMachine.Pc || laptopUp) CBoxHealth(true, m.id, listOf("cbox")) else throw IOException("off")
        })
        assertEquals(CBoxMachine.Laptop, r.picked.value)
        r.checkReach()
        assertEquals(CBoxMachine.Pc, r.picked.value)
        assertEquals(CBoxMachine.Laptop, r.fellBackFrom.value)
        assertEquals("the saved pick is kept for next time", "laptop", prefs.picked())
        assertTrue(cboxStartEnabled(r, r.picked.value, r.reach.value))
        val note = newSheetFootnote(r.picked.value, r.fellBackFrom.value, r.reach.value)
        assertTrue(note, note.contains("laptop is offline") && note.contains("Your PC"))
        laptopUp = true
        r.checkReach()
        assertEquals("back up: the saved pick returns", CBoxMachine.Laptop, r.picked.value)
        assertNull(r.fellBackFrom.value)
        assertEquals(newSheetFootnote(CBoxMachine.Laptop), newSheetFootnote(CBoxMachine.Laptop, null, r.reach.value))
    }

    @Test fun startIsDisabledWhileThePickedMachineIsDown() = runTest {
        val prefs = CBoxMachinePrefs.Memory().apply { setPicked("laptop") }
        val r = router(prefs, health = { throw IOException("all off") })
        r.checkReach()
        assertEquals("nothing reachable to fall back to", CBoxMachine.Laptop, r.picked.value)
        assertFalse(cboxStartEnabled(r, r.picked.value, r.reach.value))
        assertTrue("no router: as before", cboxStartEnabled(null, CBoxMachine.Pc, null))
        assertTrue("unknown reach is not blocked", cboxStartEnabled(r, CBoxMachine.Pc, emptyMap()))
    }
}

private fun latencyUnsupported(): CBoxService = java.lang.reflect.Proxy.newProxyInstance(CBoxService::class.java.classLoader,
    arrayOf(CBoxService::class.java)) { _, m, _ -> throw UnsupportedOperationException(m.name) } as CBoxService
