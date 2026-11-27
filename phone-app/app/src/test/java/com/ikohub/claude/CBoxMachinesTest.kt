package com.ikohub.claude

import com.ikohub.HubConfig
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 1.9.2 "Run on" (the user's PC · laptop): routing, merged lists, picker persistence, health parsing, merged stream. */
class CBoxMachinesTest {
    private class Svc(val name: String) : CBoxService by unsupportedSvc() {
        val calls = mutableListOf<String>()
        @Volatile var list: List<CBoxSession> = emptyList()
        @Volatile var listError: Exception? = null
        @Volatile var hang = false
        var cwds: List<String> = emptyList()
        var events: List<CBoxStreamItem> = emptyList()
        var eventsError: Exception? = null
        var afters = mutableListOf<String?>()
        /** The PC's stream stays open after its events (the laptop's always does). */
        @Volatile var holdOpen = false

        override suspend fun sessions(archived: Boolean): CBoxSessionList {
            calls += "sessions"
            if (hang) awaitCancellation()
            listError?.let { throw it }
            return CBoxSessionList(list, cwds = cwds, liveLimit = if (name == "pc") 6 else 3)
        }
        override suspend fun session(id: String, before: Int?, limit: Int?): CBoxSnapshot { calls += "session $id"; return CBoxSnapshot(CBoxSession(id)) }
        override suspend fun create(cwd: String, model: String?, effort: String?, text: String?, clientId: String?): CBoxReply {
            calls += "create $cwd"; return CBoxReply(CBoxSession("$name-new"))
        }
        override suspend fun send(id: String, text: String, clientId: String?, attachmentIds: List<String>): CBoxReply {
            calls += "send $id"; return CBoxReply(CBoxSession(id))
        }
        override suspend fun keys(id: String, keys: List<String>): CBoxSession { calls += "keys $id"; return CBoxSession(id) }
        override suspend fun interrupt(id: String): CBoxSession { calls += "interrupt $id"; return CBoxSession(id) }
        override suspend fun patch(id: String, title: String?, archived: Boolean?): CBoxSession { calls += "patch $id"; return CBoxSession(id) }
        override suspend fun end(id: String): CBoxSession { calls += "end $id"; return CBoxSession(id) }
        override suspend fun commands(id: String, fresh: Boolean): CBoxSlashList { calls += "commands $id"; throw IOException("x") }
        override suspend fun viewerAvailable(): Boolean? { calls += "viewer"; return true }
        override fun events(after: String?): Flow<CBoxStreamItem> = flow {
            afters += after
            events.forEach { emit(it) }
            eventsError?.let { throw it }
            if (eventsError == null && (name == "laptop" || holdOpen)) awaitCancellation()
        }
    }

    private val pc = Svc("pc")
    private val laptop = Svc("laptop")
    private fun router(prefs: CBoxMachinePrefs = CBoxMachinePrefs.Memory(), timeout: Long = 2_000L,
                       health: suspend (CBoxMachine) -> CBoxHealth = { throw IOException("down") }) =
        CBoxRouter(mapOf(CBoxMachine.Pc to pc, CBoxMachine.Laptop to laptop), prefs, health, laptopTimeoutMs = timeout, laptopRetryMs = 50,
            // The fakes answer without suspending: an eager background call has laptop's answer before the PC's.
            background = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))

    private fun s(id: String, source: CBoxSource = CBoxSource.Phone) = CBoxSession(id, source = source)

    // ---- routing ----

    @Test fun unknownSessionsGoToThePcAsBefore() = runBlocking {
        val r = router()
        r.send("x", "hi")
        r.keys("x", listOf("Enter"))
        assertEquals(listOf("send x", "keys x"), pc.calls)
        assertTrue(laptop.calls.isEmpty())
    }

    @Test fun aChatCreatedOnTheLaptopIsRoutedThereForEveryCall() = runBlocking {
        val prefs = CBoxMachinePrefs.Memory()
        val r = router(prefs)
        r.pick(CBoxMachine.Laptop)
        val made = r.create("~", null, null, "hi", "c1").session.id
        assertEquals("laptop-new", made)
        r.session(made); r.send(made, "a"); r.keys(made, listOf("Escape")); r.interrupt(made); r.patch(made, title = "t"); r.end(made)
        runCatching { r.commands(made) }
        assertEquals(listOf("create ~", "session $made", "send $made", "keys $made", "interrupt $made", "patch $made", "end $made", "commands $made"), laptop.calls)
        assertTrue(pc.calls.isEmpty())
        // persisted: a new router (app restart) still knows the owner
        assertEquals(mapOf(made to "laptop"), prefs.routes())
        assertEquals(CBoxMachine.Laptop, router(prefs).machineOf(made))
    }

    @Test fun listsRefreshTheRoutingMap() = runBlocking {
        val prefs = CBoxMachinePrefs.Memory()
        prefs.setRoutes(mapOf("moved" to "laptop"))
        pc.list = listOf(s("moved"))
        laptop.list = listOf(s("l1"))
        val r = router(prefs)
        r.sessions(false)
        assertEquals(CBoxMachine.Pc, r.machineOf("moved"))
        assertEquals(CBoxMachine.Laptop, r.machineOf("l1"))
        assertEquals(mapOf("l1" to "laptop"), prefs.routes())
    }

    @Test fun viewerHealthIsThePcsOnly() = runBlocking {
        assertEquals(true, router().viewerAvailable())
        assertEquals(listOf("viewer"), pc.calls)
        assertTrue(laptop.calls.isEmpty())
    }

    // ---- merged lists ----

    @Test fun pcOnlyListIsReturnedAsIsWhileTheLaptopIsUnused() = runBlocking {
        pc.list = listOf(s("p1"), s("c1", CBoxSource.Computer))
        pc.cwds = listOf("C:\\x")
        val list = router().sessions(false)
        assertEquals(CBoxSessionList(pc.list, cwds = listOf("C:\\x"), liveLimit = 6), list)
    }

    @Test fun bothListsMergeAndTheLaptopNeverAddsComputerSessions() = runBlocking {
        pc.list = listOf(s("p1"))
        laptop.list = listOf(s("l1"), s("lc", CBoxSource.Computer))
        laptop.cwds = listOf("~/hub-sessions")
        val r = router()
        val list = r.sessions(false)
        assertEquals(listOf("p1", "l1"), list.sessions.map { it.id })
        assertEquals(6, list.liveLimit)
        assertEquals(listOf("~/hub-sessions"), r.laptopList.value?.cwds)
        assertEquals("laptop", r.tag(s("l1")))
        assertEquals("Your PC", r.tag(s("p1")))
    }

    @Test fun anOfflineLaptopNeverBlanksThePcListAndKeepsItsOwnLastRows() = runBlocking {
        pc.list = listOf(s("p1"))
        laptop.list = listOf(s("l1"))
        val r = router()
        assertEquals(listOf("p1", "l1"), r.sessions(false).sessions.map { it.id })
        laptop.listError = IOException("offline")
        assertEquals(listOf("p1", "l1"), r.sessions(false).sessions.map { it.id })
    }

    @Test fun aHangingLaptopDoesNotStallThePcList() = runBlocking {
        pc.list = listOf(s("p1"))
        laptop.hang = true
        val t0 = System.nanoTime()
        val list = router(timeout = 200).sessions(false)
        assertEquals(listOf("p1"), list.sessions.map { it.id })
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 1_500)
    }

    @Test fun pcFailureThrowsAsBeforeWhileTheLaptopIsUnused() = runBlocking {
        pc.listError = IOException("pc down")
        try { router().sessions(false); fail() } catch (e: IOException) { assertEquals("pc down", e.message) }
    }

    @Test fun pcFailureKeepsTheLaptopListWhenTheLaptopHasChats() = runBlocking {
        pc.list = listOf(s("p1"))
        laptop.list = listOf(s("l1"))
        val r = router()
        r.sessions(false)
        pc.listError = IOException("pc down")
        assertEquals(listOf("p1", "l1"), r.sessions(false).sessions.map { it.id })
    }

    @Test fun aBlockedPcRegistryStillSurfaces() = runBlocking {
        laptop.list = listOf(s("l1"))
        val r = router()
        r.sessions(false)
        pc.listError = CBoxHttpException(503, "registry_blocked", "blocked")
        try { r.sessions(false); fail() } catch (e: CBoxHttpException) { assertTrue(e.isRegistryBlocked) }
    }

    @Test fun mergeHelperKeepsThePcRowOnADuplicateId() {
        val merged = mergeCBoxLists(CBoxSessionList(listOf(s("a"))), CBoxSessionList(listOf(CBoxSession("a", title = "dup"), s("b"))))
        assertEquals(listOf("a", "b"), merged.sessions.map { it.id })
        assertEquals("", merged.sessions[0].title)
        val pcOnly = CBoxSessionList(listOf(s("a")))
        assertTrue(mergeCBoxLists(pcOnly, null) === pcOnly)
    }

    // ---- picker ----

    @Test fun pickerDefaultsToThePcAndRemembersTheLastPick() {
        val prefs = CBoxMachinePrefs.Memory()
        assertEquals(CBoxMachine.Pc, router(prefs).picked.value)
        router(prefs).pick(CBoxMachine.Laptop)
        assertEquals("laptop", prefs.picked())
        assertEquals(CBoxMachine.Laptop, router(prefs).picked.value)
        prefs.setPicked("guest")
        assertEquals(CBoxMachine.Pc, router(prefs).picked.value)
        assertEquals(listOf(CBoxMachine.Pc, CBoxMachine.Laptop), router(prefs).machines)
    }

    @Test fun createGoesToThePickedMachine() = runBlocking {
        val r = router()
        assertEquals("pc-new", r.create("~", null, null, null, null).session.id)
        assertEquals(CBoxMachine.Pc, r.machineOf("pc-new"))
        assertFalse(r.laptopInUse)
        assertNull(r.tag(s("pc-new")))
    }

    @Test fun laptopUsesItsOwnUrlAndTheSameToken() {
        val base = HubConfig("http://100.64.0.10:8790", "http://100.64.0.20:8791", "tok")
        assertEquals(base, cboxMachineConfig(base, CBoxMachine.Pc, "http://100.64.0.10:8793"))
        assertEquals(HubConfig("http://100.64.0.10:8790", "http://100.64.0.10:8793", "tok"),
            cboxMachineConfig(base, CBoxMachine.Laptop, "http://100.64.0.10:8793"))
        val r = CBoxRouter.of(base, CBoxMachinePrefs.Memory(), "http://100.64.0.10:8793")
        assertEquals(listOf(CBoxMachine.Pc, CBoxMachine.Laptop), r.machines)
    }

    @Test fun liveCapIsPerMachine() = runBlocking {
        laptop.list = listOf(s("l1"))
        val r = router()
        r.sessions(false)
        val pcLive = (1..6).associate { "p$it" to CBoxSession("p$it", state = CBoxState.Idle) }
        val store = CBoxStore(sessions = pcLive + ("l1" to CBoxSession("l1", state = CBoxState.Idle)), liveLimit = 6)
        assertFalse(cboxCanCreateOn(r, CBoxMachine.Pc, store))
        assertTrue(cboxCanCreateOn(r, CBoxMachine.Laptop, store))
        assertEquals(3, cboxLiveLimitOn(r, CBoxMachine.Laptop, store))
        assertEquals(store.canCreate, cboxCanCreateOn(null, CBoxMachine.Pc, store))
    }

    // ---- health ----

    @Test fun healthFromAnOldAgentHasNoNewFieldsAndCountsAsAFullAgent() {
        val h = CBoxHealth.parse("""{"ok":true,"viewerAvailable":true}""")
        assertEquals(CBoxHealth(viewerAvailable = true), h)
        assertTrue(h.hasCbox)
        assertTrue(CBoxReach.of(h) is CBoxReach.Up)
    }

    @Test fun healthReadsMachineAndFeatures() {
        val h = CBoxHealth.parse("""{"machine":"laptop","features":["cbox"]}""")
        assertEquals("laptop", h.machine)
        assertEquals(listOf("cbox"), h.features)
        assertNull(h.viewerAvailable)
        assertTrue(CBoxReach.of(h).usable)
        assertEquals(CBoxReach.Down("no Claude box there"), CBoxReach.of(CBoxHealth.parse("""{"features":["screen"]}""")))
        assertEquals(CBoxHealth(), CBoxHealth.parse("not json"))
    }

    @Test fun reachReasonsAreShort() {
        assertEquals(CBoxReach.Down("offline"), CBoxReach.of(IOException("refused")))
        assertEquals(CBoxReach.Down("agent not installed"), CBoxReach.of(CBoxHttpException(404, "not_found", "x")))
        assertEquals(CBoxReach.Down("access denied"), CBoxReach.of(CBoxHttpException(401, "", "x")))
        assertNull(runOnReason(CBoxReach.Unknown))
        assertEquals("offline", runOnReason(CBoxReach.Down("offline")))
    }

    @Test fun checkReachMarksEachMachine() = runBlocking {
        val r = router(health = { m -> if (m == CBoxMachine.Pc) CBoxHealth(true) else throw IOException("no") })
        r.checkReach()
        assertTrue(r.reach.value[CBoxMachine.Pc] is CBoxReach.Up)
        assertEquals(CBoxReach.Down("offline"), r.reach.value[CBoxMachine.Laptop])
    }

    // ---- stream ----

    @Test fun cursorKeepsThePcFormWhileTheLaptopSentNothing() {
        assertEquals("42", CBoxCursor.join("42", null))
        assertEquals("42" to null, CBoxCursor.split("42"))
        assertEquals("42" to "7", CBoxCursor.split(CBoxCursor.join("42", "7")))
        assertEquals(null to "7", CBoxCursor.split(CBoxCursor.join(null, "7")))
        assertEquals(null to null, CBoxCursor.split(null))
    }

    @Test fun pcOnlyStreamPassesThroughUnchanged() = runBlocking {
        val ev = CBoxStreamItem("5", CBoxEvent.Session(s("p1")))
        pc.events = listOf(CBoxStreamItem.connected, ev)
        laptop.eventsError = IOException("laptop offline")
        val items = router().events("4").toList()
        assertEquals(listOf(CBoxStreamItem.connected, ev), items)
        assertEquals(listOf<String?>("4"), pc.afters)
    }

    /** 1.9.3 (the user: new chat too slow): a chat created on laptop ends its stream's 5 s retry wait at once. */
    @Test fun aLaptopCreateWakesTheLaptopStreamOutOfItsRetryWait() = runBlocking {
        pc.events = listOf(CBoxStreamItem.connected)
        pc.holdOpen = true
        laptop.eventsError = IOException("laptop asleep")
        val r = CBoxRouter(mapOf(CBoxMachine.Pc to pc, CBoxMachine.Laptop to laptop), CBoxMachinePrefs.Memory(),
            laptopRetryMs = 5_000L, background = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        r.pick(CBoxMachine.Laptop)
        val job = launch(Dispatchers.Default) { r.events(null).collect {} }
        withTimeout(2_000) { while (synchronized(laptop.afters) { laptop.afters.size } < 1) delay(10) }
        delay(100)
        assertEquals("still waiting out its retry", 1, laptop.afters.size)
        laptop.eventsError = null
        r.create("~", null, null, null, null)
        // Without the wake-up the next try is ~4.9 s away.
        withTimeout(1_000) { while (synchronized(laptop.afters) { laptop.afters.size } < 2) delay(10) }
        job.cancel()
    }

    /** A create on the PC never touches laptop's retry wait. */
    @Test fun aPcCreateLeavesTheLaptopRetryAlone() = runBlocking {
        pc.events = listOf(CBoxStreamItem.connected)
        pc.holdOpen = true
        laptop.eventsError = IOException("laptop asleep")
        val r = CBoxRouter(mapOf(CBoxMachine.Pc to pc, CBoxMachine.Laptop to laptop), CBoxMachinePrefs.Memory(),
            laptopRetryMs = 5_000L, background = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        val job = launch(Dispatchers.Default) { r.events(null).collect {} }
        withTimeout(2_000) { while (synchronized(laptop.afters) { laptop.afters.size } < 1) delay(10) }
        r.create("~", null, null, null, null)
        delay(300)
        assertEquals(1, laptop.afters.size)
        job.cancel()
    }

    @Test fun pcFailureEndsTheStreamAsBeforeWhileTheLaptopIsUnused() = runBlocking {
        pc.eventsError = IOException("pc gone")
        try { router().events(null).toList(); fail() } catch (e: IOException) { assertEquals("pc gone", e.message) }
    }

    @Test fun laptopEventsAreMergedWithACompositeCursorEachSideOnlySeesItsOwn() = runBlocking {
        laptop.list = listOf(s("l1"))
        val r = router()
        r.sessions(false)
        pc.events = listOf(CBoxStreamItem.connected, CBoxStreamItem("10", CBoxEvent.Session(s("p1"))))
        pc.eventsError = null
        val lapEv = CBoxStreamItem("3", CBoxEvent.Session(s("l1")))
        laptop.events = listOf(CBoxStreamItem.connected, lapEv)
        // The PC's stream ends (a drop) after its events; the laptop's stays up, so the flow keeps going.
        val items = r.events(CBoxCursor.join("9", "2")).take(4).toList()
        assertEquals(listOf<String?>("9"), pc.afters.take(1))
        assertEquals(listOf<String?>("2"), laptop.afters.take(1))
        val laptopItem = items.first { it.event == lapEv.event }
        assertEquals("3", CBoxCursor.split(laptopItem.id).second)
        val pcItem = items.first { it.id != null && CBoxCursor.split(it.id).first == "10" }
        assertTrue(pcItem.event is CBoxEvent.Session)
    }

    // ---- fix1: PC-only actions and per-machine reachability ----

    @Test fun pcOnlyActionsFollowTheChatsMachineWhenNoHealthWasRead() = runBlocking {
        val r = router()
        r.pick(CBoxMachine.Laptop)
        val lap = r.create("~", null, null, null, null).session.id
        assertFalse("Show on PC is never offered for a laptop chat", cboxCanShowOnPc(r, lap))
        assertFalse("the raw screen is pc-agent's /api/term: not on laptop", cboxHasRawScreen(r, lap))
        assertTrue(cboxCanShowOnPc(r, "p1"))
        assertTrue(cboxHasRawScreen(r, "p1"))
        assertTrue("no router (plain PC service): as before", cboxCanShowOnPc(null, lap) && cboxHasRawScreen(null, lap))
    }

    @Test fun pcOnlyActionsUseTheMachinesHealthFeaturesWhenKnown() = runBlocking {
        val r = router(health = { m ->
            if (m == CBoxMachine.Pc) CBoxHealth(true, "pc", listOf("cbox", "files")) else CBoxHealth(false, "laptop", listOf("cbox"))
        })
        r.pick(CBoxMachine.Laptop)
        val lap = r.create("~", null, null, null, null).session.id
        r.checkReach()
        assertFalse(cboxCanShowOnPc(r, lap))
        assertTrue("afix: PC chats keep their PC-only actions whatever pc's features say", cboxCanShowOnPc(r, "p1"))
        assertTrue(cboxHasRawScreen(r, "p1"))
    }

    @Test fun aPcListFailureMarksThePcOfflineWhileTheLaptopKeepsItsChats() = runBlocking {
        laptop.list = listOf(s("l1"))
        pc.list = listOf(s("p1"))
        val r = router()
        r.sessions(false)
        assertEquals(emptyList<CBoxMachine>(), r.offline())
        pc.listError = IOException("pc gone")
        val list = r.sessions(false)
        assertEquals("the PC's last rows stay", setOf("p1", "l1"), list.sessions.map { it.id }.toSet())
        assertEquals(listOf(CBoxMachine.Pc), r.offline())
        assertEquals("Your PC offline", cboxOfflineNote(CBoxMachine.Pc))
        assertTrue("the open PC chat shows offline", cboxMachineDown(r, r.reach.value, "p1"))
        assertFalse("a laptop chat stays live", cboxMachineDown(r, r.reach.value, "l1"))
        pc.listError = null
        r.sessions(false)
        assertEquals(emptyList<CBoxMachine>(), r.offline())
    }

    @Test fun anUnusedLaptopBeingDownIsNotShownButADownLaptopWithChatsIs() = runBlocking {
        laptop.listError = IOException("laptop off")
        val r = router()
        r.sessions(false)
        assertTrue(r.reach.value[CBoxMachine.Laptop] is CBoxReach.Down)
        assertEquals("laptop unused: the old look", emptyList<CBoxMachine>(), r.offline())
        r.pick(CBoxMachine.Laptop)
        val lap = r.create("~", null, null, null, null).session.id
        r.sessions(false)
        assertEquals(listOf(CBoxMachine.Laptop), r.offline())
        assertEquals("laptop offline", cboxOfflineNote(CBoxMachine.Laptop))
        assertTrue(cboxMachineDown(r, r.reach.value, lap))
        assertFalse(cboxMachineDown(r, r.reach.value, "p1"))
        laptop.listError = null
        r.sessions(false)
        assertEquals(emptyList<CBoxMachine>(), r.offline())
    }

    @Test fun thePcStreamMarksThePcUpOnConnectAndDownWhenItFails() = runBlocking {
        pc.events = listOf(CBoxStreamItem.connected)
        val r = router()
        r.events(null).toList()
        assertTrue(r.reach.value[CBoxMachine.Pc] is CBoxReach.Up)
        pc.eventsError = IOException("pc gone")
        runCatching { r.events(null).toList() }
        assertEquals(listOf(CBoxMachine.Pc), r.offline())
    }

    @Test fun aMarkedUpMachineKeepsTheFeaturesItsHealthCheckRead() = runBlocking {
        val r = router(health = { CBoxHealth(true, "pc", listOf("cbox", "computer", "term")) })
        r.checkReach()
        r.sessions(false)
        assertEquals(listOf("cbox", "computer", "term"), (r.reach.value[CBoxMachine.Pc] as CBoxReach.Up).health.features)
    }
}

private fun unsupportedSvc(): CBoxService = java.lang.reflect.Proxy.newProxyInstance(CBoxService::class.java.classLoader,
    arrayOf(CBoxService::class.java)) { _, m, _ -> throw UnsupportedOperationException(m.name) } as CBoxService
